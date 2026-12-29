package com.aharou.feature.agent.domain.suggestion

import kotlinx.serialization.Serializable

/** 普通卡沿用 [prompt]；方案卡的继续内容由展示给用户的标题、正文和 [plan] 组成。 */
@Serializable
data class Suggestion(
    val id: String,
    val title: String,
    val body: String,
    /** 普通卡的发送文本，也是非附件卡的去重依据。 */
    val prompt: String,
    /** 按钮文案，按每条建议定制（如「帮我整理升级要点」）；空则用默认文案。 */
    val button: String = "",
    /** 来源标识，给界面和调试用：会话 / 记忆 / 提醒 / 连接器。 */
    val source: String,
    val createdAt: Long = 0L,
    val feedback: Int = 0,
    val artifactPath: String? = null,
    val sourceUrl: String? = null,
    val plan: SuggestionPlan? = null,
    /** 仅本地目录匹配写入，模型输出不决定跳转对象。 */
    val connectorId: String? = null,
    val todoId: String? = null,
    val isNew: Boolean = false,
    val origin: String? = null,
    val eventTime: Long? = null,
    val expiresAt: Long? = null,
) {
    internal val topicKey: String get() = when {
        origin == "calendar" || origin == "automation" -> "local:$origin"
        origin?.startsWith("rss:") == true -> "rss:$source"
        origin == "push" -> "repo:$title"
        connectorId != null -> "app:$connectorId"
        sourceUrl != null && source == "GitHub Releases" -> "repo:${sourceUrl.substringBefore("/releases/").substringAfter("github.com/")}"
        else -> "source:$source"
    }
}

@Serializable
data class SuggestionPlan(
    val evidence: String,
    val steps: List<String>,
    val tradeoff: String,
)

@Serializable
data class AboutYouSnapshot(
    val memorySummary: String = "",
    val suggestions: List<Suggestion> = emptyList(),
    val enabled: Boolean = true,
    val generatedAt: Long = 0L,
    val generation: Long = 0L,
    val lastSourceRevision: Long? = null,
    val materialFingerprint: String? = null,
    val enableRevision: Long = 0L,
    val releaseAccountId: Long? = null,
    val releaseBaselines: Map<String, ReleaseBaseline> = emptyMap(),
    /** 已确认「当前没有正式发布」的仓库；用于区分首次观测与读取失败。 */
    val releaseEmpty: Set<String> = emptySet(),
    /** 用户点「不感兴趣」移除过的卡片；合并时不再加回。 */
    val dismissedIds: Set<String> = emptySet(),
    val dismissedReasons: List<String> = emptyList(),
    /** 上次自动核对星标发布的时间；打开推荐页时用它做 5 分钟节流。 */
    val lastReleaseCheckAt: Long = 0L,
    val hiddenTopics: Set<String> = emptySet(),
    val subscriptions: List<String> = emptyList(),
    val calendarEnabled: Boolean = false,
    val pushTimes: Map<String, Long> = emptyMap(),
    val localLikes: Set<String> = emptySet(),
    val localSeen: Set<String> = emptySet(),
)
