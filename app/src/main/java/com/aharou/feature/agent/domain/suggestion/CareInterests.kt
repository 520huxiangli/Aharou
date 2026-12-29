package com.aharou.feature.agent.domain.suggestion

import android.content.Context
import android.widget.Toast
import com.aharou.R
import com.aharou.feature.agent.data.local.dao.AgentMessageDao
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

private val reject = Regex("(?:我)?(?:对)?(?:这些|这个|这类|这种|这些内容|这类内容|它们)?(?:都)?(?:不感兴趣|没兴趣|不喜欢|别再推荐了|不要再推荐了|别再推了|不要再推了)|(?:以后)?(?:请)?(?:别|不要)再?(?:推荐|推送|推)(?:这些|这个|这类|这些内容)(?:了)?|not interested|stop recommending (?:this|these)", RegexOption.IGNORE_CASE)
internal fun declinesCare(text: String): Boolean = reject.matches(text.trim().trimEnd('。', '！', '.', '!').trim())

// 只从候选标题中选题，绝不把聊天句子、记忆正文或文件名作为查询发送到站点。
private val words = Regex("[a-zA-Z][a-zA-Z0-9+#.-]{2,30}|[一-龥]{2,}")
private val common = setOf("the", "from", "with", "and", "for", "this", "that", "you", "your", "支持", "功能", "版本", "发布", "更新", "项目", "推荐", "问题", "如何", "使用", "可以", "我们", "这个", "一个", "最新", "什么", "这些", "需要", "内容", "关于", "应用", "今天", "明天", "开发", "系统")
internal fun interestMatch(title: String, evidence: List<String>): String? {
    val tokens = words.findAll(title.take(180)).flatMap { match ->
        val word = match.value.trimEnd('.', '-')
        if (word.first().code < 128) sequenceOf(word) else (2..minOf(word.length, 6)).asSequence()
            .flatMap { size -> word.windowed(size).asSequence() }
    }.filterNot { it.lowercase() in common }.distinct()
    return tokens.mapNotNull { token ->
        val mentions = evidence.filter { it.contains(token, true) }
        if (mentions.any { it.contains("不感兴趣") || it.contains("不喜欢") || it.contains("not interested", true) }) return@mapNotNull null
        if (mentions.size < 2 && mentions.none { it.contains("关注") || it.contains("喜欢") || it.contains("感兴趣") || it.contains("interested in", true) }) return@mapNotNull null
        token to (mentions.size * 10 + token.length)
    }.maxByOrNull { it.second }?.first
}

internal fun Suggestion.mutedBy(topics: Set<String>): Boolean = topics.isNotEmpty() && when {
    origin?.startsWith("rss:") == true -> topics.any { it.equals(source, true) || title.contains(it, true) }
    origin == "push" || source == "GitHub Releases" -> topics.any { title.substringBefore(" · ").equals(it, true) }
    connectorId != null -> topics.any { it.equals(connectorId, true) }
    else -> false
}

@Singleton
class CareInterests @Inject constructor(
    @ApplicationContext private val context: Context,
    private val dao: AgentMessageDao,
    private val settings: CareSettings,
) {
    private val links = context.getSharedPreferences("care_topics", Context.MODE_PRIVATE)
    internal fun remember(message: String, topics: Set<String>) {
        if (topics.isNotEmpty()) check(links.edit().putStringSet(message, topics).commit())
    }

    suspend fun afterUser(session: String, id: String, text: String) {
        if (!declinesCare(text)) return
        try {
            val rows = dao.getMessagesBySessionPaged(session, 2).first()
            if (rows.size != 2 || rows.last().id != id) return
            val prior = rows.first()
            if (prior.role != "ASSISTANT" || !prior.id.startsWith("care:")) return
            val topics = links.getStringSet(prior.id, null)?.toSet().orEmpty()
            if (topics.isEmpty()) return
            settings.update { it.copy(muted = it.muted + topics) }
            withContext(Dispatchers.Main) {
                Toast.makeText(context, context.getString(R.string.care_resume, topics.joinToString(", ")), Toast.LENGTH_LONG).show()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            com.aharou.core.util.FileLogger.w("Care", "反馈未保存：${e.javaClass.simpleName}")
        }
    }
}
