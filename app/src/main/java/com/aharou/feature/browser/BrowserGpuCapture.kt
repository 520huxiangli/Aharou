package com.aharou.feature.browser

import android.app.Presentation
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.ColorDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.WindowManager
import android.webkit.WebView
import android.widget.FrameLayout
import java.nio.ByteBuffer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * [T-android-browser-gpu-screenshot] 把离屏（未挂窗口）的 agent WebView 交给真 GPU 合成一帧，
 * 从而让截图里出现用户真正看到的内容——包括 WebGL、`<video>` 等只有 GPU 图层才有的内容。
 *
 * 为什么必须用虚拟显示（这段约束以后不要被「简化」掉）：
 * - 池里的 WebView 在浏览器面板关闭时没有窗口；旧路径 `webView.draw(Canvas(bitmap))` 会让 Chromium
 *   在 CPU 上重新光栅化，拿不到 GPU surface，于是同一页面里 DOM 文字与 2D canvas 正常、WebGL canvas
 *   一片空白。
 * - 不在屏上就也没有「屏幕像素」可读（PixelCopy 无从下手），所以只能临时给它造一块真正的 surface：
 *   PRIVATE 虚拟显示 + ImageReader 承接合成结果，Presentation 窗口承载 WebView，读完一帧立刻拆掉。
 *
 * 代价与兜底（刻意保持克制）：
 * - 只在这一次截图期间存在，用完在 finally 里释放，不在池里长期持有；页面也不会因为常驻窗口而
 *   在后台开始动画。
 * - 一次性尝试，不缓存宿主机；尺寸超过 [MAX_EDGE_PX]（如 full_page 的超高画布）或 WebView 正在
 *   面板里显示时直接返回 null，交给调用方的软件画布路径——新路径失败只会退回旧行为，不会让截图不可用。
 * - 连续失败 [MAX_HOST_FAILURES] 次后本进程不再尝试，避免在不支持该路线的设备上每次截图都白付代价。
 * - 窗口 NOT_FOCUSABLE / NOT_TOUCHABLE：页面里的输入框聚焦时不能把输入法弹到用户真实屏幕上。
 */
internal object BrowserGpuCapture {

    private const val TAG = "BrowserGpuCapture"

    /** 单边像素上限：超过这个尺寸不再建虚拟显示（full_page 拉伸后的画布走软件路径）。 */
    private const val MAX_EDGE_PX = 4096

    /** 等待「页面当前内容会出现在下一帧」的上限；卡死的渲染进程不能把截图一起卡死。 */
    private const val VISUAL_STATE_TIMEOUT_MS = 1_500L

    /** 等页面画完的上限。一直在动的页面会等满这段时间，有帧就算数。 */
    private const val SETTLE_TIMEOUT_MS = 700L

    /** 「安静窗口」：连续这么久没有新帧，就认为当前帧是最终画面。 */
    private const val QUIET_MS = 150L

    /** 内容就绪后至少收到的帧数：Chromium 在 WebView 重新挂载时是逐块补光栅的。 */
    private const val MIN_FRAMES = 2

    /** 整个截图的硬上限；到点后走 finally 释放并退回软件画布。 */
    private const val CAPTURE_TIMEOUT_MS = 5_000L

    private const val MAX_HOST_FAILURES = 3

    private val mutex = Mutex()

    /** 非空表示本进程已放弃 GPU 截图（失败原因），后续直接走软件画布。 */
    @Volatile
    var disabledReason: String? = null
        private set

    // 仅主线程读写。
    private var hostFailures = 0

    /**
     * 以 [w]×[h] 物理像素截取 [webView]；返回 null 表示这条路径不适用或失败，调用方用
     * `webView.draw` 软件画布兜底。结果超过 [maxW]/[maxH] 时等比缩放（两者都为 0 表示原尺寸）。
     */
    suspend fun capture(webView: WebView, w: Int, h: Int, maxW: Int, maxH: Int): Bitmap? {
        if (disabledReason != null) return null
        if (w <= 0 || h <= 0 || w > MAX_EDGE_PX || h > MAX_EDGE_PX) return null
        return mutex.withLock {
            val full = withTimeoutOrNull(CAPTURE_TIMEOUT_MS) {
                withContext(Dispatchers.Main) { captureOnMain(webView, w, h) }
            } ?: return@withLock null
            if (maxW > 0 && maxH > 0 && (full.width > maxW || full.height > maxH)) {
                val scale = minOf(maxW.toFloat() / full.width, maxH.toFloat() / full.height)
                withContext(Dispatchers.Default) {
                    val scaled = Bitmap.createScaledBitmap(
                        full,
                        (full.width * scale).toInt().coerceAtLeast(1),
                        (full.height * scale).toInt().coerceAtLeast(1),
                        true,
                    )
                    if (scaled !== full) full.recycle()
                    scaled
                }
            } else {
                full
            }
        }
    }

    /** 主线程：搭虚拟显示 → 挂 WebView → 取一帧 → 拆掉。所有资源在 finally 释放。 */
    private suspend fun captureOnMain(webView: WebView, w: Int, h: Int): Bitmap? {
        // WebView 已经在浏览器面板里显示：它不属于我们，挪走会把用户正在看的页面截空。
        if (webView.parent != null || webView.isAttachedToWindow) return null

        val app = webView.context.applicationContext
        val displayManager = app.getSystemService(DisplayManager::class.java)
            ?: return fail("no DisplayManager")
        val main = Handler(Looper.getMainLooper())

        var reader: ImageReader? = null
        var display: VirtualDisplay? = null
        var presentation: Presentation? = null
        var container: FrameLayout? = null
        var latest: Image? = null
        var frameCount = 0
        var lastFrameAt = 0L
        var scrollbars: Pair<Boolean, Boolean>? = null

        try {
            val imageReader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3)
            reader = imageReader
            // 只留最新一帧：从不取走的 ImageReader 队列满了就不再接收新帧。
            imageReader.setOnImageAvailableListener({ r ->
                val img = runCatching { r.acquireLatestImage() }.getOrNull()
                if (img != null) {
                    latest?.close()
                    latest = img
                    frameCount++
                    lastFrameAt = SystemClock.elapsedRealtime()
                }
            }, main)

            // 不带 PUBLIC 标志：只有本应用能往上画内容，无需权限，用户也看不见。
            val virtualDisplay = displayManager.createVirtualDisplay(
                "aharou-agent-browser",
                w,
                h,
                app.resources.displayMetrics.densityDpi,
                imageReader.surface,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY,
            ) ?: return fail("createVirtualDisplay returned null")
            display = virtualDisplay

            val host = Presentation(app, virtualDisplay.display).apply {
                window?.addFlags(
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                )
                window?.setBackgroundDrawable(ColorDrawable(Color.WHITE))
            }
            presentation = host
            val frame = FrameLayout(host.context)
            container = frame
            host.setContentView(frame)
            host.show()

            // 滚动条会在挂载时淡入并被一起截进去；软件路径本来也从不画它。
            scrollbars = webView.isVerticalScrollBarEnabled to webView.isHorizontalScrollBarEnabled
            webView.isVerticalScrollBarEnabled = false
            webView.isHorizontalScrollBarEnabled = false
            frame.addView(webView, FrameLayout.LayoutParams(w, h))

            awaitVisualState(webView)
            val startCount = frameCount
            webView.invalidate()
            withTimeoutOrNull(SETTLE_TIMEOUT_MS) {
                while (frameCount < startCount + MIN_FRAMES ||
                    SystemClock.elapsedRealtime() - lastFrameAt < QUIET_MS
                ) {
                    delay(8)
                }
            }
            // 一直在动/长动画的页面永远不会安静，超时是正常情况；有帧就是真画面，不再要求帧数必须
            // 比挂载时多——静态页面重新挂载后可能一张新帧都不发。
            val shot = latest
            if (shot == null) return fail("no composited frame")
            latest = null
            frame.removeView(webView)
            return withContext(Dispatchers.Default) {
                try {
                    toBitmap(shot, w, h)
                } finally {
                    shot.close()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return fail("capture failed: ${e.javaClass.simpleName}: ${e.message}")
        } finally {
            scrollbars?.let { (v, hz) ->
                webView.isVerticalScrollBarEnabled = v
                webView.isHorizontalScrollBarEnabled = hz
            }
            container?.let { if (webView.parent === it) it.removeView(webView) }
            latest?.close()
            runCatching { presentation?.dismiss() }
            runCatching { display?.release() }
            runCatching { reader?.close() }
        }
    }

    /**
     * 等 WebView 的当前内容进入下一帧（`postVisualStateCallback` 的文档语义）；超时即放弃等待。
     * 卡死的渲染进程不能把截图挂住。
     */
    private suspend fun awaitVisualState(webView: WebView): Boolean =
        withTimeoutOrNull(VISUAL_STATE_TIMEOUT_MS) {
            suspendCancellableCoroutine<Unit> { cont ->
                webView.postVisualStateCallback(1L, object : WebView.VisualStateCallback() {
                    override fun onComplete(requestId: Long) {
                        if (cont.isActive) cont.resume(Unit)
                    }
                })
            }
        } != null

    private fun fail(reason: String): Bitmap? {
        hostFailures++
        Log.w(TAG, "$reason (failure $hostFailures/$MAX_HOST_FAILURES)")
        if (hostFailures >= MAX_HOST_FAILURES) {
            disabledReason = reason
            Log.w(TAG, "GPU capture disabled for this process: $reason")
        }
        return null
    }

    /**
     * 把 RGBA_8888 的 [image] 拷进 [w]×[h] 的 ARGB_8888 位图。行有 padding（rowStride > w*4），
     * 最后一行的尾随 padding 不算在有效数据里，因此按行重排而不是整块拷贝。
     */
    private fun toBitmap(image: Image, w: Int, h: Int): Bitmap {
        val plane = image.planes[0]
        val src = plane.buffer.duplicate().apply { rewind() }
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val rowBytes = w * pixelStride
        val packed = ByteBuffer.allocateDirect(rowBytes * h)
        val row = ByteArray(rowBytes)
        for (y in 0 until h) {
            src.position(y * rowStride)
            src.get(row, 0, rowBytes)
            packed.put(row)
        }
        packed.rewind()
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
            copyPixelsFromBuffer(packed)
        }
    }
}
