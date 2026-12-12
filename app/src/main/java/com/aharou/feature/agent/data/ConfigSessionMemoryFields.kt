package com.aharou.feature.agent.data

import com.aharou.core.config.ConfigCollection
import com.aharou.core.config.ConfigError
import com.aharou.core.config.ConfigField
import com.aharou.core.config.ConfigSchema
import com.aharou.core.config.ConfigValue
import com.aharou.core.config.fields.ClosureField
import com.aharou.feature.agent.data.local.dao.ChatSessionDao
import com.aharou.feature.agent.domain.model.AgentContext
import com.aharou.feature.agent.domain.prompt.SessionMemoryMode
import com.aharou.feature.agent.domain.prompt.SessionMemoryPolicy
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.runBlocking

@Singleton
class ConfigSessionMemoryFields @Inject constructor(
    private val sessions: ChatSessionDao,
    private val policy: SessionMemoryPolicy,
) : ConfigCollection {
    override val basePath = "chat.memory"
    override val displayName = "会话记忆模式"
    override val description = "当前会话的长期记忆读写范围，子会话还受父会话限制。"
    override val addable = false
    override val removable = false
    override fun childIds(): List<String> = emptyList()

    override fun fields(forId: String): List<ConfigField> = runBlocking {
        val session = sessions.getById(forId) ?: return@runBlocking emptyList()
        listOf(field(session.id, session.workspacePath))
    }

    suspend fun forCaller(context: AgentContext?): List<ConfigField> {
        val id = context?.sessionId?.takeIf { it.isNotBlank() } ?: return emptyList()
        val session = sessions.getById(id) ?: return emptyList()
        if (session.workspacePath != context.projectRoot) return emptyList()
        return listOf(field(id, session.workspacePath))
    }

    private fun field(id: String, workspace: String) = ClosureField(
        path = "$basePath.$id.mode", displayName = displayName, description = description,
        valueSchema = ConfigSchema.StrEnum(SessionMemoryMode.entries.map { it.name }),
        reader = { ConfigValue.Str(policy.mode(id).name) },
        writer = { value ->
            // 等待确认时会话可能被删除或换了工作区。
            if (runBlocking { sessions.getById(id)?.workspacePath } != workspace) {
                throw ConfigError.InvalidValue("会话或工作区已变化")
            }
            policy.setMode(id, SessionMemoryMode.valueOf((value as ConfigValue.Str).value))
        },
    )

    override fun add(payload: ConfigValue): String = throw ConfigError.InvalidValue("此项随会话创建")
    override fun remove(id: String): Unit = throw ConfigError.InvalidValue("此项随会话管理")
}
