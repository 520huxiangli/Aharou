package com.aharou.core.diagnostics

import android.content.Context
import com.aharou.feature.agent.domain.container.ContainerCliBootstrap

/**
 * 启动期诊断 / 后台桥的统一入口。
 *
 * 单独成对象是为了把「环境横幅 + 卡死看门狗 + 容器 CLI 桥」的调用压成 `Application.onCreate` 里的一行：
 * `AIEditorApp.kt` 有 1000 行上限（`scripts/check_architecture.py`），启动接线不该占它的行数。
 *
 * 每个子项都自带失败兜底，任一步失败都不影响启动；这里再包一层 runCatching 只是为了让
 * 「接线本身」也绝不会抛。
 */
object StartupDiagnostics {

    fun start(context: Context) {
        runCatching { EnvironmentBanner.log(context) }
        runCatching { HangDetector.start() }
        // 容器内 CLI（剪贴板 / 通知）的宿主桥：提取 guest 脚本并开始轮询文件信箱。
        runCatching { ContainerCliBootstrap.start(context) }
    }
}
