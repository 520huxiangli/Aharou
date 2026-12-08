package com.aharou.feature.plugin.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aharou.core.util.FileLogger
import com.aharou.feature.plugin.domain.session.ExternalSessionGroup
import com.aharou.feature.plugin.runtime.ExternalSessionService
import com.aharou.feature.plugin.runtime.ExternalSessionStore
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * 侧栏「插件会话」区的数据：来源分组与分组内的会话摘要全部直接取自
 * [ExternalSessionStore]，本类只负责界面进入时同步/刷新与记录整轮刷新失败，
 * 不另行缓存会话状态，避免与插件推送过来的增量互相覆盖。
 */
@HiltViewModel
class ExternalSessionViewModel @Inject constructor(
    private val service: ExternalSessionService,
    private val store: ExternalSessionStore
) : ViewModel() {

    /** 已注册来源按插件聚合的分组视图，插件增减源与推增量时由仓库直接刷新。 */
    val groups: StateFlow<List<ExternalSessionGroup>> = store.groups

    private val _refreshError = MutableStateFlow<String?>(null)

    /**
     * 整轮刷新失败的原因（同步来源或调用刷新 handler 抛错）。
     * 单个来源内部失败不进这里，由对应的 [ExternalSessionGroup.error] 带出。
     */
    val refreshError: StateFlow<String?> = _refreshError.asStateFlow()

    private var refreshJob: Job? = null

    /** 侧栏首次出现时由界面触发；模态抽屉与大屏常驻栏可能同时在场，已在跑的一轮直接复用，
     * 不重复调插件。
     */
    fun refresh() {
        if (refreshJob?.isActive == true) return
        refreshJob = viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                service.syncDeclaredSources()
                service.requestRefresh()
            }.onSuccess {
                _refreshError.value = null
            }.onFailure { error ->
                FileLogger.w(TAG, "刷新外部会话列表失败", error)
                _refreshError.value = error.message ?: error.javaClass.simpleName
            }
        }
    }

    private companion object {
        const val TAG = "ExternalSessionViewModel"
    }
}
