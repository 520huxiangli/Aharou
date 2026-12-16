package com.aharou.feature.settings.presentation

import com.aharou.feature.agent.domain.subagent.SubAgentEventBus
import com.aharou.feature.agent.presentation.SessionRunRegistry
import com.aharou.feature.terminal.domain.RemoteTerminalSessionManager
import com.aharou.feature.terminal.domain.RunState
import com.aharou.feature.terminal.domain.TerminalSessionManager
import com.aharou.feature.terminal.domain.TerminalTab
import javax.inject.Inject
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first

class UpdateInstallGate @Inject constructor(
    private val sessions: SessionRunRegistry,
    private val agents: SubAgentEventBus,
    private val local: TerminalSessionManager,
    private val remote: RemoteTerminalSessionManager
) {
    private fun List<TerminalTab>.busy() = any { it.isBackground && it.runState is RunState.Running }

    internal fun idle(): Boolean = sessions.activeSessions.value.isEmpty() &&
        sessions.runningCommandSessions.value.isEmpty() && agents.activeSubSessionIds.value.isEmpty() &&
        !local.tabs.value.busy() && !remote.tabs.value.busy()

    internal suspend fun awaitIdle() {
        if (idle()) return
        // 标签结束时原地更新 runState；runningBackgroundTabs 还监听 revision，不会漏掉退出事件。
        combine(sessions.activeSessions, sessions.runningCommandSessions, agents.activeSubSessionIds,
            local.runningBackgroundTabs, remote.runningBackgroundTabs) { _, _, _, _, _ -> idle() }
            .first { it }
    }
}
