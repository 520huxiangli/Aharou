package com.aharou.feature.browser.di

import android.content.Context
import com.aharou.feature.browser.BrowserTabPool
import com.aharou.feature.workspace.data.repository.WorkspaceRepository
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/**
 * 浏览器模块 Hilt 绑定（Aharou 移植版）。
 *
 * [BrowserTabPool] 全应用单例：Agent 工具侧与界面侧共用同一个池；
 * 注入 `WorkspaceRepository::currentPath` 作为 UI 直接浏览下载与本地资源解析的工作区回退源。
 */
@Module
@InstallIn(SingletonComponent::class)
object BrowserModule {

    @Provides
    @Singleton
    fun provideBrowserTabPool(
        @ApplicationContext context: Context,
        workspaceRepository: WorkspaceRepository,
    ): BrowserTabPool = BrowserTabPool(
        context = context,
        fallbackWorkspaceProvider = workspaceRepository::currentPath,
    )
}
