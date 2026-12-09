package com.aharou.feature.auth.data

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.browser.customtabs.CustomTabsIntent

/**
 * 用 Custom Tabs 打开授权页；没有可用的 Custom Tabs 浏览器时退回普通浏览器。
 *
 * 调用方是单例服务持有的 ApplicationContext，必须带 NEW_TASK，否则 startActivity 会直接抛异常。
 */
object OAuthBrowserLauncher {
    fun launch(context: Context, uri: Uri) {
        try {
            val tabs = CustomTabsIntent.Builder()
                .setShowTitle(true)
                .build()
            tabs.intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            tabs.launchUrl(context, uri)
        } catch (e: ActivityNotFoundException) {
            val intent = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                context.startActivity(intent)
            } catch (_: ActivityNotFoundException) {
                // 没有浏览器可用；登录流程会在等待回调时超时，由上层给出错误。
            }
        }
    }
}
