package com.aharou.feature.agent.presentation

import com.aharou.feature.agent.domain.container.ContainerOsDetector
import com.aharou.feature.agent.domain.container.ContainerProfileResolver
import com.aharou.feature.workspace.data.repository.WorkspaceRepository
import com.aharou.feature.settings.data.repository.ExecutionMode
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map

/**
 * 「当前容器」根节点的显示名与图标来源：名称取当前选中的 profile，系统类型取已检测缓存，
 * 本地 / 远程看该 profile 的执行模式。
 *
 * 放在独立类里而非 ViewModel 内，是为了不再往已到行数上限的 AIAgentViewModel 里堆逻辑。
 */
@Singleton
class ContainerTreeRootProvider @Inject constructor(
    profileResolver: ContainerProfileResolver,
    workspaceRepository: WorkspaceRepository,
    private val containerOsDetector: ContainerOsDetector
) {
    val containerRoot: Flow<FileTreeRoot.Container> = combine(
        // 即使标签和展开集合相同，换工作区或换挂载源也必须重建目录监听。
        profileResolver.observeWorkspace(workspaceRepository.current.map { workspaceRepository.currentPath() }),
        containerOsDetector.osMap
    ) { profile, osMap ->
        FileTreeRoot.Container(
            label = profile.name,
            osId = osMap[profile.id],
            remote = profile.mode == ExecutionMode.REMOTE_SSH
        )
    }
}
