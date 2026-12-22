package com.aharou.feature.terminal.presentation

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aharou.R
import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.domain.container.ContainerInitState
import com.aharou.feature.agent.domain.container.LinuxContainerEngine
import com.aharou.feature.settings.data.repository.ExecutionMode
import com.aharou.feature.settings.data.repository.ExecutionModeHolder
import com.aharou.feature.terminal.domain.RemoteTerminalSessionManager
import com.aharou.feature.terminal.domain.TerminalSessionManager
import com.aharou.feature.terminal.presentation.component.TerminalKeyModifiers
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import com.aharou.feature.terminal.data.repository.TerminalSettings
import com.aharou.feature.terminal.data.repository.TerminalSettingsRepository
import com.aharou.feature.terminal.domain.TerminalTab
import com.aharou.feature.workspace.data.repository.WorkspaceRepository
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * 终端页的薄观察层。
 *
 * 会话的所有权在 [TerminalSessionManager]（Singleton），本 ViewModel 只转发 UI 操作并暴露其状态流，
 * **不持有也不销毁任何会话**——这正是「常驻后台」的关键：离开终端页导致本 VM onCleared 时，
 * 会话仍由管理器持有、继续在后台运行，下次回到终端页直接复用。
 */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class TerminalViewModel @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val localManager: TerminalSessionManager,
    private val remoteManager: RemoteTerminalSessionManager,
    private val modeHolder: ExecutionModeHolder,
    private val containerEngine: LinuxContainerEngine,
    private val terminalSettingsRepository: TerminalSettingsRepository,
    private val workspaceRepository: WorkspaceRepository
) : ViewModel() {

    private companion object { const val TAG = "TerminalViewModel" }

    private fun isRemote() = modeHolder.currentMode() == ExecutionMode.REMOTE_SSH

    /** 当前是否远程 SSH 模式（UI 据此隐藏本地容器专属入口，如环境工具）。 */
    val isRemoteMode: Boolean get() = isRemote()

    /** 当前活动工作区绝对路径（随用户切工作区动态变化，用于与终端标签绑定的工作区比对）。 */
    val currentWorkspacePath: StateFlow<String> = workspaceRepository.current
        .map { it?.path.orEmpty() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), workspaceRepository.currentPath())

    /** 当前活动工作区显示名。 */
    val currentWorkspaceName: StateFlow<String> = workspaceRepository.current
        .map { it?.name.orEmpty() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), workspaceRepository.current.value?.name.orEmpty())

    /** 容器准备阶段的整体状态：仅用于首个标签创建前的 Loading/Error 提示。 */
    sealed interface PrepareState {
        data object Loading : PrepareState
        data object Ready : PrepareState
        data class Error(val message: String) : PrepareState
    }

    private val _prepareState = MutableStateFlow<PrepareState>(PrepareState.Loading)
    val prepareState: StateFlow<PrepareState> = _prepareState.asStateFlow()

    /** 正在新建标签：SSH 模式下建立 shell channel 需等服务器响应，UI 据此显示等待动画并拦截重复点击。 */
    private val _creatingTab = MutableStateFlow(false)
    val creatingTab: StateFlow<Boolean> = _creatingTab.asStateFlow()

    /** 新建标签失败的原因；UI 弹完提示后调 [clearTabError] 清掉，避免重组时重复弹。 */
    private val _tabError = MutableStateFlow<String?>(null)
    val tabError: StateFlow<String?> = _tabError.asStateFlow()

    fun clearTabError() {
        _tabError.value = null
    }

    /** 容器初始化实时进度（解压/部署/装包），Loading 阶段用它展示细粒度文案。 */
    val containerInit: StateFlow<ContainerInitState> = containerEngine.initProgress

    val tabs: StateFlow<List<TerminalTab>> = modeHolder.mode
        .flatMapLatest { m -> if (m == ExecutionMode.REMOTE_SSH) remoteManager.tabs else localManager.tabs }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), if (isRemote()) remoteManager.tabs.value else localManager.tabs.value)

    val activeTabId: StateFlow<String?> = modeHolder.mode
        .flatMapLatest { m -> if (m == ExecutionMode.REMOTE_SSH) remoteManager.activeTabId else localManager.activeTabId }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), if (isRemote()) remoteManager.activeTabId.value else localManager.activeTabId.value)

    val revision: StateFlow<Int> = modeHolder.mode
        .flatMapLatest { m -> if (m == ExecutionMode.REMOTE_SSH) remoteManager.revision else localManager.revision }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), if (isRemote()) remoteManager.revision.value else localManager.revision.value)

    /** 额外按键行驱动的虚拟修饰键，供 TerminalView 读取。 */
    val modifiers = TerminalKeyModifiers()

    val terminalSettings: StateFlow<TerminalSettings> = terminalSettingsRepository.settingsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), TerminalSettings())

    fun setTheme(themeId: String) {
        viewModelScope.launch { terminalSettingsRepository.setThemeId(themeId) }
    }

    fun setFontSize(sizeSp: Int) {
        viewModelScope.launch { terminalSettingsRepository.setFontSizeSp(sizeSp) }
    }

    fun setCursorStyle(style: Int) {
        viewModelScope.launch { terminalSettingsRepository.setCursorStyle(style) }
    }

    fun setFontPath(path: String) {
        viewModelScope.launch { terminalSettingsRepository.setFontPath(path) }
    }

    init {
        prepare()
        // 本地/远程执行模式动态切换时自动重新准备目标模式的首个标签，避免停留在空列表或旧模式状态。
        viewModelScope.launch {
            modeHolder.mode.drop(1).collect { prepare() }
        }
    }

    /** 进入终端页：确保至少有一个标签（首次会解压容器或连 SSH）。 */
    fun prepare() {
        viewModelScope.launch {
            _prepareState.value = PrepareState.Loading
            try {
                if (isRemote()) remoteManager.ensureInitialTab() else localManager.ensureInitialTab()
                _prepareState.value = PrepareState.Ready
            } catch (e: Exception) {
                FileLogger.e(TAG, "终端准备失败", e)
                _prepareState.value = PrepareState.Error(e.message ?: context.getString(R.string.terminal_prepare_error_unknown))
            }
        }
    }

    fun newTab() {
        if (_creatingTab.value) return
        _creatingTab.value = true
        viewModelScope.launch {
            try {
                if (isRemote()) remoteManager.createInteractiveTab() else localManager.createInteractiveTab()
            } catch (e: Exception) {
                FileLogger.e(TAG, "新建标签失败", e)
                _tabError.value = context.getString(
                    R.string.terminal_new_tab_failed,
                    e.message ?: context.getString(R.string.terminal_prepare_error_unknown)
                )
            } finally {
                _creatingTab.value = false
            }
        }
    }

    fun activate(id: String) = if (isRemote()) remoteManager.activate(id) else localManager.activate(id)

    fun closeTab(id: String) = if (isRemote()) remoteManager.closeTab(id) else localManager.closeTab(id)

    fun renameTab(id: String, title: String) {
        val trimmed = title.trim()
        if (trimmed.isEmpty()) return
        if (isRemote()) remoteManager.rename(id, trimmed) else localManager.rename(id, trimmed)
    }

    /** 读取指定标签完整屏幕缓冲（用于日志搜索）。 */
    fun readTabOutput(id: String): String =
        (if (isRemote()) remoteManager.getTabOutput(id) else localManager.getTabOutput(id)).orEmpty()

    /** 向当前活动标签写入文本（额外按键行：方向键/Tab 等）。 */
    fun write(text: String) = if (isRemote()) remoteManager.writeToActive(text) else localManager.writeToActive(text)

    /** 向当前活动标签写入原始字节（发送控制字符，如 Ctrl-C=0x03、Ctrl-D=0x04）。 */
    fun writeBytes(vararg bytes: Int) = if (isRemote()) remoteManager.writeBytesToActive(*bytes) else localManager.writeBytesToActive(*bytes)

    // 注意：故意不在 onCleared 里销毁会话——会话归 Singleton 管理器所有，需常驻后台。
}
