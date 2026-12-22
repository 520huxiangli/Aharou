package com.aharou.feature.settings.presentation.component

import androidx.annotation.StringRes
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import com.aharou.R
import com.aharou.core.theme.Spacing
import com.aharou.core.theme.semanticColors
import compose.icons.FeatherIcons
import compose.icons.feathericons.BarChart2
import compose.icons.feathericons.BookOpen
import compose.icons.feathericons.Box
import compose.icons.feathericons.Clock
import compose.icons.feathericons.Cpu
import compose.icons.feathericons.Edit2
import compose.icons.feathericons.Eye
import compose.icons.feathericons.FileText
import compose.icons.feathericons.Globe
import compose.icons.feathericons.HardDrive
import compose.icons.feathericons.Info
import compose.icons.feathericons.Key
import compose.icons.feathericons.Link
import compose.icons.feathericons.Lock
import compose.icons.feathericons.MessageCircle
import compose.icons.feathericons.Monitor
import compose.icons.feathericons.Package
import compose.icons.feathericons.PieChart
import compose.icons.feathericons.RefreshCw
import compose.icons.feathericons.Save
import compose.icons.feathericons.Server
import compose.icons.feathericons.Shield
import compose.icons.feathericons.Sliders
import compose.icons.feathericons.Smartphone
import compose.icons.feathericons.Smile
import compose.icons.feathericons.Terminal
import compose.icons.feathericons.User
import compose.icons.feathericons.Users

/** 设置首页可直达条目的静态索引：关键词支持中英文别名，方便快速定位深层设置页。 */
internal data class SettingsSearchEntry(
    val section: SettingsSection,
    @param:StringRes val groupTitleRes: Int,
    val icon: ImageVector,
    val keywords: String
)

private val SETTINGS_SEARCH_ENTRIES = listOf(
    SettingsSearchEntry(SettingsSection.Providers, R.string.settings_category_ai, FeatherIcons.Cpu, "api key provider model openai anthropic gemini deepseek 模型 供应商 服务商 密钥"),
    SettingsSearchEntry(SettingsSection.DefaultModels, R.string.settings_category_ai, FeatherIcons.Sliders, "default model vision compaction title image voice 默认模型 视觉 压缩 标题 语音 生图"),
    SettingsSearchEntry(SettingsSection.AccountCenter, R.string.settings_category_ai, FeatherIcons.User, "oauth login account 账号 登录 授权"),
    SettingsSearchEntry(SettingsSection.Extensions, R.string.settings_category_ai, FeatherIcons.Package, "extension plugin skill mcp market 扩展 插件 技能 市场"),
    SettingsSearchEntry(SettingsSection.Mcp, R.string.settings_category_ai, FeatherIcons.Link, "mcp server stdio http sse 工具服务"),
    SettingsSearchEntry(SettingsSection.Skills, R.string.settings_category_ai, FeatherIcons.BookOpen, "skill 技能"),
    SettingsSearchEntry(SettingsSection.SkillMarket, R.string.settings_category_ai, FeatherIcons.Globe, "skill market 技能市场 下载 安装"),
    SettingsSearchEntry(SettingsSection.Plugins, R.string.settings_category_ai, FeatherIcons.Package, "plugin store operit 插件 商店"),
    SettingsSearchEntry(SettingsSection.Connectors, R.string.settings_category_ai, FeatherIcons.Link, "connector github 连接器"),
    SettingsSearchEntry(SettingsSection.Knowledge, R.string.settings_category_ai, FeatherIcons.BookOpen, "knowledge docs 知识库"),
    SettingsSearchEntry(SettingsSection.Prompts, R.string.settings_category_ai, FeatherIcons.Edit2, "prompt system 提示词 自定义"),
    SettingsSearchEntry(SettingsSection.Rules, R.string.settings_category_ai, FeatherIcons.FileText, "rule agents claude 规则"),
    SettingsSearchEntry(SettingsSection.ScheduledTasks, R.string.settings_category_ai, FeatherIcons.Clock, "schedule cron automation 定时 自动化 任务"),
    SettingsSearchEntry(SettingsSection.Soul, R.string.settings_category_aharou, FeatherIcons.Smile, "soul persona voice 人格 灵魂 角色"),
    SettingsSearchEntry(SettingsSection.Memory, R.string.settings_category_aharou, FeatherIcons.BookOpen, "memory sync recall 记忆 同步 蒸馏 归档"),
    SettingsSearchEntry(SettingsSection.AssistantDigital, R.string.settings_category_aharou, FeatherIcons.Smartphone, "assistant voice wake 助手 语音 唤醒"),
    SettingsSearchEntry(SettingsSection.TelegramBot, R.string.settings_category_aharou, FeatherIcons.MessageCircle, "telegram bot im 机器人"),
    SettingsSearchEntry(SettingsSection.WeixinBot, R.string.settings_category_aharou, FeatherIcons.MessageCircle, "weixin wechat bot im 微信 机器人"),
    SettingsSearchEntry(SettingsSection.FeishuBot, R.string.settings_category_aharou, FeatherIcons.MessageCircle, "feishu lark bot im 飞书 机器人"),
    SettingsSearchEntry(SettingsSection.QqBot, R.string.settings_category_aharou, FeatherIcons.MessageCircle, "qq napcat maibot bot im 机器人"),
    SettingsSearchEntry(SettingsSection.DingTalkBot, R.string.settings_category_aharou, FeatherIcons.MessageCircle, "dingtalk bot im 钉钉 机器人"),
    SettingsSearchEntry(SettingsSection.WeComBot, R.string.settings_category_aharou, FeatherIcons.MessageCircle, "wecom bot im 企业微信 机器人"),
    SettingsSearchEntry(SettingsSection.General, R.string.settings_category_general, FeatherIcons.Sliders, "general language timeout retry compaction 通用 语言 超时 重试 压缩"),
    SettingsSearchEntry(SettingsSection.Theme, R.string.settings_category_general, FeatherIcons.Eye, "theme dark light skin wallpaper 主题 皮肤 深色 浅色 背景 外观"),
    SettingsSearchEntry(SettingsSection.Permissions, R.string.settings_category_permissions, FeatherIcons.Lock, "permission safety gate 权限 授权 安全 拦截"),
    SettingsSearchEntry(SettingsSection.AppPermissions, R.string.settings_category_permissions, FeatherIcons.Shield, "android permission 通知 定位 短信 通话 应用权限"),
    SettingsSearchEntry(SettingsSection.Accessibility, R.string.settings_category_permissions, FeatherIcons.Eye, "a11y accessibility 无障碍"),
    SettingsSearchEntry(SettingsSection.BackgroundRun, R.string.settings_category_permissions, FeatherIcons.RefreshCw, "keepalive background battery 保活 后台 唤醒"),
    SettingsSearchEntry(SettingsSection.Container, R.string.settings_category_more, FeatherIcons.HardDrive, "container linux alpine proot rootfs image 容器 镜像"),
    SettingsSearchEntry(SettingsSection.ContainerDownloads, R.string.settings_category_more, FeatherIcons.HardDrive, "download image rootfs 下载 镜像"),
    SettingsSearchEntry(SettingsSection.ContainerSources, R.string.settings_category_more, FeatherIcons.Globe, "mirror dns apt apk 换源 镜像源"),
    SettingsSearchEntry(SettingsSection.Proxy, R.string.settings_category_more, FeatherIcons.Globe, "proxy http socks5 network 代理 网络"),
    SettingsSearchEntry(SettingsSection.Log, R.string.settings_category_more, FeatherIcons.FileText, "log debug crash 日志 排障"),
    SettingsSearchEntry(SettingsSection.ShadowScreen, R.string.settings_category_more, FeatherIcons.Monitor, "vscreen virtual display shizuku 影子屏 虚拟屏"),
    SettingsSearchEntry(SettingsSection.SubAgents, R.string.settings_category_more, FeatherIcons.Users, "subagent team concurrency 子代理 团队 并发"),
    SettingsSearchEntry(SettingsSection.RemoteServers, R.string.settings_category_more, FeatherIcons.Server, "ssh remote server 远程 服务器"),
    SettingsSearchEntry(SettingsSection.RemoteDevice, R.string.settings_category_more, FeatherIcons.Smartphone, "remote device pair 远程设备 协助 配对"),
    SettingsSearchEntry(SettingsSection.EnvVars, R.string.settings_category_more, FeatherIcons.Key, "env environment variable 环境变量"),
    SettingsSearchEntry(SettingsSection.Vault, R.string.settings_category_more, FeatherIcons.Lock, "vault secret credential 保险箱 凭据 密钥"),
    SettingsSearchEntry(SettingsSection.Storage, R.string.settings_category_more, FeatherIcons.PieChart, "storage cache cleanup 存储 空间 清理"),
    SettingsSearchEntry(SettingsSection.TokenStats, R.string.settings_category_more, FeatherIcons.BarChart2, "token cost usage cache 统计 费用 缓存"),
    SettingsSearchEntry(SettingsSection.Backup, R.string.settings_category_more, FeatherIcons.Save, "backup restore export import 备份 恢复 导出 导入"),
    SettingsSearchEntry(SettingsSection.ConfigAudit, R.string.settings_category_more, FeatherIcons.Terminal, "audit config 审计 配置记录"),
    SettingsSearchEntry(SettingsSection.About, R.string.settings_category_help, FeatherIcons.Info, "about version update 关于 版本 更新")
)

/** 设置首页：顶部支持全局搜索直达任意二级页，未搜索时展示一级分组入口。 */
@Composable
internal fun SettingsMenu(
    scrollState: ScrollState,
    onOpen: (SettingsSection) -> Unit
) {
    var searchQuery by remember { mutableStateOf("") }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(horizontal = Spacing.lg)
            .padding(bottom = Spacing.xl),
        verticalArrangement = Arrangement.spacedBy(Spacing.sm)
    ) {
        ModelSearchField(
            query = searchQuery,
            onQueryChange = { searchQuery = it },
            placeholder = stringResource(R.string.settings_finder_hint),
            modifier = Modifier.padding(top = Spacing.xs)
        )
        if (searchQuery.isNotBlank()) {
            SettingsMenuSearchResults(query = searchQuery, onOpen = { target ->
                searchQuery = ""
                onOpen(target)
            })
            return
        }
        SettingsGroup {
            SettingsRow(icon = FeatherIcons.Cpu, title = stringResource(SettingsSection.AiGroup.titleRes), onClick = { onOpen(SettingsSection.AiGroup) })
            SettingsDivider()
            SettingsRow(icon = FeatherIcons.Smile, title = stringResource(SettingsSection.AharouGroup.titleRes), onClick = { onOpen(SettingsSection.AharouGroup) })
            SettingsDivider()
            SettingsRow(icon = FeatherIcons.Sliders, title = stringResource(SettingsSection.GeneralGroup.titleRes), onClick = { onOpen(SettingsSection.GeneralGroup) })
            SettingsDivider()
            SettingsRow(icon = FeatherIcons.Shield, title = stringResource(SettingsSection.PermissionsGroup.titleRes), onClick = { onOpen(SettingsSection.PermissionsGroup) })
            SettingsDivider()
            SettingsRow(icon = FeatherIcons.Box, title = stringResource(SettingsSection.MoreGroup.titleRes), onClick = { onOpen(SettingsSection.MoreGroup) })
            SettingsDivider()
            SettingsRow(icon = FeatherIcons.Info, title = stringResource(SettingsSection.HelpGroup.titleRes), onClick = { onOpen(SettingsSection.HelpGroup) })
        }
    }
}

/** 设置首页搜索结果列表：输入关键词后直接按标题/分组/别名定位并直达二级页。 */
@Composable
internal fun SettingsMenuSearchResults(
    query: String,
    onOpen: (SettingsSection) -> Unit
) {
    val needle = query.trim().lowercase()
    val resolved = SETTINGS_SEARCH_ENTRIES.map { entry ->
        Triple(entry, stringResource(entry.section.titleRes), stringResource(entry.groupTitleRes))
    }
    val matches = remember(needle, resolved) {
        resolved.filter { (entry, title, group) ->
            title.lowercase().contains(needle) ||
                group.lowercase().contains(needle) ||
                entry.keywords.lowercase().contains(needle)
        }
    }
    if (matches.isEmpty()) {
        Text(
            text = stringResource(R.string.settings_finder_empty),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.semanticColors.subtleText,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.sm, vertical = Spacing.md)
        )
        return
    }
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        SettingsGroup {
            matches.forEachIndexed { index, (entry, title, group) ->
                if (index > 0) SettingsDivider()
                SettingsRow(
                    icon = entry.icon,
                    title = title,
                    subtitle = group,
                    onClick = { onOpen(entry.section) }
                )
            }
        }
    }
}
