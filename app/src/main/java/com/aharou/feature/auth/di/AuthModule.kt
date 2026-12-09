package com.aharou.feature.auth.di

import com.aharou.feature.auth.data.ProviderOAuthEngine
import com.aharou.feature.auth.domain.ProviderOAuthService
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/** OAuth 登录的 Hilt 绑定：设置页与 provider 装配层共用同一个登录/刷新引擎。 */
@Module
@InstallIn(SingletonComponent::class)
abstract class AuthModule {

    @Binds
    @Singleton
    abstract fun bindProviderOAuthService(engine: ProviderOAuthEngine): ProviderOAuthService
}
