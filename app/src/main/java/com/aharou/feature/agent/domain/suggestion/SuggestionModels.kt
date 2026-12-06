package com.aharou.feature.agent.domain.suggestion

import kotlinx.serialization.Serializable

/**
 * 「猜你想要」的一条建议卡片。豆包的形态是「标题 + 一句描述 + 一个可点按钮」，
 * 点下去就直接把 [prompt] 作为一条用户消息发进当前对话。
 */
@Serializable
data class Suggestion(
    val id: String,
    val title: String,
    val body: String,
    /** 点按钮后发送的完整文本。 */
    val prompt: String,
    /** 按钮文案，按每条建议定制（如「帮我整理升级要点」）；空则用默认文案。 */
    val button: String = "",
    /** 来源标识，给界面和调试用：会话 / 记忆 / 提醒 / 连接器。 */
    val source: String,
    val createdAt: Long = 0L,
    val feedback: Int = 0,
    val artifactPath: String? = null,
    val sourceUrl: String? = null,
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
)
