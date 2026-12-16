package com.aharou.feature.auth.data

import android.content.Context
import com.aharou.core.util.FileLogger
import com.aharou.feature.auth.data.flow.AntigravityOAuthFlow
import com.aharou.feature.auth.data.flow.ClaudeOAuthFlow
import com.aharou.feature.auth.data.flow.GeminiOAuthFlow
import com.aharou.feature.auth.data.flow.GitHubCopilotOAuthFlow
import com.aharou.feature.auth.data.flow.KimiOAuthFlow
import com.aharou.feature.auth.data.flow.OAuthFlow
import com.aharou.feature.auth.data.flow.OAuthRefreshRejectedException
import com.aharou.feature.auth.data.flow.OpenAICodexOAuthFlow
import com.aharou.feature.auth.data.flow.OpenRouterOAuthFlow
import com.aharou.feature.auth.data.flow.XAIOAuthFlow
import com.aharou.feature.auth.domain.OAuthCredential
import com.aharou.feature.auth.domain.OAuthErrorCode
import com.aharou.feature.auth.domain.OAuthException
import com.aharou.feature.auth.domain.OAuthLoginState
import com.aharou.feature.auth.domain.OAuthReauthRequiredException
import com.aharou.feature.auth.domain.OAuthStatus
import com.aharou.feature.auth.domain.OAuthTokenSource
import com.aharou.feature.auth.domain.ProviderOAuthKind
import com.aharou.feature.auth.domain.ProviderOAuthService
import com.aharou.feature.settings.domain.model.ProviderCredentialType
import com.aharou.feature.settings.domain.repository.AIProviderRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * OAuth 登录编排 + 请求级 token 管理。
 *
 * 刷新策略（与参考实现一致）：提前 5 分钟刷新；同一 provider 的并发刷新用 Mutex 串行化，
 * 后到者读到新 token 直接返回，不重复打网络。刷新被服务端拒绝时保留旧凭据并标 needsReauth，
 * 只在上层显式退出登录时清空。
 */
@Singleton
class ProviderOAuthEngine @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val store: ProviderOAuthCredentialStore,
    private val secrets: OAuthClientSecretStore,
    private val repository: AIProviderRepository,
    private val http: OAuthHttp
) : ProviderOAuthService {

    private companion object {
        const val TAG = "ProviderOAuth"
        const val REFRESH_BUFFER_MS = 5 * 60_000L
    }

    private val states = ConcurrentHashMap<String, MutableStateFlow<OAuthLoginState>>()
    private val loginJobs = ConcurrentHashMap<String, Job>()
    private val refreshMutexes = ConcurrentHashMap<String, Mutex>()

    override fun observe(providerId: String): StateFlow<OAuthLoginState> =
        stateFor(providerId).asStateFlow()

    private fun stateFor(providerId: String): MutableStateFlow<OAuthLoginState> =
        states.getOrPut(providerId) { MutableStateFlow(OAuthLoginState.Idle) }

    override suspend fun status(providerId: String): OAuthStatus {
        val credential = store.load(providerId)
        return OAuthStatus(
            connected = credential != null,
            needsReauth = credential?.needsReauth == true,
            accountLabel = credential?.accountLabel,
            kind = credential?.flow?.let { runCatching { ProviderOAuthKind.valueOf(it) }.getOrNull() }
        )
    }

    override suspend fun startLogin(providerId: String, kind: ProviderOAuthKind) {
        loginJobs.remove(providerId)?.cancel()
        val job = coroutineContext[Job]
        if (job != null) loginJobs[providerId] = job
        val state = stateFor(providerId)
        state.value = OAuthLoginState.AwaitingBrowser()
        try {
            val config = repository.getProviderById(providerId)
                ?: throw OAuthException(OAuthErrorCode.INTERNAL, "供应商 $providerId 不存在")
            if (config.type != kind.providerType) {
                throw OAuthException(
                    OAuthErrorCode.NOT_SUPPORTED,
                    "「${config.name}」的类型与所选登录方式不匹配"
                )
            }
            val flow = createFlow(kind)
            val credential = flow.login { next -> state.value = next }
            val label = try {
                flow.accountLabel(credential)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            } ?: credential.accountLabel
            val labeled = credential.copy(accountLabel = label, flow = kind.name)
            refreshMutexes.getOrPut(providerId) { Mutex() }.withLock {
                coroutineContext.ensureActive()
                if (kind == ProviderOAuthKind.OPENROUTER) {
                    repository.saveOpenRouterLogin(providerId, labeled.accessToken)
                } else {
                    store.save(providerId, labeled)
                }
            }
            coroutineContext.ensureActive()
            state.value = OAuthLoginState.Success(label)
            FileLogger.i(TAG, "${kind.name} 登录完成 provider=$providerId")
        } catch (e: CancellationException) {
            if (loginJobs[providerId] === job) state.value = OAuthLoginState.Idle
            throw e
        } catch (e: OAuthException) {
            coroutineContext.ensureActive()
            FileLogger.w(TAG, "${kind.name} 登录失败 provider=$providerId: ${e.code}")
            state.value = OAuthLoginState.Failure(e.code, e.message)
        } catch (e: Exception) {
            coroutineContext.ensureActive()
            FileLogger.w(TAG, "${kind.name} 登录异常 provider=$providerId: ${e.javaClass.simpleName}")
            state.value = OAuthLoginState.Failure(OAuthErrorCode.INTERNAL, e.javaClass.simpleName)
        } finally {
            if (job != null) loginJobs.remove(providerId, job)
        }
    }

    override fun cancelLogin(providerId: String) {
        loginJobs.remove(providerId)?.cancel()
        stateFor(providerId).value = OAuthLoginState.Idle
    }

    override suspend fun switchCredentialType(providerId: String, type: ProviderCredentialType) {
        if (type == ProviderCredentialType.API_KEY) cancelLogin(providerId)
        // 等在途刷新写完再切换，避免它把已切回的 API Key 模式覆盖掉。
        refreshMutexes.getOrPut(providerId) { Mutex() }.withLock {
            repository.switchCredentialType(providerId, type)
        }
    }

    override suspend fun signOut(providerId: String) {
        cancelLogin(providerId)
        refreshMutexes.getOrPut(providerId) { Mutex() }.withLock {
            val config = repository.getProviderById(providerId)
            if (config?.credentialType == ProviderCredentialType.API_KEY && config.oauthAccountLabel == "OpenRouter" && config.oauthCredentialsCipher.isEmpty()) {
                repository.saveOpenRouterLogin(providerId, null)
            } else {
                store.clear(providerId)
            }
        }
        stateFor(providerId).value = OAuthLoginState.Idle
    }

    override suspend fun tokenSource(providerId: String): OAuthTokenSource {
        val credential = store.load(providerId)
            ?: throw OAuthReauthRequiredException("供应商 $providerId 尚未完成 OAuth 登录")
        val kind = credential.flow
            ?.let { runCatching { ProviderOAuthKind.valueOf(it) }.getOrNull() }
            ?: throw OAuthReauthRequiredException("OAuth 凭据缺少登录方式，需要重新登录")
        return CredentialTokenSource(providerId, kind, credential.accountLabel)
    }

    override suspend fun oauthKind(providerId: String): ProviderOAuthKind? = store.kind(providerId)

    override fun clientSecretConfigured(kind: ProviderOAuthKind): Boolean = secrets.has(kind)

    override fun setClientSecret(kind: ProviderOAuthKind, secret: String) = secrets.set(kind, secret)

    override fun clearClientSecret(kind: ProviderOAuthKind) = secrets.clear(kind)

    private inner class CredentialTokenSource(
        private val providerId: String,
        private val kind: ProviderOAuthKind,
        private val label: String?
    ) : OAuthTokenSource {
        override suspend fun accessToken(forceRefresh: Boolean): String =
            validAccessToken(providerId, kind, forceRefresh)

        override suspend fun extraHeaders(): Map<String, String> =
            requestHeaders(providerId, kind)

        override fun oauthKind(): ProviderOAuthKind = kind

        override fun accountLabel(): String? = label
    }

    private suspend fun validAccessToken(
        providerId: String,
        kind: ProviderOAuthKind,
        forceRefresh: Boolean
    ): String {
        val before = store.load(providerId)
        val mutex = refreshMutexes.getOrPut(providerId) { Mutex() }
        return mutex.withLock {
            val stored = store.load(providerId)
                ?: throw OAuthReauthRequiredException("供应商 $providerId 的 OAuth 凭据不存在")
            if (stored.needsReauth || stored.flow != kind.name || stored.accessToken.isBlank()) {
                throw OAuthReauthRequiredException("供应商 $providerId 的 OAuth 登录已失效，需要重新登录")
            }
            // 并发合并：等锁期间别的协程已刷新过，直接用新 token。
            if (forceRefresh && before != null && before.accessToken != stored.accessToken) {
                return@withLock stored.accessToken
            }
            val now = System.currentTimeMillis()
            val expiringSoon = stored.expiresAtMillis in 1 until (now + REFRESH_BUFFER_MS)
            if (!forceRefresh && !expiringSoon) return@withLock stored.accessToken

            val refreshed = try {
                createFlow(kind).refresh(stored)
            } catch (e: OAuthRefreshRejectedException) {
                // 保留旧凭据，只打标记；不自动删除。
                store.markNeedsReauth(providerId, stored.refreshToken)
                throw OAuthReauthRequiredException(
                    "供应商 $providerId 的 OAuth 登录已失效，需要重新登录：${e.message}",
                    e
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: OAuthException) {
                // 续期窗口内短暂断网不等于授权撤销。401 强刷时绝不回送已被拒绝的旧值。
                if (!forceRefresh && e.code == OAuthErrorCode.NETWORK && stored.expiresAtMillis > System.currentTimeMillis()) {
                    return@withLock stored.accessToken
                }
                throw e
            }
            val merged = refreshed.copy(
                flow = kind.name,
                accountLabel = refreshed.accountLabel ?: stored.accountLabel
            )
            store.save(providerId, merged)
            merged.accessToken
        }
    }

    private suspend fun requestHeaders(providerId: String, kind: ProviderOAuthKind): Map<String, String> {
        val credential = store.load(providerId)?.takeIf { it.flow == kind.name && !it.needsReauth }
            ?: throw OAuthReauthRequiredException("供应商 $providerId 尚未完成 OAuth 登录")
        return createFlow(kind).extraHeaders(credential)
    }

    private fun createFlow(kind: ProviderOAuthKind): OAuthFlow = when (kind) {
        ProviderOAuthKind.CLAUDE -> ClaudeOAuthFlow(context, secrets, http)
        ProviderOAuthKind.OPENAI_CODEX -> OpenAICodexOAuthFlow(context, secrets, http)
        ProviderOAuthKind.GEMINI -> GeminiOAuthFlow(context, secrets, http)
        ProviderOAuthKind.XAI -> XAIOAuthFlow(context, secrets, http)
        ProviderOAuthKind.KIMI -> KimiOAuthFlow(context, secrets, http)
        ProviderOAuthKind.GITHUB_COPILOT -> GitHubCopilotOAuthFlow(context, secrets, http)
        ProviderOAuthKind.OPENROUTER -> OpenRouterOAuthFlow(context, secrets, http)
        ProviderOAuthKind.ANTIGRAVITY -> AntigravityOAuthFlow(context, secrets, http)
    }
}
