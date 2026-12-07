package com.aharou.feature.git.presentation

import android.content.Context
import com.aharou.R
import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.domain.session.SessionUseCase
import com.aharou.feature.git.domain.CloneMode
import com.aharou.feature.git.domain.ClonePhase
import com.aharou.feature.git.domain.CloneProgress
import com.aharou.feature.git.domain.GitCommandFailureException
import com.aharou.feature.git.domain.GitRepository
import com.aharou.feature.workspace.data.repository.WorkspaceRepository
import com.aharou.feature.workspace.domain.model.WorkspaceType
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 克隆编排器：处理目录选择/新建、单调进度归并、失败残留清理（含 proot l2s 断链）以及浅克隆判定。
 *
 * 从 [GitViewModel] 拆出以防止主 ViewModel 超出 1000 行架构上限。
 */
@Singleton
class GitCloneController @Inject constructor(
    private val repository: GitRepository,
    private val workspaceRepository: WorkspaceRepository,
    private val sessionUseCase: SessionUseCase,
    @param:ApplicationContext private val context: Context,
) {
    private companion object {
        const val TAG = "GitCloneController"
    }

    /** 当前工作区（或新建时的默认落盘目录）是否位于手机外部存储（FUSE），用于弹窗给慢速提示。 */
    fun isCurrentWorkspaceExternal(): Boolean =
        workspaceRepository.current.value?.type == WorkspaceType.EXTERNAL_LOCAL

    /**
     * 执行克隆：
     * - 当前工作区为空时直接克隆进当前目录；失败时清掉非 `.aharou/.aicode` 的全部残留文件与断链。
     * - 否则创建唯一独立工作区再克隆；失败时直接删除该新建工作区目录；成功后再建会话并切换。
     */
    suspend fun executeClone(
        workspaceName: String,
        url: String,
        fullHistory: Boolean,
        onProgress: (CloneProgress) -> Unit,
    ): String {
        val mode = if (fullHistory) CloneMode.FULL else CloneMode.SHALLOW
        val current = workspaceRepository.currentPath()
        val intoCurrent = workspaceRepository.isDirEmpty(current)

        var latestProgress: CloneProgress? = null
        val monotonicProgress: (CloneProgress) -> Unit = { incoming ->
            val prevPct = latestProgress?.percent ?: -1
            val merged = if (incoming.percent == null && prevPct >= 0) {
                incoming.copy(percent = prevPct)
            } else if (incoming.percent != null && incoming.percent < prevPct) {
                incoming.copy(percent = prevPct)
            } else {
                incoming
            }
            latestProgress = merged
            onProgress(merged)
        }

        if (intoCurrent) {
            return try {
                repository.cloneRepo(url, current, mode, monotonicProgress)
            } catch (e: Exception) {
                cleanupFailedDirectoryContents(current)
                throw e
            }
        }

        val target = workspaceRepository.createUniqueWorkspace(workspaceName)
            ?: throw GitCommandFailureException(
                context.getString(R.string.git_clone_workspace_failed, workspaceName)
            )
        return try {
            val output = repository.cloneRepo(url, target.path, mode, monotonicProgress)
            // 克隆成功才落会话，失败时不在侧边栏留一个空壳；标题用真实工作区名（撞名时带后缀）。
            sessionUseCase.upsertSession(
                sessionUseCase.newSessionEntity(target.path).copy(title = target.name)
            )
            workspaceRepository.switchToNewWorkspace(target.path)
            // 工作区已换：旧工作区里选中的仓库路径作废，否则后续 git 命令会在旧仓库里跑。
            repository.setRepoPath(null)
            output
        } catch (e: Exception) {
            // 失败时删掉刚建的工作区，避免侧边栏残留意料外的空壳和断链 pack 目录。
            runCatching {
                cleanupFailedDirectoryContents(target.path)
                workspaceRepository.deleteWorkspace(target.name)
            }.onFailure { FileLogger.w(TAG, "清理失败的克隆工作区异常: ${target.name}", it) }
            throw e
        }
    }

    /**
     * 清理失败克隆留下的目录内容（保留 `.aharou` 与 `.aicode`）。
     *
     * PRoot `--link2symlink` 在 pack 写入中断时可能留下普通 `File.deleteRecursively()` 删不掉的悬空符号链接，
     * 因此走 `Files.deleteIfExists` + `LinkOption.NOFOLLOW_LINKS` 逐个摘除链接与子项。
     */
    internal suspend fun cleanupFailedDirectoryContents(dirPath: String) = withContext(Dispatchers.IO) {
        val dir = File(dirPath)
        if (!dir.isDirectory) return@withContext
        val children = dir.listFiles() ?: return@withContext
        children.forEach { child ->
            if (child.name == ".aharou" || child.name == ".aicode") return@forEach
            runCatching { deleteRecursivelySafe(child) }
                .onFailure { FileLogger.w(TAG, "清理克隆残留失败: ${child.absolutePath}", it) }
        }
    }

    private fun deleteRecursivelySafe(target: File) {
        val path = target.toPath()
        if (Files.isSymbolicLink(path)) {
            Files.deleteIfExists(path)
            return
        }
        if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            target.listFiles()?.forEach { deleteRecursivelySafe(it) }
        }
        Files.deleteIfExists(path)
    }

    /** 将 [CloneProgress] 的字节/速率格式化为人类可读串，供 UI 直接拼接显示。 */
    fun formatByteSize(bytes: Long): String {
        val mib = 1024.0 * 1024.0
        val kib = 1024.0
        return when {
            bytes >= mib -> String.format(java.util.Locale.US, "%.1f MiB", bytes / mib)
            bytes >= kib -> String.format(java.util.Locale.US, "%.0f KiB", bytes / kib)
            else -> "$bytes B"
        }
    }

    fun phaseLabelRes(phase: ClonePhase): Int = when (phase) {
        ClonePhase.COUNTING -> R.string.git_clone_phase_counting
        ClonePhase.COMPRESSING -> R.string.git_clone_phase_compressing
        ClonePhase.RECEIVING -> R.string.git_clone_phase_receiving
        ClonePhase.RESOLVING -> R.string.git_clone_phase_resolving
        ClonePhase.CHECKOUT -> R.string.git_clone_phase_checkout
        ClonePhase.DONE -> R.string.git_clone_finalizing
    }

    fun formatProgress(progress: CloneProgress): String {
        val phaseLabel = context.getString(phaseLabelRes(progress.phase))
        val pct = progress.percent ?: return phaseLabel
        if (pct >= 100) return context.getString(R.string.git_clone_finalizing)
        val parts = mutableListOf("$phaseLabel $pct%")
        progress.receivedBytes?.let { parts += formatByteSize(it) }
        progress.speedBytesPerSec?.let { parts += "${formatByteSize(it)}/s" }
        return parts.joinToString(" · ")
    }
}
