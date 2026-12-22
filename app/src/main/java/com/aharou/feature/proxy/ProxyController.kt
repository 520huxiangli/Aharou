package com.aharou.feature.proxy

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.VpnService
import android.os.ParcelFileDescriptor
import androidx.core.content.ContextCompat
import com.aharou.core.net.AppProxy
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json

@Singleton
class ProxyController @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val store: ProxyProfileStore
) {
    private val diagnostics = ProxyDiagnostics(context)
    private val state = MutableStateFlow(VpnStatus())
    val status: StateFlow<VpnStatus> = state.asStateFlow()
    private val work = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val operations = Mutex()
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onLost(network: Network) {
            if (connectivity?.getNetworkCapabilities(network)?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) == true) return
            if (running != null) state.value = state.value.copy(waitingForNetwork = true)
        }
        override fun onAvailable(network: Network) {
            if (connectivity?.getNetworkCapabilities(network)?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) == true) return
            work.launch {
                operations.withLock {
                    val current = running ?: return@withLock
                    if (!state.value.waitingForNetwork || service?.endReason != null) return@withLock
                    stopCore()
                    running = null
                    apply(current.prefs)
                }
            }
        }
    }

    private class StartRequest {
        val id = UUID.randomUUID().toString()
        val ready = CompletableDeferred<AharouVpnService?>()
    }

    private class Runtime(
        val prefs: ProxyPreferences,
        val home: String,
        val yaml: ByteArray,
        val ruleTarget: String?
    )

    private val handoff = Any()
    private var pending: StartRequest? = null
    private var service: AharouVpnService? = null
    private var running: Runtime? = null
    private var tun: ParcelFileDescriptor? = null

    init {
        connectivity?.registerDefaultNetworkCallback(networkCallback)
        work.launch {
            store.prefs.collect {
                operations.withLock {
                    val current = running ?: return@withLock
                    val next = store.prefs.value
                    if (next != current.prefs) apply(next)
                }
            }
        }
    }

    suspend fun connect(): Unit = withContext(Dispatchers.IO + NonCancellable) {
        operations.withLock {
            if (service?.endReason != null) shutdown(service?.endReason)
            val prefs = runCatching { store.snapshot() }.getOrElse {
                if (running == null) shutdown("CORE_PREPARE_FAILED")
                error("CORE_PREPARE_FAILED")
            }
            apply(prefs)?.let { error(it) }
            Unit
        }
    }

    suspend fun disconnect(): Unit = withContext(Dispatchers.IO + NonCancellable) {
        operations.withLock { shutdown(null) }
    }

    suspend fun testDelay(node: String): Int = withContext(Dispatchers.IO) {
        val instance = operations.withLock {
            val live = running ?: error("NOT_CONNECTED")
            if (node !in live.prefs.active?.nodes.orEmpty()) error("DELAY_FAILED")
            live
        }
        val value = runCatching { MihomoNative.delay(node) }.getOrDefault(-1)
        operations.withLock {
            if (running !== instance || service?.endReason != null) error("NOT_CONNECTED")
            val old = state.value
            val delays = if (value < 0) old.delays - node else old.delays + (node to value)
            state.value = old.copy(delays = delays, selected = selected())
            if (value < 0) error("DELAY_FAILED")
            value
        }
    }

    // 主线程只交还前台服务，不能等待正在等它的连接锁。
    internal fun attach(id: String?, owner: AharouVpnService?): Boolean {
        synchronized(handoff) {
            val request = pending ?: return false
            return request.id == id && request.ready.complete(owner)
        }
    }

    internal fun ended(owner: AharouVpnService) {
        work.launch {
            operations.withLock {
                if (service === owner) shutdown(owner.endReason)
            }
        }
    }

    private suspend fun foreground(): AharouVpnService {
        val request = StartRequest()
        synchronized(handoff) { pending = request }
        try {
            val intent = Intent(context, AharouVpnService::class.java)
                .putExtra(AharouVpnService.REQUEST_ID, request.id)
            checkNotNull(ContextCompat.startForegroundService(context, intent))
            withTimeoutOrNull(15_000L) { request.ready.await() }
        } finally {
            synchronized(handoff) {
                pending = null
                request.ready.complete(null)
            }
        }
        return checkNotNull(request.ready.await())
    }

    private suspend fun apply(prefs: ProxyPreferences): String? {
        val old = running
        var candidate: Runtime? = null
        var code = "NEEDS_PERMISSION"
        try {
            check(VpnService.prepare(context) == null)
            code = "NO_PROFILE"
            val active = checkNotNull(prefs.active)
            if (old != null && !old.prefs.requiresRestart(prefs)) {
                code = "SELECTION_FAILED"
                val before = old.prefs.active?.selections.orEmpty()
                val changes = active.selections.filter { (group, node) -> before[group] != node }
                select(changes)
                running = Runtime(prefs, old.home, old.yaml, old.ruleTarget)
                state.value = state.value.copy(
                    scope = prefs.scope,
                    profileId = prefs.activeId,
                    mode = prefs.mode,
                    selected = selected(),
                    error = null
                )
                return null
            }
            state.value = VpnStatus(VpnPhase.CONNECTING)
            code = "CORE_PREPARE_FAILED"
            val config = store.runtimeConfig(prefs)
            val yaml = config.render(prefs.mode, active.selections)
            val home = MihomoNative.prepare(context, yaml)
            candidate = Runtime(prefs, home, yaml, config.ruleTarget)
            check(MihomoNative.validate(home, yaml).isEmpty())
            code = "FOREGROUND_FAILED"
            val owner = service ?: foreground().also { service = it }
            check(owner.endReason == null)
            stopCore()
            code = "TUN_FAILED"
            val fd = owner.establishTunnel(prefs.scope)
            tun = fd
            code = "CORE_START_FAILED"
            AppProxy.setTunnelActive(true)
            check(MihomoNative.start(home, yaml, fd.fd, owner).isEmpty())
            code = "SELECTION_FAILED"
            select(active.selections)
            publish(owner, candidate, null)
            old?.yaml?.fill(0)
            return null
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            candidate?.yaml?.fill(0)
            throw cancelled
        } catch (failure: Throwable) {
            val reason = service?.endReason ?: if (failure is LinkageError) "CORE_UNAVAILABLE" else code
            state.value = state.value.record(reason)
            if (reason.isEmpty()) {
                candidate?.yaml?.fill(0)
                shutdown(null)
                return "SERVICE_STOPPED"
            }
            candidate?.yaml?.fill(0)
            if (old != null && reason !in setOf("NO_PROFILE", "NEEDS_PERMISSION") &&
                service?.endReason == null && prefs.profiles.any { it.id == old.prefs.activeId }
            ) {
                if (reason == "CORE_PREPARE_FAILED" && tun != null) {
                    state.value = VpnStatus(
                        VpnPhase.CONNECTED, old.prefs.scope, old.prefs.activeId, old.prefs.mode,
                        error = reason, selected = selected()
                    )
                    return reason
                }
                val restored = runCatching {
                    val owner = checkNotNull(service)
                    stopCore()
                    val fd = owner.establishTunnel(old.prefs.scope)
                    tun = fd
                    AppProxy.setTunnelActive(true)
                    check(MihomoNative.start(old.home, old.yaml, fd.fd, owner).isEmpty())
                    select(old.prefs.active?.selections.orEmpty())
                    publish(owner, old, reason)
                }.isSuccess
                if (restored) return reason
            }
            shutdown(reason)
            return reason
        }
    }

    private fun select(changes: Map<String, String>) {
        changes.forEach { (group, node) -> check(MihomoNative.select(group, node)) }
    }

    suspend fun healthCheck() = withContext(Dispatchers.IO) {
        operations.withLock { check(running != null) { "NOT_CONNECTED" } }
        val dns = diagnostics.dns()
        val health = diagnostics.health(dns)
        operations.withLock {
            state.value = state.value.copy(
                health = health, dnsReport = dns,
                failedChecks = health.failures.keys.toList(), error = null
            )
        }
    }

    suspend fun testAllDelays(nodes: List<String>) = withContext(Dispatchers.IO) {
        val expected = operations.withLock { store.snapshot().active ?: error("NO_PROFILE") }
        val candidates = nodes.distinct().filter { it.isNotBlank() && !isSubscriptionNotice(it) }
        if (candidates.isEmpty()) return@withContext
        operations.withLock {
            check(running != null) { "NOT_CONNECTED" }
            state.value = state.value.copy(
                checking = candidates.first(), completed = 0, total = candidates.size,
                failedNodes = emptySet(), delays = state.value.delays - candidates.toSet()
            )
        }
        val results = mutableMapOf<String, Int>()
        val failed = mutableSetOf<String>()
        val samples = mutableMapOf<String, NodeQuality>()
        candidates.forEachIndexed { index, node ->
            val delay = runCatching { MihomoNative.delay(node) }.getOrDefault(-1)
            if (delay >= 0) results[node] = delay else failed += node
            val speed = runCatching { MihomoNative.speed(node) }.getOrDefault(-1)
            val now = System.currentTimeMillis()
            operations.withLock {
                state.value = state.value.measured(node, delay, false, now)
                    .measured(node, speed, true, now)
                samples[node] = state.value.quality[node] ?: NodeQuality()
            }
            operations.withLock {
                state.value = state.value.copy(
                    checking = candidates.getOrNull(index + 1), completed = index + 1,
                    total = candidates.size, delays = state.value.delays + results,
                    failedNodes = failed.toSet()
                )
            }
        }
        operations.withLock { state.value = state.value.copy(checking = null) }
        store.saveQuality(expected, samples)
    }

    private fun selected(): Map<String, String> = runCatching {
        Json.decodeFromString<Map<String, String>>(MihomoNative.selected())
    }.getOrDefault(emptyMap())

    private fun publish(owner: AharouVpnService, runtime: Runtime, error: String?) {
        check(owner.endReason == null)
        val prefs = runtime.prefs
        owner.showConnected(prefs.scope, prefs.mode)
        running = runtime
        state.value = VpnStatus(
            VpnPhase.CONNECTED, prefs.scope, prefs.activeId, prefs.mode,
            error = error,
            warning = if (prefs.mode == RoutingMode.DIRECT) "DIRECT_MODE" else null,
            selected = selected(),
            quality = prefs.active?.quality.orEmpty(),
            ruleTarget = runtime.ruleTarget,
            lastSwitchAt = System.currentTimeMillis(),
            waitingForNetwork = false
        )
    }

    private fun stopCore() {
        val fd = tun ?: return
        // 原生侧借用描述符，先等它彻底退出才能让 Android 回收描述符编号。
        runCatching { MihomoNative.stop() }
        runCatching { fd.close() }
        tun = null
        AppProxy.setTunnelActive(false)
        state.value = state.value.copy(waitingForNetwork = false)
    }

    private fun shutdown(reason: String?) {
        stopCore()
        running?.yaml?.fill(0)
        running = null
        val owner = service
        service = null
        runCatching { owner?.finishSession() }
        val phase = when (reason) {
            null, "" -> VpnPhase.OFF
            "NEEDS_PERMISSION" -> VpnPhase.NEEDS_PERMISSION
            else -> VpnPhase.FAILED
        }
        state.value = VpnStatus(phase, error = reason?.takeIf { it.isNotEmpty() },
            errors = state.value.errors, failedChecks = state.value.health?.failures?.keys?.toList().orEmpty())
    }
}

internal fun ProxyPreferences.requiresRestart(next: ProxyPreferences): Boolean =
    scope != next.scope || mode != next.mode || activeId != next.activeId ||
        active?.revision != next.active?.revision ||
        !next.active?.selections.orEmpty().keys.containsAll(active?.selections.orEmpty().keys)
