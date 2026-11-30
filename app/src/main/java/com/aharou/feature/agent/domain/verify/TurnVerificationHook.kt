package com.aharou.feature.agent.domain.verify

import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.domain.model.AgentMessage
import com.aharou.feature.agent.domain.tool.ToolCall
import kotlinx.serialization.json.JsonObject

/**
 * 单轮对话的落地核验钩子：把工具证据登记、最终回答核验与会话清理收成一处，
 * 避免往已顶到行数基线的 StatefulAgentWorkflow.kt 堆进多段旁路逻辑。
 *
 * 只记录非阻断诊断日志，绝不抛异常、绝不拦截工具执行或助手回复（符合「只报告不阻断」红线）。
 */
internal class TurnVerificationHook(
    private val ledger: EvidenceLedger = EvidenceLedger(),
) {
    fun recordToolResult(
        sessionId: String?,
        toolCall: ToolCall,
        resultText: String,
    ) {
        val argsPreview = runCatching { JsonObject(toolCall.arguments).toString() }.getOrDefault("")
        ledger.record(sessionId, toolCall.name, argsPreview, resultText)
    }

    fun checkTurnEnd(sessionId: String?, messages: List<AgentMessage>, hasError: Boolean) {
        try {
            val evidence = ledger.snapshot(sessionId)
            if (hasError || evidence.isEmpty()) return
            val lastAssistant = messages.lastOrNull { it is AgentMessage.AssistantMessage }
                as? AgentMessage.AssistantMessage ?: return
            if (lastAssistant.toolCalls.isNotEmpty() || lastAssistant.content.isBlank()) return
            val report = ClaimChecker.check(lastAssistant.content, evidence)
            if (!report.passed) {
                val sample = report.ungrounded.take(MAX_LOG_CLAIMS).joinToString("；") {
                    "${it.kind.name}:${it.text.take(40)}"
                }
                FileLogger.i(TAG, "回答落地诊断（仅提示不阻断）：${report.note} [$sample]")
            }
        } catch (t: Throwable) {
            runCatching { FileLogger.w(TAG, "回答落地诊断执行失败（已忽略）", t) }
        } finally {
            runCatching { ledger.clear(sessionId) }
        }
    }

    private companion object {
        const val TAG = "TurnVerificationHook"
        const val MAX_LOG_CLAIMS = 5
    }
}
