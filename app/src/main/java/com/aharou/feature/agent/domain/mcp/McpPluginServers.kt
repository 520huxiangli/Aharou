package com.aharou.feature.agent.domain.mcp

import com.aharou.feature.plugin.domain.PluginManager
import dagger.Lazy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class McpPluginServers @Inject constructor(
    private val pluginManager: Lazy<PluginManager>
) {
    suspend fun servers(): List<McpServerConfig> = withContext(Dispatchers.IO) {
        pluginManager.get().activeMcpServers().map { it.config }.distinctBy { it.name }
    }

    // 首次快照也要参与比对，避免工作区先加载、订阅建立前恰好停用插件时漏掉注销。
    val changes: Flow<List<McpServerConfig>> = flow {
        pluginManager.get().plugins.collect { emit(servers()) }
    }.distinctUntilChanged()
}
