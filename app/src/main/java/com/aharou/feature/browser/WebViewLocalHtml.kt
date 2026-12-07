package com.aharou.feature.browser

import android.webkit.WebSettings

/**
 * 配置内置浏览器 WebView 的本地文件访问边界。
 *
 * 为什么要显式关闭 `allowFileAccessFromFileURLs` 与 `allowUniversalAccessFromFileURLs`：
 * 开启这两项会让任意被打开的 `file://` 页面能用 `fetch("file:///data/user/0/...")` 跨目录读取
 * `shared_prefs`、`databases` 与 `SECRETS.md`。本地 `.html` 预览统一改由受控虚拟域
 * `https://appassets.aharou.local/workspace/...` 按工作区根目录拦截加载，同工作区相对路径的
 * CSS / JS / 图片照常生效，同时彻底隔绝跨目录私有文件读取。
 */
@Suppress("DEPRECATION")
internal fun WebSettings.enableLocalHtmlPreview() {
    allowFileAccess = false
    allowContentAccess = false
    allowFileAccessFromFileURLs = false
    allowUniversalAccessFromFileURLs = false
}
