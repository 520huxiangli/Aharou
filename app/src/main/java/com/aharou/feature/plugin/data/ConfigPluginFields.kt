package com.aharou.feature.plugin.data

import com.aharou.core.config.ConfigCollection
import com.aharou.core.config.ConfigError
import com.aharou.core.config.ConfigField
import com.aharou.core.config.ConfigRegistry
import com.aharou.core.config.ConfigSchema
import com.aharou.core.config.ConfigValue
import com.aharou.core.config.fields.ClosureField
import com.aharou.core.config.fields.ReadOnlyField
import com.aharou.core.util.FileLogger
import com.aharou.feature.plugin.domain.InstalledPlugin
import com.aharou.feature.plugin.domain.PluginManager
import com.aharou.feature.plugin.overlay.PluginOverlayManager
import com.aharou.feature.plugin.runtime.PluginHookDispatcher
import com.aharou.feature.plugin.runtime.PluginProviderRegistrar
import com.aharou.feature.plugin.runtime.PluginTerminalRunner
import com.aharou.feature.plugin.runtime.PluginTipManager
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.runBlocking

/**
 * 已安装插件 → 配置通道（集合式）。
 *
 * 暴露 `plugins.<id>.enabled`（可写开关，启停同步生命周期 hook、provider、运行时资源）
 * 与只读 `plugins.<id>.status` / `version` / `name` / `active` / `errors`，并支持 `remove` 卸载。
 * 遵循「只诊断不阻断」原则：状态与错误信息如实展示，不拦截启停或状态查看。
 */
@Singleton
class ConfigPluginFields @Inject constructor(
    private val pluginManager: PluginManager,
    private val pluginHookDispatcher: PluginHookDispatcher,
    private val pluginProviderRegistrar: PluginProviderRegistrar,
    private val pluginTerminalRunner: PluginTerminalRunner,
    private val tipManager: PluginTipManager,
    private val overlayManager: PluginOverlayManager,
    private val shizukuPermissionRepository: PluginShizukuPermissionRepository,
    private val overlayPermissionRepository: PluginOverlayPermissionRepository,
    private val backupPermissionRepository: PluginBackupPermissionRepository,
) {
    fun registerInto(registry: ConfigRegistry) {
        registry.register(PluginCollection())
    }

    private fun installedPlugins(): List<InstalledPlugin> {
        pluginManager.ensureLoaded()
        return pluginManager.plugins.value
    }

    private fun findPlugin(id: String): InstalledPlugin? =
        installedPlugins().firstOrNull { it.id == id }

    private fun setEnabledSync(id: String, enabled: Boolean) = runBlocking {
        if (!enabled) runCatching { pluginHookDispatcher.dispatchPluginDisabled(id) }
        val ok = pluginManager.setEnabled(id, enabled)
        if (!ok) throw ConfigError.InvalidValue("插件不存在或更新状态失败：$id")
        if (enabled) {
            runCatching { pluginProviderRegistrar.sync(id) }
                .onFailure { FileLogger.w(TAG, "同步插件提供商失败: $id", it) }
            runCatching { pluginHookDispatcher.dispatchPluginEnabled(id) }
        } else {
            runCatching { pluginProviderRegistrar.removeAll(id) }
                .onFailure { FileLogger.w(TAG, "移除插件提供商失败: $id", it) }
            pluginTerminalRunner.closePlugin(id)
            tipManager.dismissPlugin(id)
            overlayManager.closePlugin(id)
        }
    }

    private fun uninstallSync(id: String) = runBlocking {
        runCatching { pluginHookDispatcher.dispatchPluginUninstalled(id) }
        val removed = pluginManager.uninstall(id)
        if (!removed && pluginManager.plugins.value.any { it.id == id }) {
            throw ConfigError.InvalidValue("卸载插件失败：$id")
        }
        if (pluginManager.plugins.value.none { it.id == id }) {
            runCatching { pluginProviderRegistrar.removeAll(id) }
            runCatching { shizukuPermissionRepository.revoke(id) }
            runCatching { overlayPermissionRepository.revoke(id) }
            runCatching { backupPermissionRepository.revoke(id) }
        }
        pluginTerminalRunner.closePlugin(id)
        tipManager.dismissPlugin(id)
        overlayManager.closePlugin(id)
    }

    private inner class PluginCollection : ConfigCollection {
        override val basePath = "plugins"
        override val displayName = "已安装插件"
        override val description =
            "已安装的插件列表（plugins.<id>.*）。支持读取 status / version / name / active / errors，" +
                "修改 enabled 启停插件，以及 remove 卸载插件（不支持 add，安装请走插件导入流程）。"
        override val addable = false
        override val removable = true

        override fun childIds(): List<String> = installedPlugins().map { it.id }

        override fun fields(forId: String): List<ConfigField> {
            if (findPlugin(forId) == null) return emptyList()
            val path = "$basePath.$forId"
            return listOf(
                ClosureField(
                    path = "$path.enabled",
                    displayName = "启用（$forId）",
                    description = "启用或停用该插件，并同步其工具、Hook 与自定义供应商。",
                    valueSchema = ConfigSchema.Bool,
                    revertable = true,
                    reader = { ConfigValue.Bool(findPlugin(forId)?.record?.enabled ?: false) },
                    writer = { v ->
                        val b = (v as? ConfigValue.Bool)?.value
                            ?: throw ConfigError.TypeMismatch("boolean")
                        setEnabledSync(forId, b)
                    },
                ),
                ReadOnlyField(
                    path = "$path.status",
                    displayName = "状态（$forId）",
                    description = "插件健康状态：OK / MISSING / CORRUPTED / INVALID。",
                    valueSchema = ConfigSchema.StrEnum(listOf("OK", "MISSING", "CORRUPTED", "INVALID")),
                    reader = { ConfigValue.Str(findPlugin(forId)?.status?.name ?: "MISSING") },
                ),
                ReadOnlyField(
                    path = "$path.active",
                    displayName = "运行中（$forId）",
                    description = "是否已启用且状态正常（isActive）。",
                    valueSchema = ConfigSchema.Bool,
                    reader = { ConfigValue.Bool(findPlugin(forId)?.isActive ?: false) },
                ),
                ReadOnlyField(
                    path = "$path.version",
                    displayName = "版本（$forId）",
                    description = "当前安装版本号。",
                    valueSchema = ConfigSchema.Str(),
                    reader = { ConfigValue.Str(findPlugin(forId)?.record?.version.orEmpty()) },
                ),
                ReadOnlyField(
                    path = "$path.name",
                    displayName = "名称（$forId）",
                    description = "插件展示名称。",
                    valueSchema = ConfigSchema.Str(),
                    reader = {
                        val p = findPlugin(forId)
                        val title = p?.manifest?.name?.resolve(Locale.getDefault().toLanguageTag()) ?: forId
                        ConfigValue.Str(title)
                    },
                ),
                ReadOnlyField(
                    path = "$path.errors",
                    displayName = "诊断错误（$forId）",
                    description = "插件校验或加载诊断信息（只报告不阻断），无错误为空串。",
                    valueSchema = ConfigSchema.Str(),
                    reader = {
                        val errs = findPlugin(forId)?.errors.orEmpty()
                            .joinToString("；") { e -> listOfNotNull(e.code.name, e.detail).joinToString(":") }
                        ConfigValue.Str(errs)
                    },
                ),
            )
        }

        override fun add(payload: ConfigValue): String =
            throw ConfigError.InvalidValue("插件不支持通过 config 新增，请在插件页面或市场导入安装")

        override fun remove(id: String) {
            if (findPlugin(id) == null) throw ConfigError.InvalidValue("插件不存在：$id")
            uninstallSync(id)
        }
    }

    private companion object {
        const val TAG = "ConfigPluginFields"
    }
}
