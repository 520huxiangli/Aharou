package com.aharou.feature.plugin.presentation

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import com.aharou.feature.plugin.runtime.PluginDashboardService
import com.aharou.feature.plugin.runtime.PluginPanelTarget
import com.aharou.feature.settings.domain.model.AdaptiveCardRoot
import com.aharou.feature.settings.domain.model.DashboardContext
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch

@HiltViewModel
internal class PluginDashboardViewModel @Inject constructor(
    private val service: PluginDashboardService
) : ViewModel() {
    val targets = service.targets
    fun newCalls(sessionId: String) = service.observeCalls(sessionId).drop(1).filterNotNull()

    fun panel(sessionId: String, target: PluginPanelTarget, scope: CoroutineScope) =
        PluginPanelState(sessionId, target, scope, service)
}

internal class PluginPanelState(
    private val sessionId: String,
    val target: PluginPanelTarget,
    private val scope: CoroutineScope,
    private val service: PluginDashboardService
) {
    var card by mutableStateOf<AdaptiveCardRoot?>(null)
        private set
    var inputs by mutableStateOf(emptyMap<String, String>())
        private set
    var busy by mutableStateOf(false)
        private set
    var failed by mutableStateOf(false)
        private set
    var message by mutableStateOf<String?>(null)
        private set
    private var pendingRefresh: DashboardContext? = null

    fun edit(id: String, text: String) {
        inputs = inputs + (id to text)
    }

    fun dismiss() {
        if (busy) return
        card = null
        inputs = emptyMap()
        failed = false
    }

    fun consumeMessage() { message = null }

    /** 首次获取卡片不受 refreshOn 约束；只订阅 button 的面板也必须先显示出来。 */
    fun load(context: DashboardContext) {
        if (target.dashboard == null || context.sessionId != sessionId || card != null || busy) return
        request(context.copy(refreshReason = "session"), null)
    }

    fun refresh(context: DashboardContext, reason: String) {
        if (context.sessionId != sessionId || target.dashboard?.refreshesOn(reason) == false) return
        val next = context.copy(refreshReason = reason)
        if (busy) {
            if (target.dashboard != null) pendingRefresh = next
        } else request(next, null)
    }

    fun submit(context: DashboardContext, actionId: String) {
        if (context.sessionId == sessionId && !busy && card != null) {
            request(context.copy(refreshReason = "button"), actionId)
        }
    }

    private fun request(context: DashboardContext, actionId: String?) {
        busy = true
        failed = false
        val currentCard = card
        val currentInputs = inputs
        scope.launch {
            try {
                val result = service.invoke(target, context, actionId, currentCard, currentInputs)
                ensureActive()
                result.card?.let { next -> card = next }
                message = result.message
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                failed = true
            } finally {
                busy = false
            }
            // 刷新和表单动作不能互相覆盖；慢请求期间只保留最近一次自动刷新。
            val next = pendingRefresh
            pendingRefresh = null
            if (next != null) request(next, null)
        }
    }
}
