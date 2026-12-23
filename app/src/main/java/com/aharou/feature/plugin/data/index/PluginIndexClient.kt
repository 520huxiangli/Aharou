package com.aharou.feature.plugin.data.index

import android.content.Context
import com.aharou.core.util.FileLogger
import com.aharou.feature.plugin.data.PluginStoreSettingsRepository
import com.aharou.feature.plugin.domain.PluginApi
import com.aharou.feature.plugin.domain.SemVer
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import java.net.URI
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.serialization.SerialName
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.Serializable
import okhttp3.CacheControl
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

data class PluginIndexSnapshot(
    val index: PluginIndexDocument,
    val stale: Boolean,
    val fetchedAt: Long
)

data class PluginReleaseAsset(
    val version: String,
    val name: String,
    val url: String,
    val size: Long,
    val sha256: String? = null
)

data class DownloadedPluginPackage(
    val file: File,
    val asset: PluginReleaseAsset
)

/** 插件仓库的公开指标：星标数、资产累计下载量、最新正式版的更新说明。 */
data class PluginRepoStats(
    val stars: Int,
    val downloads: Long,
    val latestReleaseNotes: String?
)

class PluginIndexException(message: String, cause: Throwable? = null) : IOException(message, cause)

class NoMatchingReleaseException(message: String) : IOException(message)

@Singleton
class PluginIndexClient @Inject constructor(
    @param:ApplicationContext private val context: Context,
    client: OkHttpClient,
    private val storeSettings: PluginStoreSettingsRepository
) {
    private val http = client.newBuilder()
        .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
        .callTimeout(60, java.util.concurrent.TimeUnit.SECONDS)
        .cache(null)
        .build()

    /**
     * 下载专用客户端：64 MiB 的包在慢速镜像上远超 60 秒，整包 callTimeout 必须放开；
     * readTimeout 仍保留，卡住不吐数据时照样会超时。
     */
    private val downloadHttp = http.newBuilder()
        .callTimeout(0, java.util.concurrent.TimeUnit.SECONDS)
        .build()

    private val cacheRoot = File(context.filesDir, "plugin-index-cache")

    /** 仓库指标一小时内的内存缓存：进详情时会反复取，不缓存会被 GitHub 限流。 */
    private data class RepoStatsCacheEntry(val stats: PluginRepoStats, val fetchedAt: Long)
    private val repoStatsCache = java.util.concurrent.ConcurrentHashMap<String, RepoStatsCacheEntry>()

    private val hostAppVersion: SemVer? = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName?.let(SemVer::parse)
    }.getOrNull()

    suspend fun fetchIndex(source: PluginIndexSource, forceRefresh: Boolean = false): PluginIndexSnapshot =
        withContext(Dispatchers.IO) {
            val cached = cacheFile(source)
            val url = accelerated(source.indexUrl)
            val bytes = try {
                getBytes(url, MAX_INDEX_BYTES, noCache = forceRefresh)
            } catch (e: IOException) {
                if (forceRefresh) throw e
                val fallback = readCache(cached) ?: throw e
                return@withContext PluginIndexSnapshot(fallback, stale = true, fetchedAt = cached.lastModified())
            }
            val index = PluginIndexParser.parse(bytes)
            writeCache(cached, bytes)
            PluginIndexSnapshot(index, stale = false, fetchedAt = System.currentTimeMillis())
        }

    /** 只读缓存：命中时返回 stale 快照，供商店先展示再等网络刷新。 */
    suspend fun readCachedIndex(source: PluginIndexSource): PluginIndexSnapshot? = withContext(Dispatchers.IO) {
        val file = cacheFile(source)
        val index = readCache(file) ?: return@withContext null
        PluginIndexSnapshot(index, stale = true, fetchedAt = file.lastModified())
    }

    fun isCompatible(plugin: PluginIndexPlugin): Boolean {
        // AiCode 商店用插件接口版本作门槛，与 App 版本不同源；有它就优先按宿主 API 判断。
        plugin.minPluginApiVersion?.let { raw ->
            val minimum = SemVer.parse(raw) ?: return false
            return PluginApi.VERSION >= minimum
        }
        val minimum = plugin.minAppVersion?.let { SemVer.parse(it) ?: return false } ?: return true
        val current = hostAppVersion ?: return true
        // 开发 / RC 构建按同一 major.minor.patch 的正式版看待；
        // 最低版本本身是预发布时，仍按完整版本比较。
        val comparable = if (minimum.preRelease.isEmpty()) {
            SemVer(current.major, current.minor, current.patch)
        } else {
            current
        }
        return comparable >= minimum
    }

    /** 插件仓库公开指标；非 GitHub 仓库或网络/限流失败时返回 null（不影响其余内容）。 */
    suspend fun fetchRepoStats(plugin: PluginIndexPlugin): PluginRepoStats? = withContext(Dispatchers.IO) {
        val (owner, repo) = parseGitHubRepo(plugin.repository) ?: return@withContext null
        val key = "$owner/$repo"
        val now = System.currentTimeMillis()
        repoStatsCache[key]?.takeIf { now - it.fetchedAt < REPO_STATS_TTL_MS }?.let { return@withContext it.stats }
        val stats = runCatching {
            val info: GitHubRepoInfo = apiGet("$GITHUB_API/repos/$owner/$repo")
            val releases = runCatching {
                apiGet<List<GitHubRelease>>("$GITHUB_API/repos/$owner/$repo/releases?per_page=30")
            }.getOrElse { emptyList() }
            val latest = releases.firstOrNull { !it.draft && !it.prerelease }
            PluginRepoStats(
                stars = info.stars,
                downloads = releases.sumOf { release -> release.assets.sumOf { it.downloadCount } },
                latestReleaseNotes = latest?.body?.trim()?.takeIf { it.isNotEmpty() }
            )
        }.onFailure { FileLogger.w(TAG, "读取插件仓库指标失败: $owner/$repo", it) }.getOrNull()
        if (stats != null) repoStatsCache[key] = RepoStatsCacheEntry(stats, now)
        stats
    }

    /**
     * 解析插件对应的 Release 资产。
     * version 为空时取 latest Release 中 `{id}_*.zip` 的最高版本；有 version 时精确查找 `{id}_{version}.zip`。
     */
    suspend fun resolveRelease(plugin: PluginIndexPlugin): PluginReleaseAsset = withContext(Dispatchers.IO) {
        plugin.packageUrl?.let { url ->
            if (!url.startsWith("https://", true)) FileLogger.w(TAG, "插件下载地址未使用 HTTPS")
            val version = plugin.version ?: throw NoMatchingReleaseException("${plugin.id} 缺少版本号")
            return@withContext PluginReleaseAsset(
                version = version,
                name = assetName(plugin.id, version),
                url = url,
                size = headContentLength(url),
                sha256 = checksum(plugin.sha256)
            )
        }
        val (owner, repo) = parseGitHubRepo(plugin.repository)
            ?: throw NoMatchingReleaseException("不是 GitHub 仓库: ${plugin.repository}")
        val expectedName = plugin.version?.let { assetName(plugin.id, it) }
        val releases = if (plugin.version == null) {
            listOf(apiGet<GitHubRelease>("$GITHUB_API/repos/$owner/$repo/releases/latest"))
        } else {
            apiGet<List<GitHubRelease>>("$GITHUB_API/repos/$owner/$repo/releases?per_page=100")
        }
        val candidates = releases
            .filterNot { it.draft }
            .flatMap { release -> release.assets.map { asset -> release to asset } }
        val matched = when {
            expectedName != null -> candidates.firstOrNull { it.second.name == expectedName }
            else -> candidates
                .mapNotNull { pair ->
                    val version = assetVersion(plugin.id, pair.second.name) ?: return@mapNotNull null
                    pair to version
                }
                .maxByOrNull { SemVer.parse(it.second) ?: SemVer(0, 0, 0) }
                ?.let { it.first }
        } ?: throw NoMatchingReleaseException("未找到插件资产: ${expectedName ?: "${plugin.id}_*.zip"}")
        val asset = matched.second
        val version = expectedName?.let { plugin.version!! } ?: assetVersion(plugin.id, asset.name)!!
        PluginReleaseAsset(
            version = version,
            name = asset.name,
            url = asset.browserDownloadUrl,
            size = asset.size,
            sha256 = checksum(asset.digest) ?: checksum(plugin.sha256)
        )
    }

    suspend fun download(
        asset: PluginReleaseAsset,
        onProgress: (Float) -> Unit = {},
        registerCall: (okhttp3.Call) -> Unit = {}
    ): DownloadedPluginPackage = withContext(Dispatchers.IO) {
        if (asset.size > MAX_ARCHIVE_BYTES) {
            throw PluginIndexException("资产大小非法: ${asset.size}")
        }
        val request = Request.Builder().url(accelerated(asset.url)).build()
        val call = downloadHttp.newCall(request)
        registerCall(call)
        // 流式写盘：64 MiB 的包不再整个读进内存，也才能边下边报进度。
        val file = File(context.cacheDir, "plugin-${sha256(asset.name.toByteArray()).take(8)}-${System.currentTimeMillis()}.zip")
        try {
            call.await().use { response ->
                if (!response.isSuccessful) throw PluginIndexException("插件包下载失败: HTTP ${response.code}")
                val body = response.body ?: throw PluginIndexException("插件包响应为空")
                val declared = body.contentLength()
                if (declared > MAX_ARCHIVE_BYTES) {
                    throw PluginIndexException("资产大小非法: $declared")
                }
                val total = declared.takeIf { it > 0 } ?: asset.size.takeIf { it > 0 }
                val digest = asset.sha256?.let { MessageDigest.getInstance("SHA-256") }
                var received = 0L
                body.byteStream().use { input ->
                    file.outputStream().buffered().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            received += read
                            if (received > MAX_ARCHIVE_BYTES) {
                                throw PluginIndexException("插件包超过大小限制: $received/$MAX_ARCHIVE_BYTES")
                            }
                            digest?.update(buffer, 0, read)
                            output.write(buffer, 0, read)
                            if (total != null) {
                                onProgress((received.toFloat() / total).coerceIn(0f, 1f))
                            }
                        }
                    }
                }
                if (received == 0L) {
                    throw PluginIndexException("插件包响应为空")
                }
                if (asset.size > 0 && received != asset.size) {
                    throw PluginIndexException("插件包大小不符: $received/${asset.size}")
                }
                if (digest != null && digest.digest().joinToString("") { "%02x".format(it) } != asset.sha256) {
                    FileLogger.w(TAG, "插件包 SHA-256 与发布信息不符")
                }
                onProgress(1f)
            }
        } catch (e: Exception) {
            file.delete()
            // 用户主动取消时 OkHttp 抛 IOException；翻译成取消语义，让上层按取消收尾而不是报错。
            if (call.isCanceled()) throw kotlinx.coroutines.CancellationException("已取消下载")
            throw e
        }
        DownloadedPluginPackage(file, asset)
    }

    /** 仓库内托管的包没有大小字段，用 HEAD 取一次 Content-Length；服务端不返回时返回 -1 交由流式下载按上限校验。 */
    private suspend fun headContentLength(url: String): Long {
        val request = Request.Builder().url(accelerated(url)).head().build()
        http.newCall(request).await().use { response ->
            if (!response.isSuccessful) throw NoMatchingReleaseException("插件包不可用: HTTP ${response.code}")
            val length = response.header("Content-Length")?.toLongOrNull() ?: return -1L
            if (length > MAX_ARCHIVE_BYTES) throw PluginIndexException("资产大小非法: $length")
            return length
        }
    }

    /** 配置了镜像加速时给 GitHub 地址加上前缀；其他主机的索引仓库保持原地址。 */
    private suspend fun accelerated(url: String): String {
        if (!url.startsWith("https://", true)) FileLogger.w(TAG, "插件索引或下载地址未使用 HTTPS")
        val mirror = storeSettings.downloadMirror.first().trim()
        if (mirror.isEmpty()) return url
        val host = runCatching { URI(url).host?.lowercase() }.getOrNull() ?: return url
        if (host !in MIRRORED_HOSTS) return url
        if (!mirror.startsWith("https://", true)) FileLogger.w(TAG, "插件镜像未使用 HTTPS")
        return mirror.trimEnd('/') + "/" + url
    }

    private fun assetName(id: String, version: String): String = "${id}_$version.zip"

    private fun assetVersion(id: String, name: String): String? {
        val prefix = "${id}_"
        if (!name.startsWith(prefix) || !name.endsWith(".zip")) return null
        val version = name.removePrefix(prefix).removeSuffix(".zip")
        return version.takeIf { !it.startsWith("v") && SemVer.parse(it) != null }
    }

    private fun parseGitHubRepo(repository: String): Pair<String, String>? {
        val uri = runCatching { URI(repository) }.getOrNull() ?: return null
        if (uri.scheme != "https" || uri.host != "github.com") return null
        val segments = uri.path.trim('/').split('/')
        if (segments.size != 2 || segments.any { it.isBlank() }) return null
        return segments[0] to segments[1].removeSuffix(".git")
    }

    private suspend inline fun <reified T> apiGet(url: String): T {
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "aharou-plugin-index")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .build()
        http.newCall(request).await().use { response ->
            if (!response.isSuccessful) {
                throw NoMatchingReleaseException("GitHub Release 请求失败: HTTP ${response.code}")
            }
            val body = response.body?.string() ?: throw NoMatchingReleaseException("GitHub Release 响应为空")
            return try {
                PluginIndexJson.decodeFromString<T>(body)
            } catch (e: Exception) {
                throw NoMatchingReleaseException("GitHub Release 响应解析失败")
            }
        }
    }

    /** 异步执行并支持协程取消：okhttp 的阻塞 execute 打断不了，取消下载也就成了空话。 */
    private suspend fun Call.await(): Response = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isCancelled) return
                continuation.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                continuation.resume(response)
            }
        })
    }

    private suspend fun getBytes(
        url: String,
        maxBytes: Long,
        noCache: Boolean,
        expectedSize: Long? = null
    ): ByteArray {
        val builder = Request.Builder().url(url).header("User-Agent", "aharou-plugin-index")
        if (noCache) builder.cacheControl(CacheControl.Builder().noCache().build())
        http.newCall(builder.build()).await().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}: $url")
            val body = response.body ?: throw IOException("空响应: $url")
            val declared = body.contentLength()
            if (declared > maxBytes) throw IOException("响应超过大小限制: $url")
            if (expectedSize != null && declared > 0 && declared != expectedSize) {
                throw IOException("响应大小 $declared 与声明 $expectedSize 不一致")
            }
            val stream = body.byteStream()
            val output = java.io.ByteArrayOutputStream(if (declared in 1..maxBytes) declared.toInt() else 8192)
            val buffer = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                val read = stream.read(buffer)
                if (read < 0) break
                total += read
                if (total > maxBytes) throw IOException("响应超过大小限制: $url")
                output.write(buffer, 0, read)
            }
            if (expectedSize != null && total != expectedSize) {
                throw IOException("响应大小 $total 与声明 $expectedSize 不一致")
            }
            return output.toByteArray()
        }
    }

    private fun cacheFile(source: PluginIndexSource): File = File(File(cacheRoot, source.id), "index.json")

    private fun writeCache(file: File, bytes: ByteArray) {
        file.parentFile?.mkdirs()
        val temp = File(file.parentFile, "${file.name}.tmp")
        temp.writeBytes(bytes)
        temp.renameTo(file)
    }

    private fun readCache(file: File): PluginIndexDocument? {
        if (!file.isFile) return null
        return runCatching { PluginIndexParser.parse(file.readBytes()) }.getOrNull()
    }

    private fun checksum(element: kotlinx.serialization.json.JsonElement?): String? =
        (element as? kotlinx.serialization.json.JsonPrimitive)?.content?.trim()?.lowercase()
            ?.removePrefix("sha256:")?.takeIf { it.matches(Regex("[0-9a-f]{64}")) }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Serializable
    private data class GitHubRelease(
        @SerialName("tag_name") val tagName: String = "",
        val draft: Boolean = false,
        val prerelease: Boolean = false,
        val body: String = "",
        val assets: List<GitHubAsset> = emptyList()
    )

    @Serializable
    private data class GitHubAsset(
        val name: String,
        @SerialName("browser_download_url") val browserDownloadUrl: String,
        val size: Long = 0,
        @SerialName("download_count") val downloadCount: Long = 0,
        val digest: kotlinx.serialization.json.JsonElement? = null
    )

    @Serializable
    private data class GitHubRepoInfo(
        @SerialName("stargazers_count") val stars: Int = 0
    )

    private companion object {
        const val TAG = "PluginIndexClient"
        const val GITHUB_API = "https://api.github.com"
        val MIRRORED_HOSTS = setOf(
            "raw.githubusercontent.com",
            "github.com",
            "objects.githubusercontent.com",
            "codeload.github.com"
        )
        const val MAX_INDEX_BYTES = 2L * 1024 * 1024

        /** 仓库指标缓存时长：一小时足够，详情页反复进入不会把 GitHub 匿名额度打光。 */
        const val REPO_STATS_TTL_MS = 60 * 60 * 1000L

        /** 与 [com.aharou.feature.plugin.data.PluginPackageReader.Limits.maxArchiveBytes] 保持一致。 */
        const val MAX_ARCHIVE_BYTES = 64L * 1024 * 1024
    }
}
