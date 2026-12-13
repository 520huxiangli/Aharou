package com.aharou.feature.workspace.domain

import com.aharou.feature.agent.domain.container.ContainerProfileResolver
import com.aharou.feature.settings.data.repository.ExecutionMode
import com.aharou.feature.settings.data.repository.ExecutionModeHolder
import com.aharou.feature.workspace.data.repository.WorkspaceRepository
import java.io.File
import java.io.InputStream
import java.nio.charset.Charset
import javax.inject.Inject
import javax.inject.Singleton

/**
 * [FileAccessProvider] 的委托层：同时持有本地与远程两套实现，每次方法调用时按
 * [ExecutionModeHolder.currentMode] 转发到对应实现。
 *
 * 这样 Hilt 注入时机不再影响最终行为——无论 [FileAccessProvider] 在何时被首次注入，
 * 真正读写文件时才读取当前模式。
 */
@Singleton
class DelegatingFileAccess private constructor(
    private val modeHolder: ExecutionModeHolder,
    private val profileResolver: ContainerProfileResolver,
    private val localLeg: FileAccessProvider,
    private val remoteLeg: FileAccessProvider,
    /** 绑定副本固定本地或远程后端，避免配置变化让同一次编辑悄悄换腿。 */
    private val workspaceRepository: WorkspaceRepository,
    private val boundMode: ExecutionMode? = null,
    private val boundTree: SafTreeFileAccess? = null,
) : FileAccessProvider {

    @Inject
    constructor(
        modeHolder: ExecutionModeHolder,
        profileResolver: ContainerProfileResolver,
        localFileAccess: LocalFileAccess,
        remoteSftpFileAccess: RemoteSftpFileAccess,
        workspaceRepository: WorkspaceRepository,
    ) : this(
        modeHolder,
        profileResolver,
        localFileAccess,
        // 远程读取保留默认值，写入失败由调用方处理。
        SafeFileAccessProvider(remoteSftpFileAccess),
        workspaceRepository,
    )

    private fun delegate(path: String, destination: String? = null): FileAccessProvider {
        if ((boundMode ?: modeHolder.currentMode()) == ExecutionMode.REMOTE_SSH) return remoteLeg
        val tree = if (boundMode != null) boundTree else workspaceRepository.treeAccess(workspaceRepository.currentPath())
        if (tree == null) return localLeg
        val useTree = tree.handles(path)
        // 双路径操作不能交给只认识其中一个路径的后端。
        if (destination != null) require(useTree == tree.handles(destination))
        return if (useTree) tree else localLeg
    }

    /** 绑定会话工作区的副本，两条访问腿使用相同的工作区根。 */
    override fun forWorkspace(workspacePath: String): FileAccessProvider {
        if (workspacePath.isBlank()) return this
        val mode = profileResolver.forWorkspace(workspacePath).mode
        return DelegatingFileAccess(
            modeHolder,
            profileResolver,
            localLeg.forWorkspace(workspacePath),
            remoteLeg.forWorkspace(workspacePath),
            workspaceRepository,
            mode,
            if (mode == ExecutionMode.REMOTE_SSH) null else workspaceRepository.treeAccess(workspacePath),
        )
    }

    override fun readFile(path: String): String = delegate(path).readFile(path)

    override fun readLines(path: String): Sequence<String> = delegate(path).readLines(path)

    override fun writeFile(path: String, content: String, overwrite: Boolean, encoding: Charset) =
        delegate(path).writeFile(path, content, overwrite, encoding)

    override fun exists(path: String): Boolean = delegate(path).exists(path)

    override fun isDirectory(path: String): Boolean = delegate(path).isDirectory(path)

    override fun isFile(path: String): Boolean = delegate(path).isFile(path)

    override fun fileSize(path: String): Long = delegate(path).fileSize(path)

    override fun lastModified(path: String): Long = delegate(path).lastModified(path)

    override fun fingerprint(path: String): String? = delegate(path).fingerprint(path)

    override fun permissions(path: String): String = delegate(path).permissions(path)

    override fun listFiles(path: String): List<FileEntry> = delegate(path).listFiles(path)

    override fun listFilesRecursive(path: String, maxDepth: Int): List<String> =
        delegate(path).listFilesRecursive(path, maxDepth)

    override fun readBytes(path: String): ByteArray = delegate(path).readBytes(path)

    override fun readBytes(path: String, maxBytes: Long): ByteArray = delegate(path).readBytes(path, maxBytes)

    override fun resolvePath(path: String, followFinalLink: Boolean): String =
        delegate(path).resolvePath(path, followFinalLink)

    override fun writeBytes(path: String, bytes: ByteArray, overwrite: Boolean) =
        delegate(path).writeBytes(path, bytes, overwrite)

    override fun writeStream(path: String, input: InputStream, overwrite: Boolean): Long =
        delegate(path).writeStream(path, input, overwrite)

    override fun copyToLocal(path: String): File = delegate(path).copyToLocal(path)

    override fun delete(path: String) = delegate(path).delete(path)

    override fun deleteRecursively(path: String) = delegate(path).deleteRecursively(path)

    override fun rename(path: String, newPath: String) = delegate(path, newPath).rename(path, newPath)

    override fun copy(path: String, newPath: String, overwrite: Boolean) = delegate(path, newPath).copy(path, newPath, overwrite)

    override fun move(path: String, newPath: String, overwrite: Boolean) = delegate(path, newPath).move(path, newPath, overwrite)

    override fun mkdirs(path: String) = delegate(path).mkdirs(path)

    override fun parentPath(path: String): String? = delegate(path).parentPath(path)

    override fun toDisplayPath(path: String): String = delegate(path).toDisplayPath(path)
}
