package com.aharou.feature.plugin.domain

import com.aharou.core.util.FileLogger
import com.aharou.feature.plugin.data.PluginBackupPermissionRepository
import com.aharou.feature.plugin.data.PluginShizukuPermissionRepository
import com.aharou.feature.plugin.overlay.PluginOverlayManager
import com.aharou.feature.plugin.runtime.PluginHookDispatcher
import com.aharou.feature.plugin.runtime.PluginProviderRegistrar
import com.aharou.feature.plugin.runtime.PluginTerminalRunner
import com.aharou.feature.plugin.runtime.PluginTipManager
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 插件启停与卸载的统一协调器。
 *
 * `PluginsViewModel` 与 `ExtensionsViewModel` 共用同一套生命周期副作用：
 * Hook 分发、供应商同步/移除、高危权限撤销、以及悬浮窗/终端/提示清理，
 * 避免从「扩展」页操作插件时漏掉清理逻辑。
 */
@Singleton
class PluginLifecycleCoordinator @Inject constructor(
    private val manager: PluginManager,
    private val pluginHookDispatcher: PluginHookDispatcher,
    private val pluginProviderRegistrar: PluginProviderRegistrar,
    private val shizukuPermissionRepository: PluginShizukuPermissionRepository,
    private val backupPermissionRepository: PluginBackupPermissionRepository,
    private val overlayManager: PluginOverlayManager,
    private val pluginTerminalRunner: PluginTerminalRunner,
    private val tipManager: PluginTipManager
) {

    suspend fun setEnabled(id: String, enabled: Boolean) {
        if (!enabled) pluginHookDispatcher.dispatchPluginDisabled(id)
        if (manager.setEnabled(id, enabled)) {
            if (enabled) {
                syncProviders(id)
                pluginHookDispatcher.dispatchPluginEnabled(id)
            } else {
                removeProviders(id)
            }
        }
        if (!enabled) {
            pluginTerminalRunner.closePlugin(id)
            tipManager.dismissPlugin(id)
            overlayManager.closePlugin(id)
        }
    }

    suspend fun uninstall(id: String) {
        pluginHookDispatcher.dispatchPluginUninstalled(id)
        manager.uninstall(id)
        if (manager.plugins.value.none { it.id == id }) {
            removeProviders(id)
            shizukuPermissionRepository.revoke(id)
            overlayManager.revokePermissionAndClosePlugin(id)
            backupPermissionRepository.revoke(id)
        } else {
            overlayManager.closePlugin(id)
        }
        pluginTerminalRunner.closePlugin(id)
        tipManager.dismissPlugin(id)
    }

    /** 提供商注册失败不影响安装/启停本身；插件页重新切换一次即可重试。 */
    suspend fun syncProviders(pluginId: String) {
        try {
            pluginProviderRegistrar.sync(pluginId)
        } catch (e: Exception) {
            FileLogger.e(TAG, "同步插件提供商失败: $pluginId", e)
        }
    }

    suspend fun removeProviders(pluginId: String) {
        try {
            pluginProviderRegistrar.removeAll(pluginId)
        } catch (e: Exception) {
            FileLogger.e(TAG, "移除插件提供商失败: $pluginId", e)
        }
    }

    private companion object {
        const val TAG = "PluginLifecycleCoordinator"
    }
}
