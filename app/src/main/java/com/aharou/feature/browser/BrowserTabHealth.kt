package com.aharou.feature.browser

import android.os.SystemClock
import android.util.Log
import android.webkit.WebView
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * [T-android-browser-wedged-tab] 一个标签页 WebView 的健康状态与带硬截止的 JS 求值。
 *
 * 背景：`WebView.evaluateJavascript` 的回调可能永远不回来（页面脚本死循环、合成器卡住、
 * 渲染进程被系统回收），而 click / get_text / scroll / find_elements / screenshot 全走这条路径。
 * 旧实现 30s 后返回字符串 "null"，调用方分不清「页面返回 null」与「浏览器已废」，于是把死页面
 * 当空页面继续跑，每步再白等 30s。这里把两种情况彻底分开：
 *  - 回调按时到达 → 正常字符串（页面本来就是 null 时也是 "null" 字符串，行为不变）；
 *  - 截止时间到 / 收到 [markWedged] → 抛 [BrowserWedgedException]，并由池子在下次取用时重建。
 *
 * 用户主动停止（协程取消）走的是 CancellationException，不在这里捕获、也不会置位 wedged：
 * 停止是「别做了」，不是「页面坏了」。
 */
internal class BrowserTabHealth {

    companion object {
        private const val TAG = "BrowserTabHealth"

        /** 单次 evaluateJavascript 的硬截止时间。健康页面毫秒级回调，30 秒没有回调只可能是页面昏迷。 */
        const val JS_EVAL_TIMEOUT_MS = 30_000L

        /** 等待回调期间检查 wedged 信号的间隔；渲染进程退出要尽快失败，不能陪着等满 30 秒。 */
        private const val WEDGE_POLL_MS = 20L
    }

    private val wedgedSignal = CompletableDeferred<Unit>()

    @Volatile
    var wedgedReason: String? = null
        private set

    val isWedged: Boolean get() = wedgedReason != null

    /** 标记该标签页不可再用；重复调用保留首个原因。收到后所有进行中的求值立刻失败。 */
    fun markWedged(reason: String) {
        if (wedgedReason == null) {
            wedgedReason = reason
            Log.w(TAG, "tab wedged: $reason")
        }
        wedgedSignal.complete(Unit)
    }

    /**
     * 在 WebView 所在线程求值 [js] 并等回调，超过 [JS_EVAL_TIMEOUT_MS] 或页面已判死时抛
     * [BrowserWedgedException]。成功路径的语义与旧实现一致（返回已去引号的字符串）。
     */
    suspend fun evaluate(webView: WebView, js: String): String = withContext(Dispatchers.Main) {
        // 已判死的 tab 不再陪着等满一个截止时间：池子下次取用会重建它。
        wedgedReason?.let { throw BrowserWedgedException(it) }

        val deferred = CompletableDeferred<String>()
        webView.evaluateJavascript(js) { result -> deferred.complete(unquote(result)) }

        val deadline = SystemClock.elapsedRealtime() + JS_EVAL_TIMEOUT_MS
        while (!deferred.isCompleted && !wedgedSignal.isCompleted &&
            SystemClock.elapsedRealtime() < deadline
        ) {
            delay(WEDGE_POLL_MS)
        }
        if (deferred.isCompleted) return@withContext deferred.await()

        val reason = wedgedReason
            ?: "页面在 ${JS_EVAL_TIMEOUT_MS / 1000} 秒内没有响应脚本调用"
        markWedged(reason)
        throw BrowserWedgedException(reason)
    }

    /** Android WebView 回调是 JSON 编码的字符串字面量，这里去掉外层引号并还原转义。 */
    private fun unquote(result: String?): String {
        if (result != null && result.startsWith("\"") && result.endsWith("\"")) {
            return try {
                JSONObject("{\"v\":$result}").getString("v")
            } catch (_: Exception) {
                result
            }
        }
        return result ?: "null"
    }
}
