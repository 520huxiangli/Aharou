package com.aharou.feature.proxy

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.aharou.core.net.UrlSafetyPolicy
import com.aharou.core.util.readFileHead
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import kotlinx.coroutines.CancellationException
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

private const val TRACE = "https://www.cloudflare.com/cdn-cgi/trace"
private const val DOWNLOAD = "https://speed.cloudflare.com/__down?bytes=5000000"
private const val SAMPLE_SIZE = 5_000_000
private val sites = linkedMapOf(
    "cloudflare" to TRACE,
    "google" to "https://www.google.com/generate_204",
    "youtube" to "https://www.youtube.com/generate_204",
    "github" to "https://github.com/robots.txt",
    "chatgpt" to "https://chatgpt.com/",
    "wikipedia" to "https://www.wikipedia.org/"
)

internal fun siteFailure(site: String, code: Int): String? = when {
    code !in 200..299 -> "HTTP_$code"
    (site == "google" || site == "youtube") && code != 204 -> "EXPECTED_204"
    else -> null
}

internal fun sampleRate(bytes: Int, nanos: Long): Int? = if (bytes != SAMPLE_SIZE || nanos <= 0) null
    else (bytes * 1_000_000_000L / nanos).coerceIn(1, Int.MAX_VALUE.toLong()).toInt()

internal class ProxyDiagnostics(private val context: Context) {
    private val base = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).dns(UrlSafetyPolicy.safeDns())
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .connectTimeout(8, TimeUnit.SECONDS).callTimeout(15, TimeUnit.SECONDS)
        .connectionPool(ConnectionPool(0, 1L, TimeUnit.SECONDS)).build()
    @Volatile private var stopped = false
    private val gate = Any()
    private var pending: okhttp3.Call? = null

    fun cancel() {
        synchronized(gate) {
            stopped = true
            pending?.cancel()
        }
    }

    private fun guard() {
        if (stopped) throw CancellationException("STALE_SESSION")
    }

    fun dns(): DnsReport {
        val hosts = listOf("www.google.com", "www.youtube.com").associateWith { host ->
            guard()
            val local = runCatching { Dns.SYSTEM.lookup(host) }.getOrDefault(emptyList())
            guard()
            val core = MihomoNative.dns(host == "www.youtube.com").split(',').filter { it.isNotEmpty() }
                .mapNotNull { runCatching { InetAddress.getByName(it) }.getOrNull() }
            val blocked = (local + core).any { UrlSafetyPolicy.isBlockedAddress(it) ||
                it is Inet6Address && (it.address[0].toInt() and 0xfe) == 0xfc }
            DnsComparison(local.size, core.size, local.any { it in core }, blocked)
        }
        // 不执行容器命令，以免体检触发 hosts 兜底。只返回配置计数，不上传内容。
        val roots = context.filesDir.listFiles().orEmpty().filter {
            (it.name == "rootfs" || it.name.startsWith("rootfs_")) && it.resolve("etc").isDirectory
        }
        fun lines(file: File): List<String> = runCatching {
            if (!file.isFile || file.canonicalFile != file.absoluteFile) emptyList()
            else readFileHead(file, 65536).decodeToString().lines()
        }.getOrDefault(emptyList())
        guard()
        return DnsReport(System.currentTimeMillis(), hosts, roots.size,
            roots.count { root -> lines(root.resolve("etc/resolv.conf")).any { it.trim().startsWith("nameserver ") } },
            roots.count { root -> lines(root.resolve("etc/hosts")).any { it.startsWith("# >>> Aharou DNS 兜底") } })
    }

    private fun family(v6: Boolean): OkHttpClient = base.newBuilder().dns(UrlSafetyPolicy.safeDns(object : Dns {
        override fun lookup(hostname: String): List<InetAddress> = Dns.SYSTEM.lookup(hostname)
            .filter { if (v6) it is Inet6Address else it is Inet4Address }
            .ifEmpty { throw UnknownHostException() }
    })).build()

    fun health(dns: DnsReport): ProxyHealth {
        val codes = linkedMapOf<String, Int>()
        val timing = linkedMapOf<String, Int>()
        val failed = linkedMapOf<String, String>()
        if (!dns.resolved) failed["dns"] = "DNS_CHECK"
        fun checkUrl(name: String, url: String, client: OkHttpClient, read: (Response, Long) -> Unit): Boolean {
            guard()
            val started = System.nanoTime()
            val call = client.newCall(Request.Builder().url(url).header("Accept-Encoding", "identity").build())
            synchronized(gate) { guard(); pending = call }
            try {
                call.execute().use { response ->
                    if (name in sites) codes[name] = response.code
                    timing[name] = ((System.nanoTime() - started) / 1_000_000).toInt()
                    val error = siteFailure(name, response.code)
                    if (error != null) failed[name] = error else read(response, started)
                }
            } catch (e: IOException) {
                guard()
                if (name in sites && name !in codes) codes[name] = 0
                failed[name] = when (e) {
                    is SSLException -> "TLS"
                    is UnknownHostException -> "DNS"
                    is InterruptedIOException -> "TIMEOUT"
                    else -> "IO"
                }
            } finally {
                synchronized(gate) { pending = null }
            }
            return name !in failed
        }
        var location: String? = null
        for ((name, url) in sites) checkUrl(name, url, base) { response, _ ->
            if (name == "cloudflare") {
                location = response.peekBody(4096L).string().lineSequence().firstOrNull { it.startsWith("loc=") }
                    ?.substringAfter('=')?.trim()?.takeIf { it.matches(Regex("[A-Z]{2}")) }
                if (location == null) failed[name] = "NO_LOCATION"
            }
        }
        val ipv4 = checkUrl("ipv4", TRACE, family(false)) { _, _ -> }
        val ipv6 = checkUrl("ipv6", TRACE, family(true)) { _, _ -> }
        var speed: Int? = null
        checkUrl("download", DOWNLOAD, base.newBuilder().callTimeout(30, TimeUnit.SECONDS).build()) { response, start ->
            val body = response.body
            if (response.code != 200 || body == null || body.contentType()?.type == "text") {
                failed["download"] = "INVALID_RESPONSE"
            } else {
                val input = body.byteStream()
                val buffer = ByteArray(32768)
                var total = 0
                while (total <= SAMPLE_SIZE) {
                    guard()
                    val n = input.read(buffer, 0, minOf(buffer.size, SAMPLE_SIZE + 1 - total))
                    if (n < 0) break
                    total += n
                }
                speed = sampleRate(total, System.nanoTime() - start)
                if (speed == null) failed["download"] = "SIZE_MISMATCH"
            }
        }
        guard()
        return ProxyHealth(System.currentTimeMillis(), dns.resolved, ipv4, ipv6, location, codes, speed, timing, failed)
    }
}
