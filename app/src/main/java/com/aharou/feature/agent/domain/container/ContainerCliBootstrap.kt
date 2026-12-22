package com.aharou.feature.agent.domain.container

import android.content.Context
import com.aharou.core.util.FileLogger
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.launch
import java.io.File

/**
 * 容器 CLI 桥的启动接线：提取 guest 侧脚本 + 启动宿主轮询。
 *
 * 由 [com.aharou.core.diagnostics.StartupDiagnostics] 在 App 启动时调用（AIEditorApp 已到行数上限，
 * 不再往里加逻辑）；任何一步失败只记日志，不影响启动。
 *
 * 脚本落在 `filesDir/aharou/bin`：这个目录经 proot 的 `-b` 绑定成容器内 `/root/.aharou/bin`，
 * 且排在容器 PATH 第一位（见 LinuxContainerEngine.CONTAINER_PATH），比写进单个 rootfs 的
 * `/usr/local/bin` 更稳——换镜像 / 重置容器不会丢，自定义导入的容器也一样可用。
 */
object ContainerCliBootstrap {
    private const val TAG = "ContainerCliBootstrap"

    /** assets 里的 guest 脚本目录。 */
    private const val ASSET_DIR = "container-cli"

    fun start(context: Context) {
        val appContext = context.applicationContext
        // CLI 脚本释放与宿主轮询放到后台 IO，避免冷启动首帧前在主线程同步覆盖写盘。
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO).launch {
            runCatching { installScripts(appContext) }
                .onFailure { FileLogger.w(TAG, "提取容器 CLI 脚本失败", it) }
            runCatching {
                EntryPointAccessors.fromApplication(appContext, ContainerCliEntryPoint::class.java)
                    .containerCliBridge()
                    .start()
            }.onFailure { FileLogger.w(TAG, "容器 CLI 桥启动失败", it) }
        }
    }

    /** 每次启动覆盖写，App 升级后脚本同步更新。提取失败只告警。 */
    private fun installScripts(context: Context) {
        val entries = context.assets.list(ASSET_DIR) ?: return
        if (entries.isEmpty()) return
        val destDir = File(ContainerInstaller.migrateLegacyDir(context), "bin").apply { mkdirs() }
        for (entry in entries) {
            val dest = File(destDir, entry)
            context.assets.open("$ASSET_DIR/$entry").use { input ->
                dest.outputStream().use { output -> input.copyTo(output) }
            }
            if (!dest.setExecutable(true, false)) {
                FileLogger.w(TAG, "setExecutable 返回 false: ${dest.absolutePath}")
            }
        }
        FileLogger.i(TAG, "容器 CLI 脚本已就位：${destDir.absolutePath}")
    }
}

/** 启动路径拿不到 Hilt 注入，依赖得经 EntryPoint 取。 */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface ContainerCliEntryPoint {
    fun containerCliBridge(): ContainerCliBridge
}
