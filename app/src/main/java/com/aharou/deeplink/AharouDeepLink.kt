package com.aharou.deeplink

import android.content.Intent
import android.net.Uri
import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.presentation.AIAgentViewModel
import com.aharou.feature.settings.presentation.component.SettingsSection
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * 应用内深链 `aharou://…` 的导航目标。
 *
 * **深链只能导航，不能触发任何写操作或工具调用**：解析结果只交给 [AharouDeepLinkEffect] 做页面跳转，
 * 不读文件、不发消息、不跑工具、不改任何设置值。未知 / 非法路径一律落到 [Home] 或设置首页。
 */
internal sealed interface AharouDeepLink {
    /** `aharou://session/<uuid>`：打开指定会话（id 必须是 UUID 形态且会话确实存在）。 */
    data class OpenSession(val sessionId: String) : AharouDeepLink

    /** `aharou://settings` / `aharou://settings/<section>`：设置首页或白名单内的二级页。 */
    data class OpenSettings(val section: SettingsSection?) : AharouDeepLink

    /** `aharou://new`：新建会话。 */
    data object NewSession : AharouDeepLink

    /** 回落目标（聊天首页）：未知 host、非法 section、id 缺失或非法都走这里。 */
    data object Home : AharouDeepLink
}

/**
 * `aharou://settings/<section>` 的分区白名单与待打开请求。
 *
 * 白名单只列设置首页的**一级分区**：编辑器 / 详情页需要额外参数，一律不开放。
 * 这里只登记「要打开哪个设置页」，不携带也不写入任何设置值。
 */
internal object SettingsDeepLinkRequests {

    /** 路径段 → 设置分区；键就是深链里允许出现的字面量。 */
    private val BY_PATH: Map<String, SettingsSection> = mapOf(
        "general" to SettingsSection.General,
        "theme" to SettingsSection.Theme,
        "providers" to SettingsSection.Providers,
        "models" to SettingsSection.DefaultModels,
        "mcp" to SettingsSection.Mcp,
        "skills" to SettingsSection.Skills,
        "plugins" to SettingsSection.Plugins,
        "subagents" to SettingsSection.SubAgents,
        "scheduled-tasks" to SettingsSection.ScheduledTasks,
        "prompts" to SettingsSection.Prompts,
        "rules" to SettingsSection.Rules,
        "memory" to SettingsSection.Memory,
        "container" to SettingsSection.Container,
        "log" to SettingsSection.Log,
        "permissions" to SettingsSection.Permissions,
        "storage" to SettingsSection.Storage,
        "backup" to SettingsSection.Backup,
        "about" to SettingsSection.About,
    )

    /** 白名单查询；未知 / 缺省返回 null（调用方落回设置首页）。 */
    fun section(rawPath: String?): SettingsSection? =
        rawPath?.let { BY_PATH[it.lowercase()] }

    private val _pending = MutableStateFlow<SettingsSection?>(null)

    /** 待打开的设置分区；由设置页消费后置回 null。 */
    val pending: MutableStateFlow<SettingsSection?> = _pending

    fun request(section: SettingsSection) {
        _pending.value = section
    }

    fun consume() {
        _pending.value = null
    }
}

/**
 * `aharou://` 深链的解析与投递。
 *
 * 路由表：
 * ```
 * aharou://session/<uuid>      → 打开指定会话
 * aharou://settings            → 设置首页
 * aharou://settings/<section>  → 设置二级页（section 走 [SettingsDeepLinkRequests] 白名单）
 * aharou://new                 → 新建会话
 * ```
 * 其它任何形态（未知 host、多出来的路径段、非 UUID 的会话 id、未知 section）都回落到首页 / 设置首页。
 */
internal object AharouDeepLinks {

    const val SCHEME = "aharou"

    /** 会话 id 由 `UUID.randomUUID()` 生成；只接受这一种形态，不做任意字符串拼接。 */
    private val SESSION_ID_REGEX =
        Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

    /** 等会话列表落地的上限：冷启动时深链可能早于 Room 首次查询返回。 */
    private const val SESSION_LOOKUP_TIMEOUT_MS = 1500L

    /** 等当前工作区就绪的上限：`newSession()` 在工作区为空时直接返回。 */
    private const val WORKSPACE_WAIT_TIMEOUT_MS = 3000L

    private val _pending = MutableStateFlow<AharouDeepLink?>(null)

    /** 待处理的深链目标；[AharouDeepLinkEffect] 消费后置空。 */
    val pending: MutableStateFlow<AharouDeepLink?> = _pending

    /** 是否是 `aharou://` 深链（同样走 ACTION_VIEW，需与「打开方式」的文件导入区分开）。 */
    fun isDeepLink(intent: Intent?): Boolean =
        intent?.action == Intent.ACTION_VIEW &&
            intent.data?.scheme?.equals(SCHEME, ignoreCase = true) == true

    /**
     * 解析并投递深链；不是深链时返回 false，调用方继续走原有 Intent 分支。
     *
     * 消费后清掉 Intent 上的 action / data：singleTask 复用与 Activity 重建时不会重复导航，
     * 也不会被「打开方式」的文件导入分支误当成附件。
     */
    fun accept(intent: Intent?): Boolean {
        if (!isDeepLink(intent)) return false
        val uri = intent?.data
        val target = runCatching { parse(uri) }.getOrElse {
            FileLogger.w("DeepLink", "深链解析失败，回落首页：$uri", it)
            AharouDeepLink.Home
        }
        FileLogger.i("DeepLink", "收到深链：$uri -> $target")
        intent?.apply {
            action = null
            data = null
        }
        _pending.value = target
        return true
    }

    fun parse(uri: Uri?): AharouDeepLink {
        if (uri == null || !uri.scheme.equals(SCHEME, ignoreCase = true)) return AharouDeepLink.Home
        val host = uri.host?.lowercase() ?: return AharouDeepLink.Home
        val segments = uri.pathSegments.orEmpty().filter { it.isNotEmpty() }
        return when (host) {
            "session" -> {
                val id = segments.singleOrNull()
                if (id != null && SESSION_ID_REGEX.matches(id)) {
                    AharouDeepLink.OpenSession(id)
                } else {
                    AharouDeepLink.Home
                }
            }
            "settings" -> AharouDeepLink.OpenSettings(
                // 多出来的层级与未知 section 都落到设置首页，不打开任意页面。
                if (segments.size <= 1) SettingsDeepLinkRequests.section(segments.firstOrNull()) else null
            )
            "new" -> if (segments.isEmpty()) AharouDeepLink.NewSession else AharouDeepLink.Home
            else -> AharouDeepLink.Home
        }
    }

    /** 会话是否存在：只认已加载会话列表里出现过的 id，限时等一次 Room 首次查询。 */
    suspend fun sessionExists(vm: AIAgentViewModel, id: String): Boolean {
        var waited = 0L
        while (waited <= SESSION_LOOKUP_TIMEOUT_MS) {
            if (vm.sessionsByWorkspace.value.values.any { list -> list.any { it.id == id } }) return true
            delay(50)
            waited += 50
        }
        return false
    }

    /** 等当前工作区就绪（会话与工作区都还没选时返回空串）。 */
    suspend fun awaitWorkspace(vm: AIAgentViewModel) {
        var waited = 0L
        while (vm.currentSessionWorkspace.value.isBlank() && waited < WORKSPACE_WAIT_TIMEOUT_MS) {
            delay(50)
            waited += 50
        }
    }
}
