package com.aharou.feature.agent.domain.prompt

import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.domain.rule.RuleFiles
import java.io.File
import kotlinx.coroutines.CancellationException

/**
 * 项目规则注入的字符预算与截断策略。
 *
 * 原来全局与工作区两层各封 32k，合计能到 64k，一份超长 `AGENTS.md` 就能把系统提示挤爆；
 * 截断又是 `take(n)` 硬切字符，常把围栏代码块和 Markdown 表格切一半，模型拿到的是坏掉的规则。
 * 改成「两层合计封顶 + 按行截断」后抽到这里：`SystemPromptProvider` 有 1000 行门禁，塞进去会超。
 */
internal object RuleBudget {

    /** 全局 + 工作区两层的合计上限（字符）。 */
    const val TOTAL_CHARS = 48_000

    /**
     * 单层预留份额：全局再长也吃不掉工作区那一份。
     * 工作区规则更具体（数据红线、禁改路径通常写在这里），不能被一份超长全局规则挤成空段。
     */
    const val LAYER_CHARS = TOTAL_CHARS / 2

    /** 单文件读取硬上限：远高于合计预算，保证可见的截断始终走按行逻辑，而不是读的时候就切断。 */
    const val FILE_READ_CHARS = TOTAL_CHARS * 2

    data class Source(val main: File?, val fragments: List<File>) {
        val isEmpty get() = main == null && fragments.isEmpty()
    }

    data class Layer(
        val text: String?,
        val budget: Int,
        val bodyChars: Int,
        val partial: Boolean,
        val readFailed: Boolean,
    )

    data class Rendered(val global: Layer, val project: Layer)

    fun resolve(dir: File?): Source {
        if (dir == null) return Source(null, emptyList())
        val main = RuleFiles.mainNames.asSequence().map { File(dir, it) }.firstOrNull { it.isFile && it.canRead() }
        val fragments = File(dir, RuleFiles.FRAGMENT_DIR).listFiles { file -> file.isFile && file.name.endsWith(".md") }
            ?.sortedBy { it.name }.orEmpty()
        return Source(main, fragments)
    }

    class Input(val name: String, val readPrefix: () -> String)

    private fun local(file: File) = Input(file.name) {
        file.reader().use { reader ->
            val buffer = CharArray(DEFAULT_BUFFER_SIZE)
            buildString {
                while (length < FILE_READ_CHARS) {
                    val count = reader.read(buffer, 0, minOf(buffer.size, FILE_READ_CHARS - length))
                    if (count <= 0) break
                    append(buffer, 0, count)
                }
            }
        }
    }

    fun render(global: Source, project: Source): Rendered {
        val first = renderGlobal(global)
        return Rendered(first, renderProject(first, project.main?.let(::local), project.fragments.map(::local)))
    }

    fun renderGlobal(global: Source): Layer =
        renderLayer("~/.aharou", global.main?.let(::local), global.fragments.map(::local), LAYER_CHARS)

    // 工作区扣掉的是整段全局渲染长度，包括标题、补齐的围栏和截断说明，并非原稿长度。
    fun renderProject(global: Layer, main: Input?, fragments: List<Input>): Layer =
        renderLayer("~/workspace", main, fragments, TOTAL_CHARS - (global.text?.length ?: 0))

    private fun renderLayer(dirLabel: String, main: Input?, fragments: List<Input>, budget: Int): Layer {
        var partial = false
        var readFailed = false
        fun read(file: Input): String? = try {
            val prefix = file.readPrefix()
            if (prefix.length >= FILE_READ_CHARS) partial = true
            prefix.take(FILE_READ_CHARS).trim()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            readFailed = true
            FileLogger.w("SystemPromptProvider", "读取规则失败 $dirLabel/${file.name}: ${e.javaClass.simpleName}")
            null
        }
        val body = buildString {
            main?.let { read(it)?.let { text -> append(text) } }
            for (file in fragments) {
                if (length > budget) {
                    partial = true
                    break
                }
                val text = read(file) ?: continue
                if (isNotEmpty()) append("\n\n")
                append(text)
            }
        }
        if (body.isBlank()) return Layer(null, budget, 0, partial, readFailed)
        val label = when {
            main != null && fragments.isNotEmpty() -> "$dirLabel/${main.name} + ${fragments.size} 个片段"
            main != null -> "$dirLabel/${main.name}"
            else -> "$dirLabel/${RuleFiles.FRAGMENT_DIR}"
        }
        val text = "项目规则 (来自 $label，务必遵守):\n${truncateByLines(body, budget)}"
        return Layer(text, budget, body.length, partial, readFailed)
    }

    /**
     * 按行累计到 [limit] 字符，超限时补一句截断说明。
     *
     * 不用 `take(limit)`：那会切在任意字符上，把代码块、Markdown 表格、多字节字符切一半。
     * 但单行就超预算（压缩成一行的 AGENTS.md、一整个超长段落）时按行累计一个字都留不下，
     * 整份规则会退化成只剩一句说明，那比按字符截断更糟——此时退回 `take(limit)`。
     */
    fun truncateByLines(text: String, limit: Int): String {
        if (text.length <= limit) return text
        val sb = StringBuilder(limit.coerceAtLeast(0) + 64)
        var fenceOpen = false
        for (line in text.lineSequence()) {
            if (sb.length + line.length + 1 > limit) break
            if (line.trimStart().startsWith("```")) fenceOpen = !fenceOpen
            if (sb.isNotEmpty()) sb.append('\n')
            sb.append(line)
        }
        val kept = sb.length
        if (kept == 0) return text.take(limit)
        // 截断落在围栏代码块内时补一个收尾围栏：否则后面注入的段落会被模型当成代码前文
        if (fenceOpen) sb.append("\n```")
        sb.append("\n…（规则过长，已截断，仅保留前 ").append(kept).append(" 字符；完整内容请用文件工具读取）")
        return sb.toString()
    }
}
