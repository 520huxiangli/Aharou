package com.aharou.feature.plugin.domain

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** TextMate 语法贡献：`scopeName` + 包内 grammar JSON + 匹配的文件扩展名与文件名。 */
data class PluginLanguageRef(
    val id: String,
    val name: LocalizedText,
    val scopeName: String,
    val grammar: String,
    val extensions: List<String>,
    val filenames: List<String>
)

/** 补全词表贡献：包内 JSON 词表，按扩展名 / 文件名匹配，不绑定 grammar。 */
data class PluginCompletionRef(
    val id: String,
    val file: String,
    val extensions: List<String>,
    val filenames: List<String>
)

/**
 * 声明式语言服务器贡献：不需要插件 runtime，命令只接受容器 PATH 中的可执行名与
 * 不含路径分隔符的参数，避免借清单启动包内文件。
 */
data class PluginLanguageServerRef(
    val id: String,
    val languageId: String,
    val extensions: List<String>,
    val filenames: List<String>,
    val program: String,
    val args: List<String>
)

/**
 * `contributes.languages` / `contributes.completions` / `contributes.languageServers` 的读取。
 *
 * 与其它贡献一致：未知字段只记诊断不阻断；结构性错误（缺必填项、类型不对）才不产出该贡献。
 */
internal class PluginLanguageContributionReader(
    private val localId: Regex,
    private val onError: (PluginErrorCode, String) -> Unit,
    private val parseLocalized: (JsonElement, String, Int) -> LocalizedText?
) {
    private fun invalid(path: String) = onError(PluginErrorCode.FIELD_INVALID, path)

    private fun JsonElement.stringOrNull(): String? =
        (this as? JsonPrimitive)?.takeIf { it.isString }?.content

    fun readLanguages(raw: JsonElement?, path: String): List<PluginLanguageRef>? {
        if (raw == null) return emptyList()
        val array = raw as? JsonArray ?: return null.also { invalid(path) }
        if (array.size > MAX_LANGUAGES) return null.also { invalid(path) }
        val result = mutableListOf<PluginLanguageRef>()
        var ok = true
        array.forEachIndexed { index, element ->
            val itemPath = "$path[$index]"
            val item = element as? JsonObject
            if (item == null) {
                invalid(itemPath)
                ok = false
                return@forEachIndexed
            }
            item.keys.filter { it !in LANGUAGE_KEYS }.forEach {
                onError(PluginErrorCode.UNSUPPORTED_FIELD, "$itemPath.$it")
            }
            val id = item["id"]?.stringOrNull()?.takeIf { localId.matches(it) }
            val name = item["name"]?.let { parseLocalized(it, "$itemPath.name", MAX_NAME) }
            val scopeName = item["scopeName"]?.stringOrNull()?.trim()?.takeIf { SCOPE_NAME.matches(it) }
            val grammar = item["grammar"]?.stringOrNull()?.trim()
                ?.takeIf { isSafeRelativePath(it) && it.endsWith(".json", ignoreCase = true) }
            val extensions = readLanguageList(item["extensions"], "$itemPath.extensions", EXTENSION, lowercase = true)
            val filenames = readLanguageList(item["filenames"], "$itemPath.filenames", FILENAME, lowercase = false)
            if (id == null) { invalid("$itemPath.id"); ok = false }
            if (name == null) { invalid("$itemPath.name"); ok = false }
            if (scopeName == null) { invalid("$itemPath.scopeName"); ok = false }
            if (grammar == null) { invalid("$itemPath.grammar"); ok = false }
            if (extensions == null || filenames == null) {
                ok = false
            } else if (extensions.isEmpty() && filenames.isEmpty()) {
                invalid(itemPath)
                ok = false
            }
            if (id != null && name != null && scopeName != null && grammar != null &&
                extensions != null && filenames != null && (extensions.isNotEmpty() || filenames.isNotEmpty())
            ) {
                result += PluginLanguageRef(id, name, scopeName, grammar, extensions, filenames)
            }
        }
        return if (ok) result else null
    }

    fun readCompletions(raw: JsonElement?, path: String): List<PluginCompletionRef>? {
        if (raw == null) return emptyList()
        val array = raw as? JsonArray ?: return null.also { invalid(path) }
        if (array.size > MAX_COMPLETIONS) return null.also { invalid(path) }
        val result = mutableListOf<PluginCompletionRef>()
        var ok = true
        array.forEachIndexed { index, element ->
            val itemPath = "$path[$index]"
            val item = element as? JsonObject
            if (item == null) {
                invalid(itemPath)
                ok = false
                return@forEachIndexed
            }
            item.keys.filter { it !in COMPLETION_KEYS }.forEach {
                onError(PluginErrorCode.UNSUPPORTED_FIELD, "$itemPath.$it")
            }
            val id = item["id"]?.stringOrNull()?.takeIf { localId.matches(it) }
            val file = item["file"]?.stringOrNull()?.trim()
                ?.takeIf { isSafeRelativePath(it) && it.endsWith(".json", ignoreCase = true) }
            val extensions = readLanguageList(item["extensions"], "$itemPath.extensions", EXTENSION, lowercase = true)
            val filenames = readLanguageList(item["filenames"], "$itemPath.filenames", FILENAME, lowercase = false)
            if (id == null) { invalid("$itemPath.id"); ok = false }
            if (file == null) { invalid("$itemPath.file"); ok = false }
            if (extensions == null || filenames == null) {
                ok = false
            } else if (extensions.isEmpty() && filenames.isEmpty()) {
                invalid(itemPath)
                ok = false
            }
            if (id != null && file != null && extensions != null && filenames != null &&
                (extensions.isNotEmpty() || filenames.isNotEmpty())
            ) {
                result += PluginCompletionRef(id, file, extensions, filenames)
            }
        }
        return if (ok) result else null
    }

    fun readLanguageServers(raw: JsonElement?, path: String): List<PluginLanguageServerRef>? {
        if (raw == null) return emptyList()
        val array = raw as? JsonArray ?: return null.also { invalid(path) }
        if (array.size > MAX_LANGUAGE_SERVERS) return null.also { invalid(path) }
        val result = mutableListOf<PluginLanguageServerRef>()
        var ok = true
        array.forEachIndexed { index, element ->
            val itemPath = "$path[$index]"
            val item = element as? JsonObject
            if (item == null) {
                invalid(itemPath)
                ok = false
                return@forEachIndexed
            }
            item.keys.filter { it !in LANGUAGE_SERVER_KEYS }.forEach {
                onError(PluginErrorCode.UNSUPPORTED_FIELD, "$itemPath.$it")
            }
            val id = item["id"]?.stringOrNull()?.takeIf { localId.matches(it) }
            val languageId = item["languageId"]?.stringOrNull()?.trim()?.takeIf { LANGUAGE_ID.matches(it) }
            val program = item["program"]?.stringOrNull()?.trim()?.takeIf { EXECUTABLE.matches(it) }
            val extensions = readLanguageList(item["extensions"], "$itemPath.extensions", EXTENSION, lowercase = true)
            val filenames = readLanguageList(item["filenames"], "$itemPath.filenames", FILENAME, lowercase = false)
            val args = readArgs(item["args"], "$itemPath.args")
            if (id == null) { invalid("$itemPath.id"); ok = false }
            if (languageId == null) { invalid("$itemPath.languageId"); ok = false }
            if (program == null) { invalid("$itemPath.program"); ok = false }
            if (args == null) ok = false
            if (extensions == null || filenames == null) {
                ok = false
            } else if (extensions.isEmpty() && filenames.isEmpty()) {
                invalid(itemPath)
                ok = false
            }
            if (id != null && languageId != null && program != null && args != null &&
                extensions != null && filenames != null && (extensions.isNotEmpty() || filenames.isNotEmpty())
            ) {
                result += PluginLanguageServerRef(id, languageId, extensions, filenames, program, args)
            }
        }
        return if (ok) result else null
    }

    private fun readLanguageList(
        raw: JsonElement?,
        path: String,
        pattern: Regex,
        lowercase: Boolean
    ): List<String>? {
        if (raw == null) return emptyList()
        val array = raw as? JsonArray ?: return null.also { invalid(path) }
        if (array.size > MAX_LANGUAGE_ITEMS) return null.also { invalid(path) }
        val result = mutableListOf<String>()
        var ok = true
        array.forEachIndexed { index, element ->
            val text = element.stringOrNull()?.trim()?.let { if (lowercase) it.lowercase() else it }
            if (text == null || !pattern.matches(text)) {
                invalid("$path[$index]")
                ok = false
            } else if (text !in result) {
                result += text
            }
        }
        return if (ok) result else null
    }

    /** 参数只允许普通命令行片段：不能带路径分隔符，避免借清单引用包内文件。 */
    private fun readArgs(raw: JsonElement?, path: String): List<String>? {
        if (raw == null) return emptyList()
        val array = raw as? JsonArray ?: return null.also { invalid(path) }
        if (array.size > MAX_LANGUAGE_ARGS) return null.also { invalid(path) }
        val result = mutableListOf<String>()
        var ok = true
        array.forEachIndexed { index, element ->
            val text = element.stringOrNull()?.trim()
            if (text == null || text.isEmpty() || text.length > MAX_ARG_CHARS ||
                text.contains('/') || text.contains('\\')
            ) {
                invalid("$path[$index]")
                ok = false
            } else {
                result += text
            }
        }
        return if (ok) result else null
    }

    private fun isSafeRelativePath(path: String): Boolean {
        if (path.isBlank() || path.length > MAX_PATH_LENGTH) return false
        if (path.startsWith("/") || path.startsWith("\\")) return false
        if (path.contains("..")) return false
        return path.split('/', '\\').none { it.isEmpty() || it == "." }
    }

    private companion object {
        const val MAX_LANGUAGES = 32
        const val MAX_COMPLETIONS = 64
        const val MAX_LANGUAGE_SERVERS = 32
        const val MAX_LANGUAGE_ITEMS = 64
        const val MAX_LANGUAGE_ARGS = 16
        const val MAX_ARG_CHARS = 200
        const val MAX_PATH_LENGTH = 200
        const val MAX_NAME = 80

        val LANGUAGE_KEYS = setOf("id", "name", "scopeName", "grammar", "extensions", "filenames")
        val COMPLETION_KEYS = setOf("id", "file", "extensions", "filenames")
        val LANGUAGE_SERVER_KEYS = setOf("id", "languageId", "program", "args", "extensions", "filenames")

        val SCOPE_NAME = Regex("^[A-Za-z0-9][A-Za-z0-9_.+-]{0,127}$")
        val EXTENSION = Regex("^[a-z0-9][a-z0-9+_.-]{0,31}$")
        val FILENAME = Regex("^[A-Za-z0-9._-]{1,64}$")
        val LANGUAGE_ID = Regex("^[a-z][a-z0-9-]{0,31}$")
        val EXECUTABLE = Regex("^[A-Za-z0-9._-]{1,64}$")
    }
}
