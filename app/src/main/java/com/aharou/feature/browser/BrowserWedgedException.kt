package com.aharou.feature.browser

/**
 * [T-android-browser-wedged-tab] 标签页已经回答不了：`evaluateJavascript` 在截止时间内没有回调，
 * 或渲染进程已退出。
 *
 * 为什么要独立成一个类型：旧实现超时后返回字符串 "null"，调用方根本分不清「页面里就是 null」
 * 和「浏览器废了」——前者是正常结果，后者必须让池子在下一次取用时重建 WebView。异常一抛，
 * 语义不可被错认，也不会被当空页面继续跑。
 *
 * 继承 RuntimeException 而不是 IllegalStateException：`CancellationException` 也是
 * IllegalStateException 家族，用户按停止时不能被这条判断搅在一起。
 */
class BrowserWedgedException(message: String) : RuntimeException(message) {

    /** 给模型看的一句话：说清发生了什么，以及下一次操作会自动重建这个标签页。 */
    val userMessage: String
        get() = "浏览器标签页已无响应（$message），已标记为失效；该标签页会在下一次操作时自动重建。" +
            "若页面需要登录态，重建后重新 navigate 到目标地址即可。"
}

/**
 * evaluate* 封装里「JS 出错」的统一文案：wedged 异常原样向上抛，由 [BrowserUseManager.execute]
 * 翻成带重建提示的可读错误；其余异常保持原有的 JavaScript error 措辞。
 */
internal fun jsErrorText(e: Exception): String =
    if (e is BrowserWedgedException) throw e else "JavaScript error: ${e.message}"
