package com.aharou.feature.editor.domain

import android.os.Bundle
import com.aharou.core.util.FileLogger
import com.aharou.feature.plugin.domain.PluginCompletionRef
import io.github.rosemoe.sora.lang.Language
import io.github.rosemoe.sora.lang.analysis.AnalyzeManager
import io.github.rosemoe.sora.lang.completion.CompletionHelper
import io.github.rosemoe.sora.lang.completion.CompletionItem
import io.github.rosemoe.sora.lang.completion.CompletionPublisher
import io.github.rosemoe.sora.lang.completion.SimpleCompletionItem
import io.github.rosemoe.sora.lang.format.Formatter
import io.github.rosemoe.sora.text.CharPosition
import io.github.rosemoe.sora.text.ContentReference
import io.github.rosemoe.sora.widget.SymbolPairMatch
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive

/**
 * 插件 `contributes.completions` 的词表：按当前打开文件的扩展名 / 文件名匹配，
 * 命中时把词表里的候选交给编辑器的补全窗口。
 *
 * 词表按需读取、带 mtime 缓存，不随插件加载常驻内存。
 */
object PluginCompletionStore {

    private const val TAG = "PluginCompletion"

    /** 单次补全最多给出的候选数，避免大词表把弹窗撑爆。 */
    private const val MAX_ITEMS = 50

    data class Entry(
        val pluginId: String,
        val file: File,
        val extensions: List<String>,
        val filenames: List<String>
    )

    private data class CachedWords(val modifiedAt: Long, val words: List<String>)

    private val entries = CopyOnWriteArrayList<Entry>()
    private val cache = ConcurrentHashMap<String, CachedWords>()

    /** 插件启停/更新时整体替换；插件禁用后它的词表立刻不再参与匹配。 */
    fun setSources(sources: Map<String, List<Entry>>) {
        entries.clear()
        sources.forEach { (pluginId, list) ->
            list.forEach { entry -> entries += entry.copy(pluginId = pluginId) }
        }
        cache.clear()
    }

    /** 由 EditorLspManager 按插件安装目录构造条目。 */
    fun source(pluginId: String, installDir: File, completions: List<PluginCompletionRef>): List<Entry> {
        val root = runCatching { installDir.canonicalFile.toPath() }.getOrNull() ?: return emptyList()
        return completions.mapNotNull { ref ->
            val file = File(installDir, ref.file)
            val inside = runCatching { file.canonicalFile.toPath().startsWith(root) }.getOrDefault(false)
            if (!inside || !file.isFile) return@mapNotNull null
            Entry(
                pluginId = pluginId,
                file = file,
                extensions = ref.extensions,
                filenames = ref.filenames
            )
        }
    }

    fun matches(path: String): Boolean = entries.any { it.matches(path) }

    fun itemsFor(path: String, prefix: String): List<CompletionItem> {
        val matched = entries.filter { it.matches(path) }
        if (matched.isEmpty()) return emptyList()
        val result = LinkedHashMap<String, CompletionItem>()
        for (entry in matched) {
            for (word in wordsOf(entry)) {
                if (result.size >= MAX_ITEMS) break
                if (word.length <= prefix.length) continue
                if (!word.startsWith(prefix, ignoreCase = true)) continue
                result.putIfAbsent(word, SimpleCompletionItem(word, null as CharSequence?, prefix.length, word))
            }
        }
        return result.values.toList()
    }

    private fun wordsOf(entry: Entry): List<String> {
        val modified = entry.file.lastModified()
        cache[entry.file.absolutePath]?.let { if (it.modifiedAt == modified) return it.words }
        val words = runCatching { parseWords(entry.file.readText(Charsets.UTF_8)) }
            .onFailure { FileLogger.w(TAG, "读取补全词表失败: ${entry.file.absolutePath}", it) }
            .getOrDefault(emptyList())
        cache[entry.file.absolutePath] = CachedWords(modified, words)
        return words
    }

    /**
     * 词表格式宽进：顶层数组、`{"words": [...]}`、`{"items": [...]}` 都接受，
     * 元素可以是字符串，也可以是带 `label` / `value` / `commit` 字段的对象。
     */
    private fun parseWords(text: String): List<String> {
        val root = Json.parseToJsonElement(text)
        val array = when (root) {
            is JsonArray -> root
            is JsonObject -> root["words"]?.jsonArray ?: root["items"]?.jsonArray ?: JsonArray(emptyList())
            else -> JsonArray(emptyList())
        }
        return array.mapNotNull { element ->
            when (element) {
                is JsonPrimitive -> element.contentOrNullValue()
                is JsonObject -> (element["label"] ?: element["value"] ?: element["commit"])
                    ?.jsonPrimitive?.contentOrNullValue()
                else -> null
            }
        }
    }

    private fun JsonPrimitive.contentOrNullValue(): String? =
        if (isString) content.trim().takeIf { it.isNotEmpty() } else null

    private fun Entry.matches(path: String): Boolean {
        val fileName = path.substringAfterLast('/')
        if (filenames.any { it == fileName }) return true
        val extension = fileName.substringAfterLast('.', "").lowercase()
        return extension.isNotEmpty() && extension in extensions
    }
}

/**
 * 在 TextMate 语言外再挂一层补全：先给出插件词表候选，再交给原语言自己的补全逻辑。
 * 其余能力（分析、缩进、符号配对、格式化）全部委托给 [base]，行为与未包装时一致。
 */
class PluginCompletionLanguage(
    private val base: Language,
    private val path: String
) : Language {

    private companion object {
        const val TAG = "PluginCompletion"
    }

    override fun getAnalyzeManager(): AnalyzeManager = base.analyzeManager

    override fun getInterruptionLevel(): Int = base.interruptionLevel

    override fun requireAutoComplete(
        content: ContentReference,
        position: CharPosition,
        publisher: CompletionPublisher,
        extraArguments: Bundle
    ) {
        runCatching {
            val prefix = CompletionHelper.computePrefix(content, position) { ch ->
                Character.isLetterOrDigit(ch) || ch == '_' || ch == '-'
            }
            PluginCompletionStore.itemsFor(path, prefix).forEach { publisher.addItem(it) }
        }.onFailure { FileLogger.w(TAG, "插件补全失败: $path", it) }
        base.requireAutoComplete(content, position, publisher, extraArguments)
    }

    override fun getIndentAdvance(content: ContentReference, line: Int, column: Int): Int =
        base.getIndentAdvance(content, line, column)

    override fun useTab(): Boolean = base.useTab()

    override fun getFormatter(): Formatter = base.formatter

    override fun getSymbolPairs(): SymbolPairMatch = base.symbolPairs

    override fun getNewlineHandlers() = base.newlineHandlers

    override fun destroy() = base.destroy()
}
