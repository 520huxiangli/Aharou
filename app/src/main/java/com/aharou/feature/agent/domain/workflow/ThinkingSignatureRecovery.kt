package com.aharou.feature.agent.domain.workflow

import com.aharou.feature.agent.domain.model.AgentMessage
import com.aharou.feature.agent.domain.provider.asThinkingSignatureInvalid
import com.aharou.feature.agent.domain.session.MessagePersistenceUseCase

/**
 * Anthropic 400「Invalid signature in thinking block」的自动恢复。
 *
 * 签名失效后重发同一份历史永远是 400，所以顺序必须是「先清、再发」：
 * 清掉该会话所有 assistant 行的 `signature` / `thinkingBlocksJson` 并落库，返回清理后的
 * 内存态消息列表给调用方重发；`reasoning` 不动，历史思考在界面上照常可见。
 *
 * 返回 null 表示「不是签名问题」或「没有可清的东西」（已清过），调用方按原错误处理，
 * 不会陷入重试循环。
 *
 * 抽在独立文件而不是塞进 [StatefulAgentWorkflow]：那个类已顶到单文件行数基线（只许缩减）。
 */
internal suspend fun tryRecoverThinkingSignature(
    error: Throwable,
    state: StatefulAgentWorkflow.AgentSessionState,
    sessionId: String?,
    persistence: MessagePersistenceUseCase,
): StatefulAgentWorkflow.AgentSessionState? {
    error.asThinkingSignatureInvalid() ?: return null
    val sid = sessionId?.takeIf { it.isNotBlank() } ?: return null
    val cleared = persistence.clearThinkingSignatures(sid)
    if (cleared <= 0) return null
    return state.copy(
        messages = state.messages.map { message ->
            if (message is AgentMessage.AssistantMessage) {
                message.copy(signature = "", thinkingBlocksJson = "")
            } else {
                message
            }
        }
    )
}
