package com.aharou.feature.editor.domain

import android.content.Context
import com.aharou.core.util.FileLogger
import com.aharou.feature.plugin.domain.PluginLanguageRef
import io.github.rosemoe.sora.lang.analysis.AsyncIncrementalAnalyzeManager
import io.github.rosemoe.sora.langs.textmate.registry.FileProviderRegistry
import io.github.rosemoe.sora.langs.textmate.registry.GrammarRegistry
import io.github.rosemoe.sora.langs.textmate.registry.ThemeRegistry
import io.github.rosemoe.sora.langs.textmate.registry.model.DefaultGrammarDefinition
import io.github.rosemoe.sora.langs.textmate.registry.model.ThemeModel
import io.github.rosemoe.sora.langs.textmate.registry.provider.AssetsFileResolver
import java.io.File
import org.eclipse.tm4e.core.registry.IGrammarSource
import org.eclipse.tm4e.core.registry.IThemeSource

/**
 * TextMate 语法与主题的一次性初始化。
 *
 * 语法包体积近 1 MB，[GrammarRegistry.loadGrammars] 会全量解析，必须在 IO 线程调用，
 * 不能放 Application.onCreate 或主线程，否则拖慢冷启动 / 卡首帧。
 */
object TextMateSetup {

    private const val TAG = "TextMateSetup"

    const val THEME_DARK = "dark_plus"
    const val THEME_LIGHT = "light_plus"

    /** 插件声明的扩展名（或 `file:文件名`）→ scopeName。 */
    private val pluginScopes = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** 插件 id → 它占用的键，禁用时按插件回收。 */
    private val pluginScopeOwners = java.util.concurrent.ConcurrentHashMap<String, MutableSet<String>>()

    /** 已解析过的 grammar scope：sora 的注册表没有单条卸载，重复加载只会白白解析。 */
    private val loadedGrammarScopes = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /**
     * 注册插件包内的 TextMate 语法：解析 `scopeName` 对应的 grammar JSON，
     * 并把扩展名 / 文件名映射到它。文件必须落在插件安装目录内。
     */
    fun registerPluginLanguages(pluginId: String, installDir: File, languages: List<PluginLanguageRef>) {
        val root = runCatching { installDir.canonicalFile.toPath() }.getOrNull() ?: return
        val owned = pluginScopeOwners.getOrPut(pluginId) { java.util.concurrent.ConcurrentHashMap.newKeySet() }
        languages.forEach { language ->
            val file = File(installDir, language.grammar)
            val inside = runCatching { file.canonicalFile.toPath().startsWith(root) }.getOrDefault(false)
            if (inside && file.isFile && loadedGrammarScopes.add(language.scopeName)) {
                runCatching {
                    val source = IGrammarSource.fromInputStream(file.inputStream().buffered(), language.grammar, null)
                    GrammarRegistry.getInstance().loadGrammar(
                        DefaultGrammarDefinition.withGrammarSource(source, language.scopeName, language.scopeName)
                    )
                }.onFailure { FileLogger.w(TAG, "加载插件语法失败: ${language.scopeName}", it) }
            }
            language.extensions.forEach { ext ->
                pluginScopes[ext] = language.scopeName
                owned += ext
            }
            language.filenames.forEach { name ->
                val key = "file:$name"
                pluginScopes[key] = language.scopeName
                owned += key
            }
        }
    }

    /** 插件禁用 / 卸载：清扩展名映射（已解析的 grammar 留在注册表里，无副作用）。 */
    fun unregisterPluginLanguages(pluginId: String) {
        pluginScopeOwners.remove(pluginId)?.forEach { pluginScopes.remove(it) }
    }

    /** 整体重算插件语法映射（插件启停、更新时调用）；已解析的 grammar 不重复解析。 */
    fun resetPluginLanguages() {
        pluginScopeOwners.clear()
        pluginScopes.clear()
    }

    @Volatile
    private var initialized = false

    /** 幂等：编辑器页每次打开都会调用，只有首次真正加载。 */
    fun ensureInitialized(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            // TextMate 分析是从第一行顺序跑到最后一行的（每行状态依赖上一行），大文件全量跑完要数秒。
            // 打开该开关后每分析 1000 行就把已得到的着色推给编辑器，首屏不必等全文分析结束。
            AsyncIncrementalAnalyzeManager.setUpdateStylesDuringAnalysis(true)
            FileProviderRegistry.getInstance()
                .addFileProvider(AssetsFileResolver(context.applicationContext.assets))
            loadThemes()
            GrammarRegistry.getInstance().loadGrammars(ASSET_LANGUAGES)
            initialized = true
        }
    }

    private fun loadThemes() {
        val registry = ThemeRegistry.getInstance()
        listOf(THEME_DARK to true, THEME_LIGHT to false).forEach { (name, dark) ->
            val path = "textmate/$name.json"
            val source = IThemeSource.fromInputStream(
                FileProviderRegistry.getInstance().tryGetInputStream(path),
                path,
                null
            )
            registry.loadTheme(ThemeModel(source, name).apply { isDark = dark })
        }
    }

    /** 切换当前语法主题，须与 Compose 主题深浅一致，否则 token 配色与背景对不上。 */
    fun applyTheme(dark: Boolean) {
        ThemeRegistry.getInstance().setTheme(if (dark) THEME_DARK else THEME_LIGHT)
    }

    /**
     * 给出 TextMate scopeName，仅覆盖 assets/textmate/languages.json 里实际打包的语法。
     * 返回 null 表示不高亮、按纯文本显示。
     *
     * 必须在 [ensureInitialized] 之后调用：扩展名映射与 languages.json 是两份独立清单，
     * 未打包的语法要在这里挡掉——TextMateLanguage.create 对未注册 scope 抛 IllegalArgumentException，
     * 会直接崩在编辑器构造上。
     */
    fun scopeNameFor(path: String): String? {
        val fileName = path.substringAfterLast('/')
        val ext = fileName.substringAfterLast('.', "").lowercase()
        (pluginScopes[ext] ?: pluginScopes["file:$fileName"])?.let { pluginScope ->
            return pluginScope.takeIf { GrammarRegistry.getInstance().findGrammar(it) != null }
        }
        val scope = scopeByExtension(ext) ?: return null
        return scope.takeIf { GrammarRegistry.getInstance().findGrammar(it) != null }
    }

    private fun scopeByExtension(ext: String): String? = when (ext) {
        "kt", "kts" -> "source.kotlin"
        "java" -> "source.java"
        "py", "pyw", "pyi" -> "source.python"
        "js", "mjs", "cjs", "jsx" -> "source.js"
        "ts", "mts", "cts" -> "source.ts"
        "tsx" -> "source.tsx"
        "json" -> "source.json"
        "jsonc", "json5" -> "source.json.comments"
        "yaml", "yml" -> "source.yaml"
        "sh", "bash", "zsh", "ksh", "bashrc", "zshrc", "profile" -> "source.shell"
        "go" -> "source.go"
        "rs" -> "source.rust"
        "c", "h" -> "source.c"
        "cpp", "cc", "cxx", "hpp", "hh", "hxx" -> "source.cpp"
        "css" -> "source.css"
        "php" -> "source.php"
        "lua" -> "source.lua"
        "xml" -> "text.xml"
        "html", "htm" -> "text.html.basic"
        // .vue 没有打包 source.vue 语法，先复用 html 语法：<template> / <style> 能上色，
        // <script> 只有 JS 变体有嵌套高亮（languages.json 里 html 只登记了 source.js）。
        "vue" -> "text.html.basic"
        "md", "markdown" -> "text.html.markdown"
        else -> null
    }

    private const val ASSET_LANGUAGES = "textmate/languages.json"
}
