package com.aharou.feature.browser

import android.util.Log

private const val TAG = "BrowserWedgedTab"

/**
 * [T-android-browser-wedged-tab] 把一个已判死的 tab 原地换成新 tab。
 *
 * 渲染进程退出后旧 WebView 已不可用，留着它只会让每一次动作都撞上同一个废页面；这里销毁它，
 * 按原 URL 重建（能恢复就恢复，`about:blank` / 空 URL 就回到空白页）。换新是整个 tab 一起换，
 * 不做「只换 WebView」——manager 与 WebView 一一绑定，拆开两者比重建更易出错。
 */
internal fun BrowserTabPool.rebuildWedgedTab(
    tab: BrowserTabPool.Tab,
    tabs: MutableList<BrowserTabPool.Tab>,
): BrowserTabPool.Tab? {
    val restore = tab.manager.currentURL.value.takeIf { it.isNotEmpty() && it != "about:blank" }
    Log.w(TAG, "rebuilding wedged tab ${tab.id}: ${tab.manager.wedgedReason} (restore=$restore)")
    val idx = tabs.indexOfFirst { it.id == tab.id }
    if (idx >= 0) tabs.removeAt(idx)
    destroyTab(tab)
    return createTab(tabs, restore) ?: tabs.firstOrNull()
}
