package com.aharou.feature.editor.lsp

import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.domain.container.LinuxContainerEngine
import com.aharou.feature.agent.domain.container.RuntimeProcessStore
import com.aharou.feature.editor.domain.PluginCompletionStore
import com.aharou.feature.editor.domain.TextMateSetup
import com.aharou.feature.plugin.domain.PluginManager
import com.aharou.feature.settings.data.repository.ContainerSettingsRepository
import com.aharou.feature.workspace.data.repository.WorkspaceRepository
import com.aharou.feature.workspace.domain.PathHomeResolver
import com.aharou.feature.workspace.domain.WorkspacePathMapper
import io.github.rosemoe.sora.lang.Language
import io.github.rosemoe.sora.lsp.editor.LspEditor
import io.github.rosemoe.sora.lsp.editor.LspProject
import io.github.rosemoe.sora.widget.CodeEditor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.eclipse.lsp4j.DefinitionParams
import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.TextDocumentIdentifier
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 「跳转到定义」的目标位置。[path] 已还原成 App 的编辑路径写法，[line] / [column] 均为 0 基
 * （与 LSP 一致），由调用方决定怎么落到界面上。
 */
data class DefinitionTarget(val path: String, val line: Int, val column: Int)

/**
 * 编辑器侧的语言服务器（LSP）管理器：把官方 editor-lsp 接到 Aharou 容器里跑的语言服务器上。
 *
 * 分工：editor-lsp 负责协议本身（initialize / didOpen / didChange / publishDiagnostics …），
 * 进程与流由 [ContainerStdioConnectionProvider] 提供，语言服务器本体与安装/探活由
 * [LanguageServerInstaller] 管。本类只做「哪个文件该用哪个语言」与工程实例的持有。
 *
 * 语言服务器只在**本地容器**里跑：远程 SSH 模式下工作区在远端、本地容器并未挂载它，
 * 因此不做挂载（日志里记一笔），避免给出错误路径的诊断。
 */
@Singleton
class EditorLspManager @Inject constructor(
    private val engine: LinuxContainerEngine,
    private val installer: LanguageServerInstaller,
    private val pathHomeResolver: PathHomeResolver,
    private val runtimeProcessStore: RuntimeProcessStore,
    private val workspaceRepository: WorkspaceRepository,
    private val containerSettingsRepository: ContainerSettingsRepository,
    private val pluginManager: PluginManager
) {

    private companion object {
        const val TAG = "EditorLsp"

        /** 查定义的最长等待：语言服务器没响应时不能把 UI 吊死，超时当没找到处理。 */
        const val DEFINITION_TIMEOUT_SECONDS = 5L

        /** 语言服务器进程写在账本里的 tag 前缀（`lsp:<languageId>`）。 */
        const val LSP_TAG_PREFIX = "lsp:"
    }

    /** 常驻订阅与「扫残留」用的独立作用域：不随任何页面/调用方取消而中断。 */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // 这几个 map 必须先于 init 块初始化：init 里的常驻协程会立刻走到 closeAll() 去遍历它们，
    // 声明在 init 之后时构造器还没赋值，工作线程抢先执行就会 NPE（2.86.0 启动期崩溃）。
    private val projects = ConcurrentHashMap<String, LspProject>()

    /**
     * 串行化挂载：同一编辑器被组合两次时会连着触发两回，而 stdio 名额是全局的，
     * 第二次再抢必然失败并把第一次的成功结果覆盖成 false（2026-10-07 实测：顶栏箭头不出现）。
     */
    private val attachLock = Mutex()
    private val revision = kotlinx.coroutines.flow.MutableStateFlow(0L)
    val serverRevision: kotlinx.coroutines.flow.StateFlow<Long> = revision

    /** 已挂到语言服务器上的文件：容器内绝对路径 → 编辑器实例，供主动请求（如查定义）复用同一条连接。 */
    private val editors = ConcurrentHashMap<String, LspEditor>()

    init {
        // 容器 profile 变化：旧语言服务器钉在旧 rootfs 上，关掉，之后按需在新容器里重起。
        scope.launch {
            containerSettingsRepository.activeProfileIdFlow.drop(1).collect {
                FileLogger.i(TAG, "容器 profile 变化，关闭语言服务器并清理残留")
                closeAll()
            }
        }
        // 插件声明/撤销语言服务器：同步到目录；定义有变化时关掉已有项目，下次 attach 按新定义重建。
        scope.launch {
            var signature: String? = null
            pluginManager.plugins.collectLatest { list ->
                val sources = list.filter { it.isActive }.associate { plugin ->
                    plugin.id to (plugin.manifest?.languageServers ?: emptyList()).map { server ->
                        LspServerCatalog.Entry(
                            extension = null,
                            languageId = server.languageId,
                            fileExtensions = server.extensions + server.filenames,
                            program = server.program,
                            args = server.args
                        )
                    }
                }
                val next = sources.toString() + list.filter { it.isActive }
                    .joinToString { "${it.id}:${it.manifest?.languages?.size ?: 0}:${it.manifest?.completions?.size ?: 0}" }
                if (next == signature) return@collectLatest
                signature = next
                LspServerCatalog.setPluginSources(sources)
                // 插件语法同步：先清映射，再按当前启用插件重新注册；已解析的 grammar 不会重复解析。
                TextMateSetup.resetPluginLanguages()
                list.filter { it.isActive }.forEach { plugin ->
                    val languages = plugin.manifest?.languages.orEmpty()
                    if (languages.isNotEmpty()) {
                        TextMateSetup.registerPluginLanguages(
                            plugin.id,
                            pluginManager.installDirFor(plugin.id),
                            languages
                        )
                    }
                }
                // 补全词表：禁用/卸载后不再参与匹配，启用列表变化时整体重算。
                PluginCompletionStore.setSources(
                    list.filter { it.isActive }.mapNotNull { plugin ->
                        val completions = plugin.manifest?.completions.orEmpty()
                        if (completions.isEmpty()) {
                            null
                        } else {
                            plugin.id to PluginCompletionStore.source(
                                plugin.id,
                                pluginManager.installDirFor(plugin.id),
                                completions
                            )
                        }
                    }.toMap()
                )
                closeAll()
            }
        }
        // 工作区→容器覆盖表变化：容器可以按工作区指定，改覆盖不会震动全局 activeProfileId，
        // 不监听这条的话旧语言服务器会继续钉在旧容器的 rootfs 上。
        scope.launch {
            containerSettingsRepository.workspaceProfilesFlow.drop(1).collect {
                FileLogger.i(TAG, "工作区容器覆盖变化，关闭语言服务器并清理残留")
                closeAll()
            }
        }
        // 工作区切换：语言服务器挂在项目根上，项目一变就得重建。
        scope.launch {
            workspaceRepository.current.drop(1).collectLatest {
                FileLogger.i(TAG, "工作区切换，关闭语言服务器并清理残留")
                closeAll()
            }
        }
    }

    /** 容器内项目根（LSP 的 rootUri）：`~/workspace` 展开成 `/root/workspace`。 */
    private val projectRoot: String
        get() = pathHomeResolver.expandHome(WorkspacePathMapper.CONTAINER_ROOT)

    /**
     * 把编辑器挂到语言服务器上，成功返回 true。顺序由 editor-lsp 的设计定死，不能改：
     * 1. `wrapperLanguage = wrapper`——LSP 语言内部会转发给原本的 TextMate，着色不断；
     * 2. `editor = codeEditor`——绑定 View，内部换上 LspLanguage 并挂 UI 代理；
     * 3. `connect()`——连服务器，**内部才发 `didOpen`**，诊断从此开始推。
     *
     * 少了绑定或 connect 就会出现「服务器装好了但一条诊断都没有」（2026-10-05 实测踩过）。
     * 绑定与 connect 会碰编辑器 View，需在主线程发起；连不上不致命，着色照旧。
     */
    suspend fun attach(editor: CodeEditor, containerFilePath: String, wrapper: Language): Boolean {
        // 挂载前先异步扫一遍上次残留的语言服务器（失败不阻断本次挂载）。
        scope.launch { runCatching { reapOrphanServers() } }
        val entry = LspServerCatalog.byPath(containerFilePath) ?: return false
        // 插件声明的服务器没有内置安装/探活条目：用户需自己在容器里装，这里直接放行；
        // 连不上由 connect 失败留日志，不阻断 TextMate 着色。
        val status = entry.extension?.let { ext -> installer.cachedStatus(ext) ?: installer.probe(ext) }
        if (status != null && status !is ExtensionStatus.Installed) {
            FileLogger.d(TAG, "${entry.languageId} 语言服务器不可用（$status），保持 TextMate")
            return false
        }
        val absolutePath = pathHomeResolver.expandHome(containerFilePath)
        return attachLock.withLock {
            currentCoroutineContext().ensureActive()
            editors[absolutePath]?.let { attached ->
                if (attached.editor === editor && attached.isConnected) return@withLock true
                releaseLocked(absolutePath, attached)
            }
            var connected = false
            try {
                val lspEditor = withContext(Dispatchers.Main) {
                    project().createEditor(absolutePath).also { created ->
                        // 主线程绑定中途失败或返回前被取消时，finally 仍需找到本次创建的实例。
                        editors[absolutePath] = created
                        created.wrapperLanguage = wrapper
                        created.editor = editor
                    }
                }
                val ok = lspEditor.connect(throwException = false)
                currentCoroutineContext().ensureActive()
                if (!ok) FileLogger.w(TAG, "挂载 LSP 未成功（connect 返回 false）: $containerFilePath")
                connected = ok
                ok
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                FileLogger.w(TAG, "挂载 LSP 失败: $containerFilePath", e)
                false
            } finally {
                if (!connected) editors[absolutePath]?.let { releaseLocked(absolutePath, it) }
            }
        }
    }

    // 页面在已取消的 LaunchedEffect 的 finally 里解绑，等待挂载锁也要免于取消。
    suspend fun detach(editor: CodeEditor, containerFilePath: String) = withContext(NonCancellable) {
        val absolutePath = pathHomeResolver.expandHome(containerFilePath)
        attachLock.withLock {
            val attached = editors[absolutePath] ?: return@withLock
            if (attached.editor === editor) releaseLocked(absolutePath, attached)
        }
    }

    private suspend fun releaseLocked(absolutePath: String, attached: LspEditor) {
        if (!editors.remove(absolutePath, attached)) return
        // dispose 会从所属项目按 URI 移除编辑器，须等旧实例释放完才能创建同路径的新实例。
        withContext(NonCancellable) {
            runCatching { attached.disposeAsync() }
                .onFailure { FileLogger.w(TAG, "释放 LSP 编辑器失败: $absolutePath", it) }
        }
    }

    /**
     * 查询光标处符号的定义位置。没挂语言服务器、没找到定义、服务器未响应都会返回 null，由调用方决定怎么提示。
     *
     * 走的是 editor-lsp 底层的 `RequestManager`（该模块只做了悬停/补全/代码操作，没提供跳定义的上层封装）。
     * uri 必须与它 `didOpen` 时发的保持一致——`FileUri` 就是 `"file://" + 绝对路径`，这里照此拼。
     */
    suspend fun findDefinition(containerFilePath: String, line: Int, column: Int): DefinitionTarget? {
        val absolutePath = pathHomeResolver.expandHome(containerFilePath)
        val lspEditor = editors[absolutePath]?.takeIf { it.isConnected } ?: return null
        val params = DefinitionParams(
            TextDocumentIdentifier("file://$absolutePath"),
            Position(line.coerceAtLeast(0), column.coerceAtLeast(0))
        )
        val response = runCatching {
            val future = lspEditor.requestManager.definition(params) ?: return null
            withContext(Dispatchers.IO) { future.get(DEFINITION_TIMEOUT_SECONDS, TimeUnit.SECONDS) }
        }.getOrElse { e ->
            FileLogger.w(TAG, "查询定义失败: $absolutePath", e)
            return null
        }
        // 服务器可以返回 Location 列表或 LocationLink 列表，两种都要认。
        val location: Location? = if (response.isLeft) {
            response.left?.firstOrNull()
        } else {
            response.right?.firstOrNull()?.let { link ->
                val range = link.targetRange
                if (range == null) null else Location(link.targetUri, range)
            }
        }
        if (location == null) return null
        val target = location.uri?.let(::uriToFilePath) ?: return null
        val start = location.range?.start ?: return null
        return DefinitionTarget(displayPath(target), start.line, start.character)
    }

    /**
     * 把容器内路径统一成 App 的编辑路径写法：工作区内用 `~/workspace/…`（与文件树打开时一致），
     * 其余保留绝对路径。同一个文件写法不同会在标签栏里开出两份，比对与打开都先过它。
     */
    fun displayPath(path: String): String {
        val absolute = pathHomeResolver.expandHome(path).replace('\\', '/')
        val workspaceRoot = pathHomeResolver.home().trimEnd('/') + "/workspace"
        return when {
            absolute == workspaceRoot -> WorkspacePathMapper.CONTAINER_ROOT
            absolute.startsWith("$workspaceRoot/") ->
                WorkspacePathMapper.CONTAINER_ROOT + "/" + absolute.removePrefix("$workspaceRoot/")
            else -> absolute
        }
    }

    /** `file://` URI 还原成容器内绝对路径；非本地文件（其它 scheme）返回 null。 */
    private fun uriToFilePath(uri: String): String? {
        if (!uri.startsWith("file://")) return null
        return runCatching { URI(uri).path }.getOrNull() ?: uri.removePrefix("file://")
    }

    /** 语言服务器进程的持有者（每个容器内项目根一个）。首次使用时注册收录的服务器定义。 */
    private fun project(): LspProject = projects.getOrPut(projectRoot) {
        LspProject(projectRoot).apply {
            LspServerCatalog.all().forEach { entry ->
                runCatching { addServerDefinition(ContainerLanguageServerDefinition(entry, engine, projectRoot)) }
                    .onFailure { FileLogger.w(TAG, "注册语言服务器定义失败: ${entry.languageId}", it) }
            }
        }
    }

    /** 停掉所有语言服务器（容器 profile 变化、工作区切换时调用，避免旧进程钉在旧 rootfs 上）。 */
    private suspend fun closeAll() = attachLock.withLock {
        projects.values.forEach { runCatching { it.closeAllEditors() } }
        projects.clear()
        editors.clear()
        revision.value++
        // 正常关闭后扫一遍残留：closeAllEditors 走 killProcessTree，个别子进程可能漏网。
        scope.launch { runCatching { reapOrphanServers() } }
        Unit
    }

    /**
     * 清理上次运行遗留的语言服务器进程：只处理账本里 tag 为 [LSP_TAG_PREFIX] 前缀、且经
     * [RuntimeProcessStore.stale] 强身份核验（同一次开机 + 启动时钟对得上 + 活跃 + 非本 session）
     * 的残留，逐个终止。失败只记日志——漏杀可以靠用户手动清，错杀 MCP/终端进程代价更大。
     */
    suspend fun reapOrphanServers() = withContext(Dispatchers.IO) {
        val orphans = runtimeProcessStore.stale().filter { it.command.startsWith(LSP_TAG_PREFIX) }
        if (orphans.isEmpty()) return@withContext
        FileLogger.i(TAG, "发现 ${orphans.size} 个残留语言服务器进程，逐个终止")
        orphans.forEach { record ->
            runCatching { runtimeProcessStore.terminate(record) }
                .onFailure { FileLogger.w(TAG, "终止残留语言服务器失败: ${record.command}", it) }
        }
    }
}
