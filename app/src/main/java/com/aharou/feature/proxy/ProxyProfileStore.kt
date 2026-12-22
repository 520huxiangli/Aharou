package com.aharou.feature.proxy

import android.content.Context
import com.aharou.core.net.UrlSafetyPolicy
import com.aharou.core.security.KeystoreCipher
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.Proxy
import java.net.UnknownHostException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request

@Singleton
class ProxyProfileStore @Inject constructor(@param:ApplicationContext private val context: Context) {
    private val directory = context.noBackupFilesDir.resolve("proxy-profiles")
    private val index = directory.resolve("index.enc")
    private val lock = Mutex()
    private val json = Json { ignoreUnknownKeys = true }
    private val state = MutableStateFlow(ProxyPreferences())
    private var loaded = false
    val prefs: StateFlow<ProxyPreferences> = state.asStateFlow()

    suspend fun snapshot(): ProxyPreferences = io { state.value }

    @Serializable
    private class Source(val id: String, val revision: Long, val yaml: String, val url: String?)

    private fun load() {
        state.value = if (Files.notExists(index.toPath())) ProxyPreferences() else {
            val saved = json.decodeFromString<ProxyPreferences>(index.decrypt())
            saved.copy(profiles = saved.profiles.map { profile ->
                if (profile.nodes.none(::isSubscriptionNotice)) profile else {
                    // 旧订阅如果已损坏，仍要让用户能删除或刷新它，不影响其它档案。
                    runCatching {
                        val config = ProxyYaml.parse(readSource(profile).yaml.toByteArray())
                        profile.copy(nodes = config.nodes, groups = config.groups, notices = config.notices,
                            selections = config.selections(profile.selections))
                    }.getOrDefault(profile)
                }
            })
        }
        loaded = true
    }

    private suspend fun <T> io(block: suspend () -> T): T = withContext(Dispatchers.IO) {
        try {
            lock.withLock { if (!loaded) load() }
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: LinkageError) {
            throw IllegalStateException("PROXY_CORE_UNAVAILABLE")
        } catch (_: Exception) {
            throw IllegalStateException("PROXY_PROFILE_FAILED")
        }
    }

    suspend fun importYaml(name: String, bytes: ByteArray): String = io {
        require(bytes.size in 1..ProxyYaml.MAX_BYTES)
        add(validName(name), bytes.copyOf(), null)
    }

    suspend fun subscribe(name: String, url: String): String = io {
        val title = validName(name)
        add(title, download(url), url.trim())
    }

    private fun validName(name: String): String = name.trim().also {
        require(it.length in 1..128 && it.none(Char::isISOControl))
    }

    private suspend fun add(name: String, bytes: ByteArray, url: String?): String {
        val config = validate(bytes)
        val id = UUID.randomUUID().toString()
        lock.withLock {
            val current = state.value
            val used = current.profiles.mapTo(mutableSetOf()) { it.name }
            var title = name
            var n = 2
            while (title in used) {
                val suffix = " (${n++})"
                title = name.take(128 - suffix.length) + suffix
            }
            val profile = ProxyProfile(id, title, url != null).updated(config)
            saveSource(profile, bytes, url, current.copy(
                profiles = current.profiles + profile,
                activeId = if (current.profiles.isEmpty()) id else current.activeId
            ))
        }
        return id
    }

    suspend fun refresh(id: String) = refresh(id, scheduled = false)

    internal suspend fun refreshScheduled(id: String) = refresh(id, scheduled = true)

    private suspend fun refresh(id: String, scheduled: Boolean): Unit = io {
        val previous = lock.withLock {
            val profile = state.value.profiles.singleOrNull { it.id == id }
            if (scheduled && (profile == null || profile.intervalHours == 0)) return@io
            requireNotNull(profile)
            require(profile.subscription)
            profile to readSource(profile)
        }
        val url = requireNotNull(previous.second.url)
        val bytes = download(url)
        val config = validate(bytes)
        lock.withLock {
            val current = state.value
            val profile = current.profiles.singleOrNull { it.id == id } ?: return@io
            if (profile.revision != previous.first.revision) return@io
            if (scheduled && profile.intervalHours != previous.first.intervalHours) return@io
            if (previous.second.yaml == bytes.decodeToString()) return@io
            val next = profile.updated(config)
            saveSource(next, bytes, url, current.replacing(next))
            sourceFile(profile).delete()
        }
        Unit
    }

    suspend fun setInterval(id: String, hours: Int) = io {
        require(hours in 0..8760)
        lock.withLock {
            val current = state.value
            val profile = current.profiles.single { it.id == id }
            require(profile.subscription)
            changeSchedule(profile, hours, current.replacing(profile.copy(intervalHours = hours)))
        }
    }

    suspend fun remove(id: String): Unit = io {
        lock.withLock {
            val current = state.value
            val profile = current.profiles.single { it.id == id }
            val next = current.copy(profiles = current.profiles - profile, activeId = current.activeId?.takeUnless { it == id })
            if (profile.intervalHours > 0) changeSchedule(profile, 0, next) else persist(next)
            sourceFile(profile).delete()
        }
        Unit
    }

    private fun changeSchedule(profile: ProxyProfile, hours: Int, next: ProxyPreferences) {
        ProxySubscriptionWorker.schedule(context, profile.id, hours)
        try {
            persist(next)
        } catch (error: Exception) {
            ProxySubscriptionWorker.schedule(context, profile.id, profile.intervalHours)
            throw error
        }
    }

    suspend fun activate(id: String) = change { current ->
        require(current.profiles.any { it.id == id })
        current.copy(activeId = id)
    }

    suspend fun setScope(scope: ProxyScope) = change { it.copy(scope = scope) }

    suspend fun setMode(mode: RoutingMode) = change { it.copy(mode = mode) }

    suspend fun select(group: String, node: String) = change { current ->
        val active = requireNotNull(current.active)
        require(active.groups.any { it.name == group && it.type == "select" && node in it.choices })
        current.replacing(active.copy(selections = active.selections + (group to node),
            managedGroups = active.managedGroups - group))
    }

    suspend fun setSort(sort: NodeSort) = change { it.copy(nodeSort = sort) }

    internal suspend fun saveQuality(expected: ProxyProfile, samples: Map<String, NodeQuality>) = change { current ->
        val active = current.active ?: return@change current
        if (active.id != expected.id || active.revision != expected.revision) return@change current
        val nodes = active.nodes.toSet()
        current.replacing(active.copy(quality = samples.filterKeys { it in nodes }).rebalance(System.currentTimeMillis()))
    }

    internal suspend fun chooseBest(expected: ProxyProfile, group: String, winner: String) = change { current ->
        val active = requireNotNull(current.active)
        require(active == expected && active.best(group, System.currentTimeMillis()) == winner)
        current.replacing(active.copy(selections = active.selections + (group to winner),
            managedGroups = active.managedGroups + group))
    }

    private suspend fun change(transform: (ProxyPreferences) -> ProxyPreferences) = io {
        lock.withLock { persist(transform(state.value)) }
    }

    suspend fun runtimeYaml(prefs: ProxyPreferences): ByteArray = io {
        val config = runtimeConfig(prefs)
        val active = requireNotNull(prefs.active)
        config.render(prefs.mode, active.selections)
    }

    internal suspend fun runtimeConfig(prefs: ProxyPreferences): ProxyYaml.Config = io {
        val active = requireNotNull(prefs.active)
        val source = lock.withLock {
            val profile = requireNotNull(state.value.active)
            require(profile.id == active.id && profile.revision == active.revision)
            readSource(profile)
        }
        ProxyYaml.parse(source.yaml.toByteArray())
    }

    private suspend fun validate(bytes: ByteArray): ProxyYaml.Config {
        currentCoroutineContext().ensureActive()
        val config = ProxyYaml.parse(bytes)
        val runtime = config.render(RoutingMode.RULE, emptyMap())
        try {
            check(MihomoNative.validate(MihomoNative.prepare(context, runtime), runtime).isEmpty())
        } finally {
            runtime.fill(0)
        }
        currentCoroutineContext().ensureActive()
        return config
    }

    private fun ProxyProfile.updated(config: ProxyYaml.Config) = copy(
        nodes = config.nodes,
        groups = config.groups,
        ruleCount = config.ruleCount,
        selections = config.selections(selections),
        notices = config.notices,
        managedGroups = managedGroups.filterTo(mutableSetOf()) { group ->
            config.groups.any { it.name == group && it.type == "select" && selections[group]?.let(it.choices::contains) == true }
        },
        quality = emptyMap(),
        revision = revision + 1
    )

    private fun ProxyPreferences.replacing(profile: ProxyProfile) = copy(
        profiles = profiles.map { if (it.id == profile.id) profile else it }
    )

    private fun sourceFile(profile: ProxyProfile) = directory.resolve("${profile.id}-${profile.revision}.enc")

    private fun readSource(profile: ProxyProfile): Source {
        val source = json.decodeFromString<Source>(sourceFile(profile).decrypt())
        require(source.id == profile.id && source.revision == profile.revision)
        return source
    }

    // 先写不可变版本，索引的原子替换是唯一提交点。失败时旧索引仍指向旧密文。
    private fun saveSource(profile: ProxyProfile, bytes: ByteArray, url: String?, next: ProxyPreferences) {
        val file = sourceFile(profile)
        val source = Source(profile.id, profile.revision, bytes.decodeToString(throwOnInvalidSequence = true), url)
        file.encrypt(json.encodeToString(source))
        try {
            persist(next)
        } catch (error: Exception) {
            file.delete()
            throw error
        }
    }

    private fun persist(next: ProxyPreferences) {
        if (next == state.value) return
        index.encrypt(json.encodeToString(next))
        state.value = next
    }

    private fun File.decrypt() = checkNotNull(KeystoreCipher.decryptBytesOrNull(readBytes()))
        .decodeToString(throwOnInvalidSequence = true)

    private fun File.encrypt(value: String) {
        val encrypted = KeystoreCipher.encryptBytes(value.toByteArray())
        check(directory.isDirectory || directory.mkdirs())
        val tmp = File.createTempFile("pending", ".enc", directory)
        try {
            tmp.outputStream().use { it.write(encrypted); it.fd.sync() }
            Files.move(tmp.toPath(), toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            tmp.delete()
        }
    }

    private val client by lazy {
        val safe = UrlSafetyPolicy.safeDns()
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(45, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .proxy(Proxy.NO_PROXY)
            .dns(object : Dns {
                override fun lookup(hostname: String) = safe.lookup(hostname).also { addresses ->
                    if (addresses.any { it.address.size == 16 && (it.address[0].toInt() and 0xfe) == 0xfc }) {
                        throw UnknownHostException()
                    }
                }
            })
            .build()
    }

    private fun download(url: String): ByteArray {
        val request = Request.Builder().url(ProxyYaml.subscriptionUrl(url)).header("User-Agent", "mihomo").build()
        client.newCall(request).execute().use { response ->
            check(response.code == 200)
            val body = requireNotNull(response.body)
            require(body.contentLength() <= ProxyYaml.MAX_BYTES)
            val input = body.byteStream()
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            val bytes = ByteArrayOutputStream()
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                require(bytes.size() + n <= ProxyYaml.MAX_BYTES)
                bytes.write(buffer, 0, n)
            }
            return bytes.toByteArray()
        }
    }
}
