package com.aharou.feature.extension.domain

import android.content.Context
import com.aharou.feature.agent.domain.knowledge.KnowledgeCatalog
import com.aharou.feature.agent.domain.mcp.McpConfigRepository
import com.aharou.feature.agent.domain.knowledge.KnowledgeSourceRepository
import com.aharou.feature.agent.domain.skill.SkillConfigRepository
import com.aharou.feature.agent.domain.skill.SkillRepository
import com.aharou.feature.agent.domain.skill.market.SkillInstallRepository
import com.aharou.feature.connectors.domain.ConnectorLibrary
import com.aharou.feature.plugin.domain.PluginManager
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 四类扩展的汇总视图：给统一入口页的列表用。
 *
 * 「已安装」在四类里本来含义不同——插件是容器里跑的服务、技能是落在全局或项目目录下的一堆文件、
 * 知识库只是引用了一个远端仓库、连接器压根不装（内置模板）。所以这里只把它们渲染成同一张卡片的
 * 形状，状态与措辞仍按各自的口径换算，谁也不迁就谁。
 */
@Singleton
class InstalledExtensionAggregator @Inject constructor(
    private val skillRepository: SkillRepository,
    private val skillConfigRepository: SkillConfigRepository,
    private val skillInstalls: SkillInstallRepository,
    private val knowledgeCatalog: KnowledgeCatalog,
    private val knowledgeSources: KnowledgeSourceRepository,
    private val mcpConfigRepository: McpConfigRepository,
    private val pluginManager: PluginManager,
    @param:ApplicationContext private val context: Context,
) {

    /** 全部已有扩展：插件 + 技能 + 知识库源 + 内置连接器。UI 层按 [ExtensionEntry.kind] 分组。 */
    suspend fun installed(): List<ExtensionEntry> = buildList {
        addAll(pluginEntries())
        addAll(skillEntries())
        addAll(mcpEntries())
        addAll(knowledgeEntries())
        addAll(connectorEntries())
    }

    /** 已装插件。状态口径与插件页的开关一致：启用且清单可读算运行中。 */
    private fun pluginEntries(): List<ExtensionEntry> =
        pluginManager.plugins.value.map { installed ->
            val manifest = installed.manifest
            ExtensionEntry(
                id = "plugin:${installed.id}",
                kind = ExtensionKind.PLUGIN,
                name = manifest?.name?.resolve(language)?.takeIf { it.isNotBlank() } ?: installed.id,
                description = manifest?.description?.resolve(language).orEmpty(),
                author = manifest?.publisher.orEmpty(),
                version = manifest?.version?.toString().orEmpty(),
                sourceLabel = manifest?.publisher.orEmpty(),
                state = if (installed.isActive) ExtensionState.RUNNING else ExtensionState.INSTALLED,
            )
        }

    /** 已配置的 MCP 服务器（全局 + 项目级合并，项目优先）。 */
    private suspend fun mcpEntries(): List<ExtensionEntry> =
        mcpConfigRepository.getEffectiveEntries().map { entry ->
            val server = entry.server
            ExtensionEntry(
                id = "mcp:${server.name}",
                kind = ExtensionKind.MCP,
                name = server.name,
                description = if (server.isStdio) server.command.orEmpty() else server.url.orEmpty(),
                sourceLabel = entry.scope.name,
                state = if (server.enabled) ExtensionState.RUNNING else ExtensionState.INSTALLED,
                detail = if (server.isStdio) "stdio" else "http",
            )
        }

    private suspend fun skillEntries(): List<ExtensionEntry> {
        // 版本与来源只有安装记录里有——技能文件本身不带这些，本地手写的技能就查不到记录
        val records = skillInstalls.all()
        val disabled = skillConfigRepository.disabledNames()
        return skillRepository.listAllSkills().map { entry ->
            val name = entry.skill.name
            val lowered = name.lowercase()
            val record = records[lowered]
            ExtensionEntry(
                id = "skill:$name",
                kind = ExtensionKind.SKILL,
                name = name,
                description = entry.skill.description,
                version = record?.version.orEmpty(),
                sourceLabel = record?.source.orEmpty(),
                // 与插件/MCP 口径一致：启用记为 RUNNING，在禁用名单里的记为 INSTALLED
                state = if (lowered in disabled) ExtensionState.INSTALLED else ExtensionState.RUNNING,
                detail = entry.scope.name,
            )
        }
    }

    private fun knowledgeEntries(): List<ExtensionEntry> {
        val custom = knowledgeSources.all().keys
        return knowledgeCatalog.load().sources.map { (id, def) ->
            ExtensionEntry(
                id = "knowledge:$id",
                kind = ExtensionKind.KNOWLEDGE,
                name = def.displayName(language),
                description = def.displayDescription(language),
                sourceLabel = def.repo,
                detail = def.branch,
                // 用户自己加的与出厂源分开标：出厂源删不掉，用户源可以
                state = if (id in custom) ExtensionState.INSTALLED else ExtensionState.AVAILABLE,
            )
        }
    }

    private fun connectorEntries(): List<ExtensionEntry> =
        ConnectorLibrary.load(context).connectors.map { connector ->
            ExtensionEntry(
                id = "connector:${connector.id}",
                kind = ExtensionKind.CONNECTOR,
                name = connector.name,
                description = connector.about.resolve(language),
                sourceLabel = connector.category,
                detail = connector.auth.kind,
            )
        }

    /**
     * 界面语言。不能用 `Locale.getDefault()`：per-app 语言下进程 Locale 未必跟着 App 走，
     * 系统英文 + App 选中文时会挑到英文那份名字（技能市场踩过同一个坑）。
     */
    private val language: String
        get() = context.resources.configuration.locales[0].language
}