package com.aharou.feature.plugin.presentation

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.aharou.R
import com.aharou.core.theme.Spacing
import com.aharou.feature.plugin.domain.PluginContent
import com.aharou.feature.settings.presentation.component.SettingsDivider
import com.aharou.feature.settings.presentation.component.SettingsGroup
import com.aharou.feature.settings.presentation.component.SettingsGroupHeader
import compose.icons.FeatherIcons
import compose.icons.feathericons.Activity
import compose.icons.feathericons.BookOpen
import compose.icons.feathericons.Cloud
import compose.icons.feathericons.Monitor
import compose.icons.feathericons.Server
import compose.icons.feathericons.Settings
import compose.icons.feathericons.Terminal
import compose.icons.feathericons.Tool
import compose.icons.feathericons.Users
import compose.icons.feathericons.Zap

/**
 * 详情页能力列表的类别。类别本身是展示层概念：清单没有统一的 category 字段，
 * 这里按 `PluginContent` 里的贡献容器分组，新增贡献类型时补到 [OTHER] 或新开类别。
 */
internal enum class PluginCapabilityCategory(val key: String, @StringRes val titleRes: Int) {
    TOOLS("tools", R.string.plugins_capability_group_tools),
    SKILLS("skills", R.string.plugins_capability_group_skills),
    AGENTS("agents", R.string.plugins_capability_group_agents),
    UI("ui", R.string.plugins_capability_group_ui),
    OTHER("other", R.string.plugins_capability_group_other)
}

internal data class PluginCapabilityGroup(
    val category: PluginCapabilityCategory,
    val items: List<PluginContentItem>
) {
    val key: String get() = category.key
}

/**
 * 只记「用户主动折叠的组」，默认全部展开；插件里没有的类别本就不进列表。
 * 与外部会话侧栏的分组折叠保持同一套交互。
 */
@Stable
internal class PluginCapabilityCollapseState internal constructor(initialCollapsed: Set<String>) {

    var collapsedGroupKeys by mutableStateOf(initialCollapsed)
        private set

    fun isExpanded(key: String): Boolean = key !in collapsedGroupKeys

    fun toggle(key: String) {
        collapsedGroupKeys = if (key in collapsedGroupKeys) {
            collapsedGroupKeys - key
        } else {
            collapsedGroupKeys + key
        }
    }
}

@Composable
internal fun rememberPluginCapabilityCollapseState(): PluginCapabilityCollapseState = rememberSaveable(
    saver = listSaver<PluginCapabilityCollapseState, String>(
        save = { it.collapsedGroupKeys.toList() },
        restore = { PluginCapabilityCollapseState(it.toSet()) }
    )
) { PluginCapabilityCollapseState(emptySet()) }

/**
 * 把插件贡献按类别归组；空类别不返回。
 *
 * 条目字段与 [pluginContentItems] 保持同一口径：安装预览仍走那份平铺列表，
 * 两处都从 `PluginContent` 取数，新增贡献类型时不要只补一边。
 */
@Composable
internal fun pluginCapabilityGroups(
    content: PluginContent,
    languageTag: String
): List<PluginCapabilityGroup> {
    val tools = content.tools.map { entry ->
        PluginContentItem(
            FeatherIcons.Zap,
            entry.title.resolve(languageTag),
            entry.description.resolve(languageTag)
        )
    } + content.workspaceTools.map { entry ->
        PluginContentItem(
            FeatherIcons.Tool,
            entry.title.resolve(languageTag),
            entry.description.resolve(languageTag)
        )
    }

    val skills = content.skills.map { entry ->
        PluginContentItem(FeatherIcons.BookOpen, entry.localId, entry.skill.description)
    }

    val agents = content.agents.map { entry ->
        PluginContentItem(FeatherIcons.Users, entry.localId, entry.definition.description)
    }

    val uiEntries = content.uiEntries.map { entry ->
        PluginContentItem(FeatherIcons.Settings, entry.title.resolve(languageTag), entry.slot.orEmpty())
    }

    val other = buildList {
        content.hooks.forEach { entry ->
            add(PluginContentItem(FeatherIcons.Activity, entry.event, entry.handler))
        }
        content.mcp.forEach { entry ->
            add(PluginContentItem(FeatherIcons.Server, entry.originalName, mcpDescription(entry)))
        }
        content.providers.forEach { entry ->
            add(PluginContentItem(FeatherIcons.Cloud, entry.name.resolve(languageTag), entry.baseUrl))
        }
        content.modelAccess?.let { declaration ->
            add(
                PluginContentItem(
                    FeatherIcons.Server,
                    stringResource(R.string.plugins_model_access_section),
                    "${declaration.purpose} · ${stringResource(R.string.plugins_model_access_desc)}"
                )
            )
        }
        content.shizuku?.let { declaration ->
            add(
                PluginContentItem(
                    FeatherIcons.Terminal,
                    stringResource(R.string.plugins_shizuku_section),
                    declaration.purpose
                )
            )
        }
        content.overlay?.let { declaration ->
            add(
                PluginContentItem(
                    FeatherIcons.Monitor,
                    stringResource(R.string.plugins_overlay_section),
                    declaration.purpose
                )
            )
        }
    }

    return listOf(
        PluginCapabilityGroup(PluginCapabilityCategory.TOOLS, tools),
        PluginCapabilityGroup(PluginCapabilityCategory.SKILLS, skills),
        PluginCapabilityGroup(PluginCapabilityCategory.AGENTS, agents),
        PluginCapabilityGroup(PluginCapabilityCategory.UI, uiEntries),
        PluginCapabilityGroup(PluginCapabilityCategory.OTHER, other)
    ).filter { it.items.isNotEmpty() }
}

/** 详情页「提供的内容」：按类别分组、可折叠；全部为空时保持原空态。 */
@Composable
internal fun PluginCapabilityGroupsSection(
    content: PluginContent,
    languageTag: String,
    active: Boolean
) {
    val groups = pluginCapabilityGroups(content, languageTag)
    if (groups.isEmpty()) {
        SettingsGroupHeader(text = stringResource(R.string.plugins_section_contents))
        SettingsGroup {
            Text(
                text = stringResource(R.string.plugins_no_contents),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Spacing.lg, vertical = 12.dp)
            )
        }
        return
    }

    val collapseState = rememberPluginCapabilityCollapseState()
    groups.forEach { group ->
        val expanded = collapseState.isExpanded(group.key)
        SettingsGroupHeader(
            text = "${stringResource(group.category.titleRes)} · ${group.items.size}",
            expanded = expanded,
            onToggle = { collapseState.toggle(group.key) }
        )
        if (expanded) {
            SettingsGroup {
                group.items.forEachIndexed { index, item ->
                    if (index > 0) SettingsDivider()
                    ContentRow(
                        icon = item.icon,
                        title = item.title,
                        description = item.description,
                        active = active
                    )
                }
            }
        }
    }
}
