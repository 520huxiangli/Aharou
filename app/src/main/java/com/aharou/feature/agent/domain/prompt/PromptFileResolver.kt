package com.aharou.feature.agent.domain.prompt

import android.content.Context
import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.domain.container.ContainerInstaller
import com.aharou.feature.workspace.domain.ProjectAharouRoot
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 单个提示词片段的文件解析器，供 [SystemPromptProvider] 与无循环依赖需求的其它组件
 * （如记忆整理器）共用：
 *
 * - 名字是顶层 `<NN>-*.md`：先按数字身份在 `prompts.custom/` 顶层找覆盖（尾部名称可自由改），
 * - 其余名字（含 `agent/` 子目录）：按精确同名在 `prompts.custom/<name>` 找覆盖；
 * - 再落到 `prompts/<name>`（本地默认副本），最后 assets（内置兜底）。
 *
 * 本地副本由 [ContainerInstaller.extractPrompts] 在启动时全量释放，App 升级后随之更新。
 */
@Singleton
class PromptFileResolver @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val containerInstaller: ContainerInstaller,
    private val projectAharouRoot: ProjectAharouRoot,
) {
    private val customDir: File
        get() = File(containerInstaller.aharouDir, "prompts.custom")

    private fun projectDir(root: String?): File? = root?.takeIf { it.isNotBlank() }
        ?.let { File(projectAharouRoot.forPath(it), "prompts.custom") }

    fun resolve(name: String, projectRoot: String? = null): String =
        if (isDisabled(name, projectRoot)) "" else resolveRaw(name, projectRoot).second

    fun isDisabled(name: String, projectRoot: String? = null): Boolean =
        listOfNotNull(projectDir(projectRoot), customDir).any {
            PromptFragmentResolver.namedDisabledMarker(it, name).isFile
        }

    // 来源必须与成功读到的那份正文绑定，不能按文件是否存在另猜一遍。
    fun resolveRaw(name: String, projectRoot: String? = null): Pair<PromptFragmentSource, String> {
        val number = PromptFragmentResolver.parseNumber(name)
        fun custom(dir: File, source: PromptFragmentSource): Pair<PromptFragmentSource, String>? {
            val file = if (number == null) File(dir, name)
                else PromptFragmentResolver.numberedFragments(dir).firstOrNull { it.first == number }?.second
            return readFileOrNull(file)?.let { source to it }
        }
        projectDir(projectRoot)?.let { custom(it, PromptFragmentSource.PROJECT) }?.let { return it }
        custom(customDir, PromptFragmentSource.GLOBAL)?.let { return it }
        readFileOrNull(File(File(containerInstaller.aharouDir, "prompts"), name))?.let {
            return PromptFragmentSource.LOCAL to it
        }
        return PromptFragmentSource.BUILTIN to context.assets.open("prompts/$name").bufferedReader().use { it.readText() }
    }

    private fun readFileOrNull(file: File?): String? {
        if (file == null || !file.isFile) return null
        return try {
            file.bufferedReader().use { it.readText() }
        } catch (e: Exception) {
            FileLogger.w(TAG, "读取提示词失败 ${file.name}: ${e.message}", e)
            null
        }
    }

    private companion object {
        const val TAG = "PromptFileResolver"
    }
}
