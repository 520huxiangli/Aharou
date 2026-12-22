package com.aharou.feature.settings.data.remote

import android.content.Context
import android.net.Uri
import com.aharou.R
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.ProtocolException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import javax.inject.Inject
import javax.inject.Singleton

class ContainerImageChecksumException(message: String) : IOException(message)

@Singleton
class ContainerImageDownloader @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    private val client by lazy {
        OkHttpClient.Builder()
            .proxyAuthenticator(com.aharou.core.net.AppProxy.okHttpAuthenticator)
            .build()
    }

    /** 兼容旧 2 参回调的入口（如 NapCatPackageInstaller）；速率不需展示时可省去第三参。 */
    suspend fun download(
        url: String,
        fileName: String,
        expectedSha256: String? = null,
        connectTimeoutSeconds: Long = 10,
        readTimeoutSeconds: Long = DEFAULT_READ_TIMEOUT_SECONDS,
        writeTimeoutSeconds: Long = 10,
        onProgress: (bytesRead: Long, totalBytes: Long) -> Unit
    ): String = downloadWithSpeed(
        url = url,
        fileName = fileName,
        expectedSha256 = expectedSha256,
        connectTimeoutSeconds = connectTimeoutSeconds,
        readTimeoutSeconds = readTimeoutSeconds,
        writeTimeoutSeconds = writeTimeoutSeconds,
        onProgress = { read, total, _ -> onProgress(read, total) }
    )

    /**
     * 下载镜像文件并校验 SHA-256：
     * - 只有具备完整摘要时才复用 `.part`，否则无法确认两次请求对应同一份镜像；
     * - 续传响应不完整或摘要不符时，放弃断点再发一次完整请求；
     * - 最终统一对完整 `.part` 文件算 SHA-256，续传与从头下载同一口径；
     * - 进度回调按 [PROGRESS_THROTTLE_MS]（150ms）节流并附带即时速率（字节/秒），避免每 8KB 刷一次 UI 状态。
     */
    suspend fun downloadWithSpeed(
        url: String,
        fileName: String,
        expectedSha256: String? = null,
        connectTimeoutSeconds: Long = 10,
        readTimeoutSeconds: Long = DEFAULT_READ_TIMEOUT_SECONDS,
        writeTimeoutSeconds: Long = 10,
        onProgress: (bytesRead: Long, totalBytes: Long, bytesPerSec: Long) -> Unit
    ): String = withContext(Dispatchers.IO) {
        val dir = File(context.filesDir, "rootfs_images").apply { mkdirs() }
        val dest = File(dir, fileName)
        val downloadClient = client.newBuilder()
            .connectTimeout(connectTimeoutSeconds, TimeUnit.SECONDS)
            .readTimeout(readTimeoutSeconds, TimeUnit.SECONDS)
            .writeTimeout(writeTimeoutSeconds, TimeUnit.SECONDS)
            .build()
        val uri = Uri.fromFile(dest).toString()
        downloadTo(downloadClient, url, dest, expectedSha256, onProgress)
        uri
    }

    internal suspend fun downloadTo(
        downloadClient: Call.Factory,
        url: String,
        dest: File,
        expectedSha256: String?,
        onProgress: (Long, Long, Long) -> Unit
    ) {
        val temporary = partialFileFor(requireNotNull(dest.parentFile), dest.name)
        val checksum = expectedSha256?.takeIf { it.isNotBlank() }
        var offset = if (checksum != null && temporary.isFile) temporary.length() else 0L
        while (true) {
            currentCoroutineContext().ensureActive()
            val request = Request.Builder().url(url).header("Accept-Encoding", "identity")
            if (offset > 0L) request.header("Range", "bytes=$offset-")
            val complete = downloadClient.newCall(request.build()).receiveImage(temporary, offset, onProgress)
            if (complete && (checksum == null || sha256OfFile(temporary).equals(checksum, ignoreCase = true))) {
                currentCoroutineContext().ensureActive()
                // 同目录原子替换；先删旧文件会在改名失败或取消时破坏原有镜像。
                if (!temporary.renameTo(dest)) throw IOException("Cannot commit downloaded file")
                return
            }
            temporary.delete()
            if (offset == 0L) {
                throw ContainerImageChecksumException(context.getString(R.string.container_download_checksum_failed))
            }
            offset = 0L
        }
    }

    private suspend fun Call.receiveImage(
        temporary: File,
        existingBytes: Long,
        onProgress: (Long, Long, Long) -> Unit
    ): Boolean {
        val call = this
        val finished = CompletableDeferred<Unit>()
        try {
            return suspendCancellableCoroutine { cont ->
                cont.invokeOnCancellation { call.cancel() }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        try {
                            // 失败时保留有效部分文件以便下次断点续传；若被用户取消则交由取消分支处理。
                            if (cont.isActive) cont.resumeWithException(e)
                        } finally {
                            finished.complete(Unit)
                        }
                    }

                    override fun onResponse(call: Call, response: Response) {
                        val isResume = existingBytes > 0L && response.code == HTTP_PARTIAL_CONTENT
                        try {
                            val complete = response.use {
                                if (!cont.isActive) return
                                if (response.code == HTTP_RANGE_NOT_SATISFIABLE && existingBytes > 0L) {
                                    if (response.header("Content-Range") != "bytes */$existingBytes") return@use false
                                    onProgress(existingBytes, existingBytes, 0L)
                                    return@use true
                                }
                                if (!isResume && response.code != 200) throw IOException("HTTP ${response.code}")
                                val body = response.body ?: throw IOException("Empty response body")
                                val total = if (isResume) {
                                    if (temporary.length() != existingBytes) return@use false
                                    resumeTotal(response, existingBytes, body.contentLength()) ?: return@use false
                                } else {
                                    body.contentLength()
                                }
                                var read = if (isResume) existingBytes else 0L
                                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                                var lastEmitAt = System.nanoTime()
                                var lastEmitBytes = read
                                onProgress(read, total, 0L)
                                body.byteStream().use { input ->
                                    FileOutputStream(temporary, isResume).use { output ->
                                        while (true) {
                                            if (!cont.isActive) return
                                            val n = input.read(buffer)
                                            if (n < 0) break
                                            if (!cont.isActive) return
                                            if (total >= 0L && n > total - read) throw ProtocolException("Excess image data")
                                            output.write(buffer, 0, n)
                                            read += n
                                            val now = System.nanoTime()
                                            val elapsedMs = (now - lastEmitAt) / 1_000_000L
                                            if (elapsedMs >= PROGRESS_THROTTLE_MS) {
                                                val deltaBytes = (read - lastEmitBytes).coerceAtLeast(0L)
                                                val speed = (deltaBytes * 1_000L) / elapsedMs.coerceAtLeast(1L)
                                                onProgress(read, total, speed)
                                                lastEmitAt = now
                                                lastEmitBytes = read
                                            }
                                        }
                                    }
                                }
                                if (!cont.isActive) return
                                if (read == 0L || read != temporary.length() || (total >= 0L && read != total)) {
                                    throw ProtocolException("Incomplete image data")
                                }
                                val finalElapsedMs = ((System.nanoTime() - lastEmitAt) / 1_000_000L).coerceAtLeast(1L)
                                val finalSpeed = ((read - lastEmitBytes).coerceAtLeast(0L) * 1_000L) / finalElapsedMs
                                onProgress(read, total, finalSpeed)
                                true
                            }
                            if (cont.isActive) cont.resume(complete)
                        } catch (e: Exception) {
                            if (cont.isActive) {
                                if (isResume && e is ProtocolException) cont.resume(false)
                                else cont.resumeWithException(e)
                            }
                        } finally {
                            finished.complete(Unit)
                        }
                    }
                })
            }
        } catch (e: CancellationException) {
            // 等回调关闭文件流后再交还调用方，防止换源时上一次写入仍未结束。
            withContext(NonCancellable) { finished.await() }
            throw e
        }
    }

    companion object {
        const val DEFAULT_READ_TIMEOUT_SECONDS = 30L
        private const val PROGRESS_THROTTLE_MS = 150L
        private const val HTTP_PARTIAL_CONTENT = 206
        private const val HTTP_RANGE_NOT_SATISFIABLE = 416

        /** 固定部分文件路径，确保断点续传命中同一 `.part` 文件。 */
        fun partialFileFor(dir: File, fileName: String): File = File(dir, ".$fileName.part")

        private val contentRange = Regex("""bytes (\d+)-(\d+)/(\d+)""", RegexOption.IGNORE_CASE)

        private fun resumeTotal(response: Response, offset: Long, bodyLength: Long): Long? {
            val header = response.headers("Content-Range").singleOrNull() ?: return null
            val (start, end, size) = contentRange.matchEntire(header)?.destructured ?: return null
            val total = size.toLongOrNull() ?: return null
            if (start.toLongOrNull() != offset || total <= offset || end.toLongOrNull() != total - 1L) return null
            if (bodyLength >= 0L && bodyLength != total - offset) return null
            return total
        }

        internal fun sha256OfFile(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            file.inputStream().use { input ->
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
