package com.aharou.feature.agent.domain.prompt

import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.domain.container.ActiveRemoteConnectionResolver
import com.aharou.feature.agent.domain.container.ContainerProfile
import com.aharou.feature.agent.domain.container.ContainerProfileResolver
import com.aharou.feature.agent.domain.container.RemoteSshConnection
import com.aharou.feature.agent.domain.rule.RuleFiles
import com.aharou.feature.workspace.domain.FileAccessProvider
import com.aharou.feature.workspace.domain.RemoteSftpFileAccess
import com.aharou.feature.workspace.domain.WorkspacePathMapper
import com.aharou.feature.workspace.domain.isValidFileEntryName
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking

class RemoteProjectRules @Inject constructor(
    private val profileResolver: ContainerProfileResolver,
    private val connectionResolver: ActiveRemoteConnectionResolver,
    private val connection: RemoteSshConnection,
    // 规则探测必须看到读取错误；SafeFileAccessProvider 会把失败吞成「不存在」。
    private val fileAccess: RemoteSftpFileAccess,
) {
    internal fun render(projectRoot: String, profile: ContainerProfile, global: RuleBudget.Layer): String? {
        try {
            if (projectRoot.isBlank() || !connection.isConnected()) return null
            val snapshot = connection.fileAccessSnapshot ?: return null
            // 即便重连回同一个服务器，旧的绑定也不能用于这一轮。
            fun stillBound() = profileResolver.forWorkspace(projectRoot) == profile &&
                connection.isConnected() && connection.config == snapshot.config &&
                connection.fileAccessSnapshot === snapshot
            fun matchesProfile() = runBlocking { connectionResolver.configForProfile(profile.id) } == snapshot.config &&
                stillBound()

            if (!matchesProfile()) return null
            val access = fileAccess.forWorkspace(projectRoot)
            if (!stillBound()) return null
            val root = WorkspacePathMapper.CONTAINER_ROOT
            val main = RuleFiles.mainNames.firstOrNull { stillBound() && access.isFile("$root/$it") }
            val dir = "$root/${RuleFiles.FRAGMENT_DIR}"
            val fragments = if (stillBound() && access.isDirectory(dir)) {
                access.listFiles(dir).asSequence()
                    .filter { !it.isDirectory && it.name.endsWith(".md") && isValidFileEntryName(it.name) }
                    .sortedBy { it.name }
                    .map { access.input(dir, it.name, ::stillBound) }
                    .toList()
            } else emptyList()
            val project = RuleBudget.renderProject(global, main?.let { access.input(root, it, ::stillBound) }, fragments)
            return project.text?.takeIf { !project.readFailed && matchesProfile() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            FileLogger.w("SystemPromptProvider", "读取远程项目规则失败: ${e.javaClass.simpleName}")
            return null
        }
    }

    private fun FileAccessProvider.input(dir: String, name: String, stillBound: () -> Boolean) = RuleBudget.Input(name) {
        check(stillBound())
        val lines = readLines("$dir/$name")
        buildString {
            var first = true
            for (line in lines) {
                if (!first) append('\n')
                first = false
                append(line, 0, minOf(line.length, RuleBudget.FILE_READ_CHARS - length))
                if (length >= RuleBudget.FILE_READ_CHARS) break
            }
        }
    }
}
