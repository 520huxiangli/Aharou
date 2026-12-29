package com.aharou.feature.agent.data

import com.aharou.core.config.ConfigCollection
import com.aharou.core.config.ConfigError
import com.aharou.core.config.ConfigField
import com.aharou.core.config.ConfigValue
import com.aharou.core.config.ConfigRisk
import com.aharou.core.config.fields.DataStoreBoolField
import com.aharou.core.config.fields.DataStoreStrField
import com.aharou.feature.agent.data.local.dao.ChatSessionDao
import com.aharou.feature.agent.domain.model.AgentContext
import com.aharou.feature.agent.domain.suggestion.SuggestionUseCase
import dagger.Lazy
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking

@Singleton
class ConfigSessionSuggestionFields @Inject constructor(
    private val sessions: ChatSessionDao,
    private val suggestions: Lazy<SuggestionUseCase>,
) : ConfigCollection {
    override val basePath = "chat.suggestions"
    override val displayName = "推荐"
    override val description = "按会话设置推荐开关，不影响其他会话。"
    override val addable = false
    override val removable = false

    // 通用注册表没有调用者身份，不在这里枚举会话；审计回滚可凭原有字段路径定位。
    override fun childIds(): List<String> = emptyList()

    override fun fields(forId: String): List<ConfigField> = runBlocking {
        val session = sessions.getById(forId) ?: return@runBlocking emptyList()
        scopedFields(session.id, session.workspacePath)
    }

    suspend fun forCaller(context: AgentContext?): List<ConfigField> {
        val id = context?.sessionId ?: return emptyList()
        val session = sessions.getById(id) ?: return emptyList()
        if (context.projectRoot != session.workspacePath) return emptyList()
        return scopedFields(id, session.workspacePath)
    }

    private fun scopedFields(id: String, workspace: String): List<ConfigField> = listOf(
        field(id, workspace),
        DataStoreStrField(
            path = "$basePath.$id.feeds", displayName = "RSS / Atom",
            description = "当前会话的公开 HTTPS 订阅地址，每行一个，不填私有链接或凭据。",
            flow = suggestions.get().observe(id, workspace).map { it.subscriptions.joinToString("\n") },
            setter = { suggestions.get().sources(id, workspace, it, null) }, risk = ConfigRisk.SENSITIVE,
        ),
        DataStoreBoolField(
            path = "$basePath.$id.calendar", displayName = "推荐日历",
            description = "推荐页展示已授权日历中未来一天的安排，不返回日历内容。",
            flow = suggestions.get().observe(id, workspace).map { it.calendarEnabled },
            setter = { suggestions.get().sources(id, workspace, null, it) }, risk = ConfigRisk.SENSITIVE,
        ),
    )

    private fun field(id: String, workspace: String): ConfigField = DataStoreBoolField(
        path = "$basePath.$id.enabled",
        displayName = "当前会话的推荐",
        description = description,
        flow = suggestions.get().observe(id, workspace).map { it.enabled },
        setter = { enabled -> suggestions.get().setEnabled(id, workspace, enabled) },
    )

    override fun add(payload: ConfigValue): String = throw ConfigError.InvalidValue("此项由会话决定，不可新增")
    override fun remove(id: String): Unit = throw ConfigError.InvalidValue("此项由会话决定，不可删除")
}
