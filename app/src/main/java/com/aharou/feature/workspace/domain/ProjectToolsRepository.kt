package com.aharou.feature.workspace.domain

import com.aharou.core.util.readConfigOrNull
import com.aharou.core.util.writeTextSafely
import com.aharou.feature.plugin.domain.PluginManager
import com.aharou.feature.plugin.domain.PluginWorkspaceTool
import com.aharou.feature.workspace.data.repository.WorkspaceRepository
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject

/**
 * 项目已启用工具项条目（保存在 `<workspace>/.aharou/tools.json` 中）。
 */
@Serializable
data class ProjectToolItem(
    val toolKey: String,
    val pluginId: String,
    val localId: String,
    val title: String,
    val description: String = "",
    val icon: String = "play",
    val category: String = "通用"
)

@Serializable
internal data class ProjectToolsFile(
    val tools: List<ProjectToolItem> = emptyList()
)

/**
 * 当前项目的工具箱管理器：负责读取、持久化 `<workspace>/.aharou/tools.json`，
 * 并与已安装的插件做动态对账。
 */
@Singleton
class ProjectToolsRepository @Inject constructor(
    private val projectAicodeRoot: ProjectAharouRoot,
    private val pluginManager: PluginManager,
    private val workspaceRepository: WorkspaceRepository
) {
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val mutex = Mutex()
    private var loadedFile: File? = null
    private val _tools = MutableStateFlow<List<ProjectToolItem>>(emptyList())
    val tools: StateFlow<List<ProjectToolItem>> = _tools.asStateFlow()

    init {
        scope.launch { reload() }
        // 插件启停、安装卸载或更新后自动对账。安装记录读完之前 plugins 为空只代表「还没加载」，
        // 此时对账会把用户配置全部清掉，必须等 isLoaded 之后再对账。
        scope.launch {
            pluginManager.plugins
                .combine(pluginManager.isLoaded) { _, loaded -> loaded }
                .collect { loaded -> if (loaded) reload() }
        }
        // 切换工作区后 tools.json 换文件，必须跟着重读
        scope.launch {
            workspaceRepository.current
                .map { it?.path }
                .distinctUntilChanged()
                .collect { reload() }
        }
    }

    private fun configFile(): File = File(projectAicodeRoot.current(), CONFIG_FILE)

    /** 重新加载当前工作区的工具配置。 */
    suspend fun reload() = update { loaded ->
        // 插件停用、卸载或更新后不再提供的工具，直接从项目配置里删掉，抽屉里不能留下失效项。
        val activeKeys = if (pluginManager.isLoaded.value) {
            pluginManager.activeWorkspaceTools().mapTo(HashSet()) { it.key }
        } else {
            null
        }
        if (activeKeys == null) loaded else loaded.filter { it.toolKey in activeKeys }
    }

    /** 向当前项目添加一个工具。 */
    suspend fun addTool(tool: PluginWorkspaceTool, languageTag: String = "zh-CN") = update { current ->
        if (current.any { it.toolKey == tool.key }) return@update current
        current + ProjectToolItem(
            toolKey = tool.key,
            pluginId = tool.pluginId,
            localId = tool.localId,
            title = tool.title.resolve(languageTag),
            description = tool.description.resolve(languageTag),
            icon = tool.icon,
            category = tool.category
        )
    }

    /** 从当前项目移除工具。 */
    suspend fun removeTool(toolKey: String) = update { current ->
        current.filterNot { it.toolKey == toolKey }
    }

    private suspend fun update(transform: (List<ProjectToolItem>) -> List<ProjectToolItem>) {
        val file = configFile()
        withContext(Dispatchers.IO) {
            mutex.withLock {
                if (file != configFile()) return@withLock
                // 切换项目时不能把旧项目的缓存当成本项目的空配置或写入基准。
                if (loadedFile != file) {
                    _tools.value = emptyList()
                    loadedFile = file
                }
                val loaded = file.readConfigOrNull(TAG, { emptyList<ProjectToolItem>() }) { raw ->
                    val root = json.parseToJsonElement(raw).jsonObject
                    require(root.isEmpty() || "tools" in root)
                    json.decodeFromJsonElement<ProjectToolsFile>(root).tools
                } ?: return@withLock
                val next = transform(loaded)
                if (file != configFile()) return@withLock
                if (next != loaded && !file.writeTextSafely(json.encodeToString(ProjectToolsFile(next)), TAG)) {
                    return@withLock
                }
                _tools.value = next
            }
        }
    }

    companion object {
        private const val TAG = "ProjectToolsRepo"
        private const val CONFIG_FILE = "tools.json"
    }
}
