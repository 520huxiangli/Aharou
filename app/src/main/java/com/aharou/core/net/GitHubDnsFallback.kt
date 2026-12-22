package com.aharou.core.net

import com.aharou.core.util.FileLogger
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * 容器内域名解析兜底。
 *
 * 国内网络常见域名被 DNS 污染（github.com、cnb.cool 都遇到过），容器内 git clone/pull/push 报
 * 「Could not resolve host」。这里把可用 IP 写进容器 rootfs 的 /etc/hosts 绕开污染。
 *
 * 判据为什么不看「宿主侧能否解析」：宿主走 Android 系统 resolver，容器走 rootfs 里的
 * resolv.conf，两者可以不一致——实测这台设备上宿主能解析 github.com 而容器不能。所以
 * 判据落到容器实际读取的 hosts 文件：没有我们写的条目（或条目过期）才注入。
 *
 * 域名来源有两条：默认名单（GitHub 三件套）与调用方传入的「命令里出现的域名」。
 * 后者让新站点不必改代码就能兜底——git 命令的 URL 里是什么域名，就保证什么域名可解析。
 *
 * IP 来源按优先级：宿主侧解析 → DoH（阿里 HTTP 接口，国内可达）→ 内置种子 IP（仅 GitHub）。
 * 候选都要通过 443 探测才采用，避免写进一个连不上的地址。
 */
object GitHubDnsFallback {

    private const val TAG = "GitHubDnsFallback"

    /** 默认兜底域名。codeload 供 tarball 下载，api 供版本查询，raw/objects 供单文件与 Release 资产。 */
    private val DEFAULT_HOSTS = listOf(
        "github.com",
        "codeload.github.com",
        "api.github.com",
        "raw.githubusercontent.com",
        "objects.githubusercontent.com",
    )

    /** 只处理形如 a.b 的域名，挡掉命令里扫到的文件路径、`origin` 之类的假阳性。 */
    private val HOST_RE = Regex("""^[a-z0-9][a-z0-9.-]*\.[a-z]{2,}$""")

    private const val DOH_ENDPOINT = "https://223.5.5.5/resolve"
    private const val CONNECT_TIMEOUT_MS = 2500L
    private const val PROBE_TIMEOUT_MS = 1800
    private const val SPEED_READ_TIMEOUT_MS = 3000

    /**
     * 探测总预算。核心下载域名会并发做轻量 HTTPS 测速，预算设到 6000ms，
     * 通过后台线程池并发执行以避免单点拖慢。
     */
    private const val TOTAL_BUDGET_MS = 6000L

    /** 同一批域名的两次注入检查最小间隔：注入含解析与写文件，不该随每条容器命令跑。 */
    private const val CHECK_INTERVAL_MS = 5 * 60 * 1000L

    /** 探活结果缓存有效期：与检查间隔一致，避免命令密集时反复做 TCP 探测。 */
    private const val REACHABILITY_TTL_MS = 5 * 60 * 1000L

    /** 测速结果缓存有效期：30 分钟内复用最佳测速结论，避免每条 git 命令重新测速。 */
    private const val SPEED_CACHE_TTL_MS = 30 * 60 * 1000L

    /** 已注入内容的保留时长：24 小时过期重新解析测速，慢 IP 最多影响一天。 */
    private const val REFRESH_AFTER_MS = 24 * 3600 * 1000L

    /** 并发测速最多取前几个候选公网 IP，控制探测开销。 */
    private const val MAX_SPEED_CANDIDATES = 4

    /** 测速最多读取 64 KiB 即可区分快慢节点。 */
    private const val SPEED_PROBE_MAX_BYTES = 65536

    /** 需要测速择优的核心下载域名（其余域名只做 443 可达探测）。 */
    private val SPEED_TEST_HOSTS = setOf("github.com", "codeload.github.com")

    private const val BEGIN_MARKER = "# >>> Aharou DNS 兜底（解析失败时注入，整段删掉即还原）"
    private const val END_MARKER = "# <<< Aharou DNS 兜底"
    private const val STAMP_PREFIX = "# injected-at: "

    /** 只对 GitHub 有意义：别的域名解析不出来就该老老实实失败，不能瞎填。 */
    private val SEED_IPS = mapOf(
        "github.com" to listOf("140.82.114.3", "20.205.243.166", "140.82.112.3", "140.82.113.4"),
        "api.github.com" to listOf("20.205.243.168", "140.82.113.6", "140.82.114.6"),
        "codeload.github.com" to listOf("20.205.243.165", "140.82.114.9"),
        "raw.githubusercontent.com" to listOf("185.199.110.133", "185.199.108.133", "185.199.111.133"),
        "objects.githubusercontent.com" to listOf("185.199.110.133", "185.199.108.133"),
    )

    /**
     * 在线 hosts 列表（GitHub520 社区维护，国内可直连）。
     *
     * 静态种子只能拦住「某个 IP 当下能用」，GitHub 轮换后就全失效；这份列表由社区定期更新，
     * 能持续提供新地址。**但它只当候选**：实测同一份列表里 `140.82.113.4` 在本机超时、
     * `140.82.114.3` 才通，不等于运营商之间都一致——所以拉回来也要逐个 443 探活。
     */
    private const val ONLINE_HOSTS_URL = "https://raw.hellogithub.com/hosts"

    /** 在线列表的内存缓存时长：它一天才更新几次，没必要每次命令都拉。 */
    private const val ONLINE_HOSTS_TTL_MS = 6 * 3600 * 1000L

    @Volatile
    private var onlineHosts: Map<String, List<String>> = emptyMap()

    @Volatile
    private var onlineHostsAt = 0L

    @Volatile
    private var lastCheckAt = 0L

    @Volatile
    private var lastTargets: List<String> = emptyList()

    /**
     * 探活结果缓存。命令里扫出的域名每条都可能不同，而「目标集合变了就跳过节流」那条
     * 会把探活放大成每秒一次 TCP 连接（线上实测一天 320 次重解析）。IP 可达性不会秒级变化，
     * 给结果加 5 分钟缓存，让重复探活归零；真失效了最坏也就多等一个周期。
     */
    /** 轻量测速结果：bytesRead <= 0 表示未拿到 HTTP 响应体（可能仅 TCP 可达或超时）。 */
    internal data class SpeedProbeResult(
        val ip: String,
        val reachable: Boolean,
        val bytesRead: Int,
        val elapsedMs: Long,
    ) {
        val throughputKBps: Double
            get() = if (bytesRead > 0 && elapsedMs > 0L) bytesRead * 1000.0 / 1024.0 / elapsedMs else 0.0
    }

    private data class CachedSpeedSelection(
        val ip: String,
        val speedKBps: Double,
        val elapsedMs: Long,
        val at: Long,
    )

    private val reachabilityCache = ConcurrentHashMap<String, Pair<Boolean, Long>>()
    private val speedSelectionCache = ConcurrentHashMap<String, CachedSpeedSelection>()
    private val probeExecutor = Executors.newCachedThreadPool()

    /** 测试可替换的探活与测速钩子，生产环境默认直连真测。 */
    internal var reachableProber: (String, String) -> Boolean = ::isReachable
    internal var speedProber: (host: String, ip: String) -> SpeedProbeResult = ::probeHttpsSpeed
    internal var candidateCollector: ((String) -> List<String>)? = null

    private val hostsLock = Any()
    private var generation = 0L
    private var suspended = false
    private var lastRoot: File? = null

    // 只串行化文件提交，不能让 VPN 切换等候网络探测。旧网络的探测即便稍后返回也不得回写。
    internal fun tunnelChanged(filesDir: File, active: Boolean) = synchronized(hostsLock) {
        generation++
        suspended = active
        invalidateCaches()
        filesDir.listFiles()?.filter { it.name == "rootfs" || it.name.startsWith("rootfs_") }?.forEach { root ->
            runCatching { updateBlock(root, "") }.onFailure { FileLogger.w(TAG, "未能移除容器的域名兜底块") }
        }
    }

    internal fun clearTestCaches() = invalidateCaches()

    private fun invalidateCaches() {
        lastRoot = null
        lastCheckAt = 0L
        lastTargets = emptyList()
        reachabilityCache.clear()
        speedSelectionCache.clear()
    }

    private val dohClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .connectTimeout(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .build()
    }

    /**
     * 确保 [rootfs] 里的 /etc/hosts 含 [extraHosts] 与默认名单中可用域名的解析。
     *
     * @return 实际写入时返回写入内容，未改动返回 null。
     */
    fun ensureResolvable(
        rootfs: File,
        extraHosts: List<String> = emptyList(),
        forceRefresh: Boolean = false
    ): String? {
        val targets = (DEFAULT_HOSTS + extraHosts)
            .map { it.trim().lowercase() }
            .filter { HOST_RE.matches(it) }
            .distinct()
        if (targets.isEmpty()) return null

        // 节流按「目标集合」判定：同一批域名 5 分钟内不重复检查，但换了新域名（比如从
        // github 换到 cnb.cool）要立刻处理，否则用户克隆失败后重试依然被跳过。
        val now = System.currentTimeMillis()
        val epoch = synchronized(hostsLock) {
            if (suspended) {
                runCatching { updateBlock(rootfs, "") }
                return null
            }
            if (!forceRefresh && lastRoot == rootfs && targets == lastTargets && now - lastCheckAt in 0 until CHECK_INTERVAL_MS) return null
            lastRoot = rootfs
            lastTargets = targets
            lastCheckAt = now
            generation
        }
        val hostsFile = File(rootfs, "etc/hosts")
        val existing = runCatching { if (hostsFile.isFile && hostsFile.canonicalFile == hostsFile.absoluteFile) hostsFile.readText() else "" }.getOrNull() ?: return null

        // 已注入的块覆盖了本次全部目标、未过期，且里面的 IP 还连得上，才不动。新鲜度写进文件本身，
        // 进程重启后依然有效（lastCheckAt 只是进程内的节流）。
        val injected = parseBlock(existing)
        if (!forceRefresh && injected != null && !isStale(injected.stamp, now) && targets.all { it in injected.hosts }) {
            // 假 IP（198.18.x.x 之类）也要当成失效：它们被 VPN 接管后照样「可达」，
            // 但容器里的 git 会一直失败——不这样判，旧条目会一直续命。
            val alive = injected.entries
                .all { (ip, host) -> host in targets && isUsableIp(ip) && isReachableCached(host, ip) }
            if (alive) return null
            FileLogger.i(
                TAG,
                "已注入的 hosts 条目已失效（连不上或是保留网段的假 IP），重新解析：" +
                    injected.entries.joinToString { "${it.second}→${it.first}" }
            )
        }

        val resolved = targets.mapNotNull { host -> pickBestIp(host, forceRefresh)?.let { host to it } }
        if (resolved.isEmpty()) {
            synchronized(hostsLock) {
                if (epoch == generation && hostsFile.isFile && runCatching { hostsFile.readText() == existing }.getOrDefault(false)) {
                    runCatching { updateBlock(rootfs, "") }
                }
            }
            FileLogger.w(TAG, "解析不出可用地址，放弃注入：${targets.joinToString()}")
            return null
        }

        // 用标记包裹注入块，替换时整段摘掉即可，不会误删系统原有条目。
        val content = buildString {
            appendLine(BEGIN_MARKER)
            appendLine("$STAMP_PREFIX$now")
            resolved.forEach { (host, picked) -> appendLine("${picked.ip} $host") }
            appendLine(END_MARKER)
        }
        return runCatching {
            synchronized(hostsLock) {
                if (epoch != generation || suspended) return null
                updateBlock(rootfs, content)
            }
            val summary = resolved.joinToString { (host, picked) ->
                if (picked.speedKBps > 0.0) {
                    "$host→${picked.ip}(${"%.1f".format(picked.speedKBps)} KB/s, ${picked.elapsedMs}ms)"
                } else {
                    "$host→${picked.ip}"
                }
            }
            FileLogger.i(TAG, "已注入 hosts：$summary")
            content
        }.onFailure {
            FileLogger.w(TAG, "写入 rootfs hosts 失败：${hostsFile.absolutePath}（${it.message}）")
        }.getOrNull()
    }

    private data class InjectedBlock(val stamp: Long, val entries: List<Pair<String, String>>) {
        /** 块里写过的域名（与 [entries] 同源，按写入顺序）。 */
        val hosts: List<String> get() = entries.map { it.second }
    }

    private fun parseBlock(content: String): InjectedBlock? {
        val lines = content.lineSequence().toList()
        val begin = lines.indexOfFirst { it.trim() == BEGIN_MARKER }
        val end = lines.indexOfFirst { it.trim() == END_MARKER }
        if (begin < 0 || end <= begin) return null
        val body = lines.subList(begin + 1, end)
        val stamp = body.firstOrNull { it.trim().startsWith(STAMP_PREFIX.trim()) }
            ?.substringAfter(STAMP_PREFIX)
            ?.trim()
            ?.toLongOrNull()
            ?: return null
        val entries = body.filterNot { it.trim().startsWith(STAMP_PREFIX.trim()) }
            .mapNotNull { line ->
                val parts = line.trim().split(Regex("\\s+"))
                if (parts.size < 2) null else parts[0] to parts[1]
            }
        return InjectedBlock(stamp, entries)
    }

    private val managedBlock = Regex(
        "(?m)^${Regex.escape(BEGIN_MARKER)}\\r?\\n${Regex.escape(STAMP_PREFIX)}[0-9]+\\r?\\n" +
            "(?:[0-9.]+[ \\t]+[A-Za-z0-9.-]+\\r?\\n)*${Regex.escape(END_MARKER)}(?:\\r?\\n|$)"
    )

    internal fun stripBlock(content: String): String = managedBlock.replace(content, "")

    private fun updateBlock(root: File, block: String) {
        val file = File(root, "etc/hosts")
        if (block.isEmpty() && !file.isFile) return
        if (file.canonicalFile != file.absoluteFile || Files.isSymbolicLink(file.toPath())) return
        val before = if (file.exists()) file.readText() else ""
        val clean = stripBlock(before)
        val next = clean + (if (block.isNotEmpty() && clean.isNotEmpty() && !clean.endsWith('\n')) "\n" else "") + block
        if (next == before) return
        val dir = requireNotNull(file.parentFile)
        check(dir.isDirectory || dir.mkdirs())
        val tmp = File.createTempFile("hosts-", ".new", dir)
        try {
            tmp.writeText(next)
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            tmp.delete()
        }
    }

    private fun isStale(stamp: Long, now: Long): Boolean = now - stamp > REFRESH_AFTER_MS

    private data class PickedIp(val ip: String, val speedKBps: Double = 0.0, val elapsedMs: Long = 0L)

    /** 带缓存的探活：同一 IP 在 [REACHABILITY_TTL_MS] 内只真正连一次。 */
    private fun isReachableCached(host: String, ip: String): Boolean {
        val now = System.currentTimeMillis()
        val key = "$host/$ip"
        reachabilityCache[key]?.let { (alive, at) ->
            if (now - at < REACHABILITY_TTL_MS) return alive
        }
        val alive = reachableProber(host, ip)
        reachabilityCache[key] = alive to now
        return alive
    }

    /**
     * 是不是能写进 hosts 的真实公网地址。
     *
     * **保留网段一律拒绝**：开着 Clash 类 TUN 代理时，DNS 会返回 198.18.x.x 的 fake-ip，
     * 它对 `isReachable` 也是通的（TCP 被 VPN 接管），但写进容器 hosts 后 GitHub 全断，
     * 用户只能手动删 hosts——这就是「修好了又被重写」的根因。
     */
    private fun isUsableIp(ip: String): Boolean {
        val bytes = runCatching { InetAddress.getByName(ip).address }.getOrNull() ?: return false
        if (bytes.size != 4) return false
        val b0 = bytes[0].toInt() and 0xff
        val b1 = bytes[1].toInt() and 0xff
        return when {
            b0 == 0 -> false                     // 0.0.0.0/8
            b0 == 10 -> false                    // 私有
            b0 == 127 -> false                   // 回环
            b0 == 169 && b1 == 254 -> false      // link-local
            b0 == 172 && b1 in 16..31 -> false   // 私有
            b0 == 192 && b1 == 168 -> false      // 私有
            b0 == 100 && b1 in 64..127 -> false  // CGNAT
            b0 == 198 && b1 in 18..19 -> false   // 基准测试保留（fake-ip 常用）
            b0 >= 224 -> false                   // 组播与保留
            else -> true
        }
    }

    /**
     * 挑选最佳可用 IP：
     * - 核心下载域名（github.com / codeload.github.com）对前几个候选并发做轻量 HTTPS 测速，选吞吐最快者；
     * - 其余域名按优先级挑第一个 443 可达的公网 IP。
     */
    private fun pickBestIp(host: String, forceRefresh: Boolean = false): PickedIp? {
        if (host in SPEED_TEST_HOSTS) {
            val now = System.currentTimeMillis()
            if (!forceRefresh) {
                speedSelectionCache[host]?.let { cached ->
                    if (now - cached.at < SPEED_CACHE_TTL_MS && isUsableIp(cached.ip) && isReachableCached(host, cached.ip)) {
                        return PickedIp(cached.ip, cached.speedKBps, cached.elapsedMs)
                    }
                }
            }
            val candidates = collectCandidateIps(host).take(MAX_SPEED_CANDIDATES)
            if (candidates.isNotEmpty()) {
                val results = probeSpeedConcurrently(host, candidates)
                val bestWithBytes = results
                    .filter { it.reachable && it.bytesRead > 0 }
                    .maxByOrNull { it.throughputKBps }
                val picked = bestWithBytes ?: results.firstOrNull { it.reachable }
                if (picked != null) {
                    val speed = picked.throughputKBps
                    speedSelectionCache[host] = CachedSpeedSelection(picked.ip, speed, picked.elapsedMs, now)
                    reachabilityCache["$host/${picked.ip}"] = true to now
                    FileLogger.d(
                        TAG,
                        "$host 候选测速: " + results.joinToString { r ->
                            if (!r.reachable) "${r.ip}=不可达"
                            else if (r.bytesRead > 0) "${r.ip}=${"%.1f".format(r.throughputKBps)}KB/s(${r.elapsedMs}ms)"
                            else "${r.ip}=仅握手(${r.elapsedMs}ms)"
                        } + " -> 选用 ${picked.ip}"
                    )
                    return PickedIp(picked.ip, speed, picked.elapsedMs)
                }
            }
        }
        return pickIp(host)?.let { PickedIp(it) }
    }

    private fun collectCandidateIps(host: String): List<String> {
        candidateCollector?.let { collector ->
            return collector(host).filter { isUsableIp(it) }.distinct()
        }
        val candidates = LinkedHashSet<String>()
        resolveOnHost(host)?.takeIf { isUsableIp(it) }?.let { candidates.add(it) }
        resolveViaDoh(host)?.takeIf { isUsableIp(it) }?.let { candidates.add(it) }
        SEED_IPS[host]?.forEach { ip -> if (isUsableIp(ip)) candidates.add(ip) }
        if (candidates.size < MAX_SPEED_CANDIDATES && host in DEFAULT_HOSTS) {
            onlineSeedFor(host).forEach { ip -> if (isUsableIp(ip)) candidates.add(ip) }
        }
        return candidates.toList()
    }

    private fun probeSpeedConcurrently(host: String, candidates: List<String>): List<SpeedProbeResult> {
        val tasks = candidates.map { ip -> Callable { speedProber(host, ip) } }
        return runCatching {
            val futures = probeExecutor.invokeAll(tasks, TOTAL_BUDGET_MS, TimeUnit.MILLISECONDS)
            futures.mapIndexed { index, future ->
                if (future.isDone && !future.isCancelled) {
                    runCatching { future.get() }.getOrElse { SpeedProbeResult(candidates[index], false, 0, TOTAL_BUDGET_MS) }
                } else {
                    SpeedProbeResult(candidates[index], false, 0, TOTAL_BUDGET_MS)
                }
            }
        }.getOrElse { emptyList() }
    }

    /**
     * 轻量 HTTPS 测速：连上 443 后走 TLS 测真实 HTTP 吞吐（读最多 64 KiB 计时）。
     *
     * 对 `github.com` 直接测 `/git/git/info/refs?service=git-upload-pack`（与实际 `git clone` 同一路由），
     * 避免出现「`/robots.txt` 秒通但 `git-upload-pack` 节点卡死」的假阳性；
     * 连接超时与读取超时分开设置，防止 TLS 握手略慢就把读包时间全吃光。
     */
    private fun probeHttpsSpeed(host: String, ip: String): SpeedProbeResult {
        val started = System.currentTimeMillis()
        var tlsReached = false
        var total = 0
        val probePath = if (host == "github.com") "/git/git/info/refs?service=git-upload-pack" else "/robots.txt"
        return runCatching {
            Socket().use { raw ->
                raw.soTimeout = SPEED_READ_TIMEOUT_MS
                raw.connect(InetSocketAddress(ip, 443), PROBE_TIMEOUT_MS)
                val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
                (factory.createSocket(raw, host, 443, true) as SSLSocket).use { ssl ->
                    ssl.soTimeout = SPEED_READ_TIMEOUT_MS
                    ssl.sslParameters = ssl.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
                    ssl.startHandshake()
                    tlsReached = true
                    val req = "GET $probePath HTTP/1.1\r\nHost: $host\r\nUser-Agent: git/2.40\r\nConnection: close\r\n\r\n"
                    val out = ssl.outputStream
                    out.write(req.toByteArray(Charsets.US_ASCII))
                    out.flush()
                    val inp = ssl.inputStream
                    val buf = ByteArray(8192)
                    while (total < SPEED_PROBE_MAX_BYTES) {
                        val n = inp.read(buf, 0, minOf(buf.size, SPEED_PROBE_MAX_BYTES - total))
                        if (n <= 0) break
                        total += n
                    }
                    val elapsed = (System.currentTimeMillis() - started).coerceAtLeast(1L)
                    SpeedProbeResult(ip, reachable = true, bytesRead = total, elapsedMs = elapsed)
                }
            }
        }.getOrElse {
            val elapsed = (System.currentTimeMillis() - started).coerceAtLeast(1L)
            SpeedProbeResult(ip, reachable = tlsReached, bytesRead = total, elapsedMs = elapsed)
        }
    }

    /** 按优先级挑一个 443 实测可达的真实 IP；超出总预算就放弃。 */
    private fun pickIp(host: String): String? {
        candidateCollector?.let { return it(host).firstOrNull { ip -> isUsableIp(ip) && isReachableCached(host, ip) } }
        val deadline = System.currentTimeMillis() + TOTAL_BUDGET_MS

        // 宿主侧解析走 Android 系统 resolver，命中缓存时极快，拿到的 IP 也最贴近本机网络。
        // 宿主能解析不代表容器能解析，但 IP 只要真通就能用，所以这里只把它当候选。
        resolveOnHost(host)?.let { if (isUsableIp(it) && isReachableCached(host, it)) return it }

        if (System.currentTimeMillis() < deadline) {
            resolveViaDoh(host)?.let { if (isUsableIp(it) && isReachableCached(host, it)) return it }
        }
        SEED_IPS[host]?.let { seeds ->
            for (ip in seeds) {
                if (System.currentTimeMillis() >= deadline) break
                if (isUsableIp(ip) && isReachableCached(host, ip)) return ip
            }
        }
        // 前面全落空才拉在线列表：它有网给开销，不能拖慢每一条命令
        if (host in DEFAULT_HOSTS) {
            for (ip in onlineSeedFor(host)) {
                if (System.currentTimeMillis() >= deadline) break
                if (isUsableIp(ip) && isReachableCached(host, ip)) return ip
            }
        }
        return null
    }

    private fun resolveOnHost(host: String): String? =
        runCatching { InetAddress.getByName(host).hostAddress }.getOrNull()

    /** IPV4 字面量（在线 hosts 只收 A 记录，IPv6 写进容器 hosts 对 git 没帮助）。 */
    private val IPV4_RE = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")

    /**
     * 在线 hosts 列表中的候选（带缓存）。拉取失败就返回空，不影响其他兜底。
     */
    private fun onlineSeedFor(host: String): List<String> {
        val now = System.currentTimeMillis()
        if (now - onlineHostsAt > ONLINE_HOSTS_TTL_MS) {
            onlineHostsAt = now
            val body = runCatching {
                dohClient.newCall(Request.Builder().url(ONLINE_HOSTS_URL).build())
                    .execute().use { if (it.isSuccessful) it.body?.string() else null }
            }.onFailure { FileLogger.w(TAG, "拉取在线 hosts 失败", it) }.getOrNull()
            onlineHosts = body?.let { runCatching { parseOnlineHosts(it) }.getOrDefault(emptyMap()) }
                ?: emptyMap()
        }
        return onlineHosts[host].orEmpty()
    }

    /** 解析 hosts 格式：`IP 域名 [域名...]`，`#` 后面是注释。 */
    private fun parseOnlineHosts(text: String): Map<String, List<String>> {
        val out = mutableMapOf<String, MutableList<String>>()
        text.lineSequence().forEach { raw ->
            val line = raw.substringBefore('#').trim()
            if (line.isEmpty()) return@forEach
            val parts = line.split(Regex("\\s+"))
            if (parts.size < 2 || !IPV4_RE.matches(parts[0])) return@forEach
            parts.drop(1).forEach { name ->
                val h = name.trim().lowercase()
                if (HOST_RE.matches(h)) out.getOrPut(h) { mutableListOf() }.add(parts[0])
            }
        }
        return out
    }

    /**
     * 经阿里公共 DNS 的 HTTP 接口查 A 记录。
     * 污染发生在本地递归解析环节，这个接口由阿里代答，且国内可达。
     */
    private fun resolveViaDoh(host: String): String? = runCatching {
        val url = "$DOH_ENDPOINT?name=$host&type=A"
        val body = dohClient.newCall(Request.Builder().url(url).build())
            .execute()
            .use { if (it.isSuccessful) it.body?.string() else null }
            ?: return@runCatching null
        JSONObject(body)
            .optJSONArray("Answer")
            ?.let { arr ->
                (0 until arr.length())
                    .mapNotNull { arr.optJSONObject(it) }
                    .firstOrNull { it.optInt("type") == 1 }
                    ?.optString("data")
                    ?.takeIf { it.isNotBlank() }
            }
    }.onFailure { FileLogger.d(TAG, "DoH 查询失败：$host（${it.message}）") }.getOrNull()

    // 端口可达不代表证书属于目标域名，同一 IP 上其他网站的握手不能复用。
    private fun isReachable(host: String, ip: String): Boolean = runCatching {
        Socket().use { socket ->
            socket.connect(InetSocketAddress(ip, 443), PROBE_TIMEOUT_MS)
            val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
            (factory.createSocket(socket, host, 443, true) as SSLSocket).use { tls ->
                tls.soTimeout = PROBE_TIMEOUT_MS
                tls.sslParameters = tls.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
                tls.startHandshake()
            }
        }
        true
    }.getOrDefault(false)
}
