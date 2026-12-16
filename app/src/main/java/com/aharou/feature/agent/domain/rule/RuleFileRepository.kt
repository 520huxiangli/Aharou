package com.aharou.feature.agent.domain.rule

import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.domain.container.ContainerInstaller
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 规则文件（AGENTS.md）的读写。
 *
 * 解析口径必须与注入侧（SystemPromptProvider 的 ProjectRuleSource）一致：全局取 `~/.aharou`、
 * 项目取工作区根目录，各自独立判断 `AGENTS.md` → `CLAUDE.md` → `rules.md`，再加上同目录
 * `rules.d` 目录里的 .md 片段。两边分开写的话，用户在设置页看到的和实际注入给模型的会是两份不同的内容。
 */
@Singleton
class RuleFileRepository @Inject constructor(
    private val containerInstaller: ContainerInstaller,
    private val ruleCurator: RuleCurator,
) {

    private val queue = RuleCurateQueue(CoroutineScope(SupervisorJob() + Dispatchers.IO)) { dir ->
        try {
            ruleCurator.curate(dir)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            FileLogger.w(TAG, "规则整理失败：$dir", e)
        }
    }

    /**
     * [fileName] 是当前生效那一份的文件名（可能是回退的 CLAUDE.md / rules.md），[exists] 为 false 时内容为空；
     * [fragments] 是 `rules.d/` 下的片段文件名（按注入顺序）；
     * [displayPath] 是给人看的简写路径（`~/.aharou/...` / `~/workspace/...`），与注入侧的标注一致。
     */
    data class RuleDocument(
        val path: String,
        val fileName: String,
        val content: String,
        val exists: Boolean,
        val fragments: List<String> = emptyList(),
        val displayPath: String = path
    )

    fun readGlobal(): RuleDocument = read(containerInstaller.aharouDir, GLOBAL_LABEL)

    fun readProject(workspacePath: String): RuleDocument? =
        workspacePath.takeIf { it.isNotBlank() }?.let { read(File(it), PROJECT_LABEL) }

    fun saveGlobal(content: String): RuleDocument = save(containerInstaller.aharouDir, GLOBAL_LABEL, content)

    /** 调用方需保证 [workspacePath] 非空（界面侧没有工作区时不让编辑）。 */
    fun saveProject(workspacePath: String, content: String): RuleDocument =
        save(File(workspacePath), PROJECT_LABEL, content)

    /** 全局规则目录（`~/.aharou`），片段目录 `rules.d` 就在它下面。 */
    fun globalDir(): File = containerInstaller.aharouDir

    fun projectDir(workspacePath: String): File? =
        workspacePath.takeIf { it.isNotBlank() }?.let { File(it) }

    fun readFragment(dir: File, name: String): String? = synchronized(RuleFiles) {
        runCatching { fragment(dir, name).readText() }.getOrNull()
    }

    fun saveFragment(dir: File, name: String, content: String, previousName: String? = name) {
        require(isValidFragmentName(name))
        queue.mutate(dir, reschedule = true) {
            RuleFiles.save(fragment(dir, name), content, previousName?.let { fragment(dir, it) })
        }
    }

    fun deleteFragment(dir: File, name: String): Boolean = queue.mutate(dir, reschedule = false) {
        fragment(dir, name).delete()
    }

    /** 删掉当前生效的主规则文件（AGENTS.md / CLAUDE.md / rules.md 中实际在用的那份）。 */
    fun deleteRuleFile(dir: File): Boolean = queue.mutate(dir, reschedule = false) {
        RuleFiles.activeFile(dir)?.delete() ?: false
    }

    fun isValidFragmentName(name: String): Boolean = RuleFiles.fragmentPattern.matches(name)

    private fun fragment(dir: File, name: String): File {
        require(name == File(name).name && name.endsWith(".md"))
        return File(File(dir, RuleFiles.FRAGMENT_DIR), name)
    }

    /** 写回当前生效的那一份；目录里一份都没有时新建 AGENTS.md（它的优先级最高）。 */
    private fun save(dir: File, label: String, content: String): RuleDocument = queue.mutate(dir, reschedule = true) {
        val target = RuleFiles.activeFile(dir) ?: File(dir, RuleFiles.DEFAULT_MAIN)
        val fragments = RuleFiles.fragments(dir).map { it.name }
        RuleFiles.save(target, content)
        RuleDocument(
            path = target.absolutePath,
            fileName = target.name,
            content = content,
            exists = true,
            fragments = fragments,
            displayPath = "$label/${target.name}"
        )
    }

    fun scheduleCurate(dir: File) = queue.mutate(dir, reschedule = true) { Unit }

    private fun read(dir: File, label: String): RuleDocument = synchronized(RuleFiles) {
        val active = RuleFiles.activeFile(dir)
        val target = active ?: File(dir, RuleFiles.DEFAULT_MAIN)
        RuleDocument(
            path = target.absolutePath,
            fileName = target.name,
            content = active?.readText().orEmpty(),
            exists = active != null,
            fragments = RuleFiles.fragments(dir).map { it.name },
            displayPath = "$label/${target.name}"
        )
    }

    private companion object {
        const val TAG = "RuleFileRepository"

        /** 与注入侧标注的目录写法保持一致，避开展开成三行的绝对路径。 */
        const val GLOBAL_LABEL = "~/.aharou"
        const val PROJECT_LABEL = "~/workspace"
    }
}

internal class RuleCurateQueue(
    private val scope: CoroutineScope,
    private val curate: suspend (File) -> Unit,
) {
    private val jobs = mutableMapOf<File, Job>()

    fun <T> mutate(dir: File, reschedule: Boolean, action: () -> T): T = synchronized(RuleFiles) {
        val key = dir.canonicalFile
        jobs.remove(key)?.cancel()
        val result = action()
        if (reschedule) {
            val job = scope.launch(start = CoroutineStart.LAZY) {
                delay(DEBOUNCE_MS)
                curate(key)
            }
            jobs[key] = job
            // 取消只发出信号，旧请求可能在新任务登记后才返回。
            job.invokeOnCompletion {
                synchronized(RuleFiles) {
                    if (jobs[key] === job) jobs.remove(key)
                }
            }
            job.start()
        }
        result
    }

    private companion object {
        const val DEBOUNCE_MS = 30_000L
    }
}
