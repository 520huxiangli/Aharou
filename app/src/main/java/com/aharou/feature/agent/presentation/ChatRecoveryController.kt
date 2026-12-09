package com.aharou.feature.agent.presentation

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.core.content.FileProvider
import com.aharou.R
import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.domain.export.ExportFormat
import com.aharou.feature.agent.domain.export.SessionExportMapper
import com.aharou.feature.agent.domain.model.AgentMessage
import com.aharou.feature.agent.domain.session.MessagePersistenceUseCase
import com.aharou.feature.agent.domain.session.SessionUseCase
import com.aharou.feature.agent.domain.tool.question.PendingUserQuestion
import com.aharou.feature.agent.domain.workflow.InterruptedTailDetector
import com.aharou.feature.agent.domain.workflow.InterruptedTailShape
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withContext

/**
 * 断尾可否继续：尾部形状 + 最后一条用户消息（用户提问没被回答时重发它，而不是发「继续」提醒）。
 */
data class ResumableTail(val shape: InterruptedTailShape, val lastUserText: String)

/**
 * 聊天页的两件「会话级」附带能力：中断后继续、把会话导出成文本/JSON 分享出去。
 *
 * 判定与落盘都放在这里，[AIAgentViewModel] 顶在行数基线上，只留一行转发。
 * 断尾判定刻意不落库、不缓存：尾部形状由历史消息现算，进程重启后打开会话仍能算对。
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Singleton
class ChatRecoveryController @Inject constructor(
    private val messagePersistenceUseCase: MessagePersistenceUseCase,
    private val sessionUseCase: SessionUseCase,
) {

    /**
     * 当前会话尾部是否「跑到一半断了」；null 表示不展示「继续」入口。
     *
     * 三个前置条件都在这里判：会话在流式中（状态机 Loading/Streaming）、有提问待答
     * （问题卡片本身就是入口）、尾部已被 [InterruptedTailDetector] 判为可继续。
     */
    fun resumableTail(
        sessionIds: Flow<String?>,
        agentState: Flow<AgentUIState>,
        pendingQuestion: Flow<PendingUserQuestion?>,
        scope: CoroutineScope,
    ): StateFlow<ResumableTail?> = combine(sessionIds, agentState, pendingQuestion) { id, state, question ->
        Triple(id, state, question)
    }.mapLatest { (sessionId, state, question) ->
        val sid = sessionId ?: return@mapLatest null
        if (state is AgentUIState.Loading || state is AgentUIState.Streaming) return@mapLatest null
        if (question != null && (question.sessionId.isBlank() || question.sessionId == sid)) return@mapLatest null
        val messages = messagePersistenceUseCase.buildHistory(sid, SessionUseCase.PENDING_TOOL_MARKER)
        // 尾部的 askUserQuestion 没有结果时 detector 自己会返回 NONE，这里再挡一次是为了
        // 不让「问题已被别处答掉、结果刚补进历史」的那一瞬闪出一个多余的继续入口。
        if (InterruptedTailDetector.awaitsUserAnswer(messages)) return@mapLatest null
        val shape = InterruptedTailDetector.classify(messages)
        if (shape == InterruptedTailShape.NONE) return@mapLatest null
        val lastUserText = messages.lastOrNull { it is AgentMessage.UserMessage }
            ?.let { (it as AgentMessage.UserMessage).content }.orEmpty()
        ResumableTail(shape, lastUserText)
    }.stateIn(scope, SharingStarted.WhileSubscribed(5_000), null)

    /**
     * 「继续」时真正发给模型的正文：用户提问没被回答时重发它，其余尾部形状发标准继续提醒。
     * 界面上的用户消息是「继续」两个字，两者分开是为了不把英文提醒原文当聊天气泡展示。
     */
    fun continueModelRequest(tail: ResumableTail): String =
        if (tail.shape == InterruptedTailShape.UNANSWERED_USER_TURN && tail.lastUserText.isNotBlank()) {
            tail.lastUserText
        } else {
            InterruptedTailDetector.continueReminderText()
        }

    /**
     * 导出单个会话并交给系统分享。
     *
     * 走 [SessionExportMapper] 的既有映射：base64 与附件本体已在导出层换成占位说明，
     * 这里只负责落临时文件 + 发 Intent。失败只提示不抛，导出不该打断正在用的界面。
     */
    suspend fun exportAndShare(context: Context, sessionId: String, format: ExportFormat) {
        val result = runCatching {
            withContext(Dispatchers.IO) {
                val session = sessionUseCase.getSessionById(sessionId)?.toDomain()
                    ?: error("会话不存在")
                // 大消息正文会被归档到磁盘、行里只留占位，导出前先还原，否则导出的是占位符。
                val rows = messagePersistenceUseCase.restoreAll(messagePersistenceUseCase.getMessagesOnce(sessionId))
                SessionExportMapper.save(
                    directory = File(context.cacheDir, "session-export"),
                    session = session,
                    rows = rows,
                    format = format,
                )
            }
        }
        val file = result.getOrNull()
        if (file == null) {
            FileLogger.w(TAG, "导出会话失败 sid=$sessionId format=$format：${result.exceptionOrNull()?.message}")
            toast(context, context.getString(R.string.chat_export_failed_reason, result.exceptionOrNull()?.message.orEmpty()))
            return
        }
        val uri: Uri? = runCatching {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file.file)
        }.getOrNull()
        if (uri == null) {
            toast(context, context.getString(R.string.chat_export_failed_reason, ""))
            return
        }
        val send = Intent(Intent.ACTION_SEND).apply {
            type = when (format) {
                ExportFormat.PLAIN_TEXT -> "text/plain"
                ExportFormat.JSON -> "application/json"
            }
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, file.file.name)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(send, context.getString(R.string.chat_export_session))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(chooser) }
            .onFailure { toast(context, context.getString(R.string.chat_export_failed_reason, it.message.orEmpty())) }
    }

    private fun toast(context: Context, text: String) {
        runCatching { Toast.makeText(context, text, Toast.LENGTH_SHORT).show() }
    }

    private companion object {
        const val TAG = "ChatRecovery"
    }
}
