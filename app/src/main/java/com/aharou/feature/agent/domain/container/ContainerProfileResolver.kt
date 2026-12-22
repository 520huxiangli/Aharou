package com.aharou.feature.agent.domain.container

import com.aharou.core.util.FileLogger
import com.aharou.feature.settings.data.repository.ContainerSettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 「这次执行该用哪个容器」的唯一解析口。
 *
 * 两件事分开：
 *  - [defaultProfile]：全局默认容器（`container.active_profile`），给没有工作区参数的调用方用
 *    （isContainerInstalled / defaultShell / notReadyHint / ensureInstalled）。
 *  - [forWorkspace]：按工作区解析，覆盖表（`container.workspace_profiles`）里有该工作区就用它，
 *    没有就走全局默认。**默认行为与加覆盖表之前完全一致**。
 *
 * 命令、文件路径和文件树共用一份快照，避免镜像 ID 未变时继续使用编辑前的挂载。
 */
@Singleton
class ContainerProfileResolver @Inject constructor(
    private val containerSettingsRepository: ContainerSettingsRepository,
    private val containerInstaller: ContainerInstaller
) {
    private data class Profiles(
        val default: ContainerProfile,
        val custom: List<ContainerProfile>,
        val overrides: Map<String, String>
    ) {
        fun resolve(path: String?): ContainerProfile {
            if (overrides.isEmpty()) return default
            val id = ContainerWorkspaceKeys.overrideFor(overrides, path) ?: return default
            return custom.firstOrNull { it.id == id } ?: default
        }
    }

    private val profiles = combine(
        containerSettingsRepository.activeProfileIdFlow,
        containerSettingsRepository.customProfilesFlow,
        containerSettingsRepository.workspaceProfilesFlow
    ) { id, custom, overrides ->
        val active = custom.firstOrNull { it.id == id } ?: custom.firstOrNull() ?: ContainerProfile.BUILTIN_ALPINE
        Profiles(active, custom, overrides)
    }.stateIn(CoroutineScope(Dispatchers.IO), SharingStarted.Eagerly,
        Profiles(ContainerProfile.BUILTIN_ALPINE, emptyList(), emptyMap()))

    fun defaultProfile(): ContainerProfile = profiles.value.default

    internal fun observeWorkspace(paths: Flow<String>): Flow<ContainerProfile> =
        combine(paths, profiles) { path, snapshot -> snapshot.resolve(path) }

    /**
     * 本次执行该用的 profile：工作区覆盖优先，没配覆盖 → 全局默认。
     *
     * 归属查找（精确匹配 + 父目录上溯）见 [ContainerWorkspaceKeys.overrideFor]。
     * 覆盖项指向的 profile 已被删除时退回全局默认，避免落到列表里第一个、完全无关的容器。
     */
    fun forWorkspace(projectPath: String?): ContainerProfile = profiles.value.resolve(projectPath)

    /**
     * 终端 PTY 用的 profile：同 [forWorkspace]，但覆盖容器的 rootfs 还没安装时退回全局默认。
     *
     * 终端页的初始化与就绪门禁（ensureInstalled / isContainerInstalled）没有工作区参数、始终面向
     * 全局默认容器；这里若硬用未安装的覆盖容器，proot 会因 rootfs 不存在直接起不来（终端一片空白）。
     * 退回去至少终端可用，原因写进日志。
     */
    fun forTerminal(projectPath: String?): ContainerProfile {
        val snapshot = profiles.value
        val profile = snapshot.resolve(projectPath)
        if (profile.id == snapshot.default.id || containerInstaller.isInstalledFor(profile)) return profile
        FileLogger.w(
            "ContainerProfileResolver",
            "工作区 $projectPath 指定的容器 ${profile.id}(${profile.name}) 尚未安装，终端暂用全局默认容器 " +
                "${snapshot.default.id}；在该容器完成初始化后自动生效"
        )
        return snapshot.default
    }
}
