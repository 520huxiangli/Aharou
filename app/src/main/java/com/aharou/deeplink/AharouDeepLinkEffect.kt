package com.aharou.deeplink

import androidx.compose.material3.DrawerState
import androidx.compose.material3.DrawerValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.navigation.NavHostController
import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.presentation.AIAgentViewModel
import com.aharou.feature.settings.presentation.component.SettingsSection
import kotlinx.coroutines.launch

/**
 * 把 [AharouDeepLinks.pending] 里的目标落到具体页面。
 *
 * 只做导航：调用的是 `selectSession` / `newSession` / `navigate`，参数全部来自白名单解析结果，
 * 不向任何工具体系或写路径传递数据。
 */
@Composable
internal fun AharouDeepLinkEffect(
    navController: NavHostController,
    agentViewModel: AIAgentViewModel,
    drawerState: DrawerState,
    permanentDrawer: Boolean,
) {
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) {
        AharouDeepLinks.pending.collect { target ->
            AharouDeepLinks.pending.value = null
            when (target) {
                null -> Unit

                is AharouDeepLink.OpenSession -> {
                    if (AharouDeepLinks.sessionExists(agentViewModel, target.sessionId)) {
                        agentViewModel.selectSession(target.sessionId)
                    } else {
                        // 会话不存在（含子代理会话）：回落到聊天首页，不打开任意会话。
                        FileLogger.w("DeepLink", "会话不存在，回落首页：${target.sessionId}")
                    }
                    navController.navigate("chat") { launchSingleTop = true }
                }

                is AharouDeepLink.OpenSettings -> {
                    // 只登记要打开的分区，由设置页消费后切换；不携带也不写入任何设置值。
                    SettingsDeepLinkRequests.request(target.section ?: SettingsSection.Menu)
                    navController.navigate("settings") { launchSingleTop = true }
                    if (!permanentDrawer) scope.launch { drawerState.snapTo(DrawerValue.Closed) }
                }

                AharouDeepLink.NewSession -> {
                    AharouDeepLinks.awaitWorkspace(agentViewModel)
                    agentViewModel.newSession()
                    navController.navigate("chat") { launchSingleTop = true }
                }

                AharouDeepLink.Home -> navController.navigate("chat") { launchSingleTop = true }
            }
        }
    }
}
