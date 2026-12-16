package com.aharou.feature.settings.data.remote

import android.content.Context
import com.aharou.feature.auth.domain.OAuthTokenSource
import com.aharou.feature.auth.domain.ProviderOAuthKind
import com.aharou.feature.auth.domain.ProviderOAuthService
import com.aharou.feature.settings.domain.model.AIProviderConfig
import com.aharou.feature.settings.domain.model.ProviderCredentialType
import com.aharou.feature.settings.domain.model.ProviderType
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class AccountModelApiTest {
    private val config = AIProviderConfig(
        id = "fixture", name = "test", type = ProviderType.OPENAI, apiKey = "",
        baseUrl = "https://example.invalid", defaultModel = "test", useFullUrl = true,
        credentialType = ProviderCredentialType.OAUTH,
        customHeaders = mapOf("authorization" to "stale", "X-Api-Key" to "stale")
    )
    private val refresh = mutableListOf<Boolean>()
    private val requests = mutableListOf<Request>()

    private fun service(kind: ProviderOAuthKind, reply: (Int) -> Pair<Int, String>): ModelApiService {
        val source = object : OAuthTokenSource {
            override fun oauthKind() = kind
            override suspend fun accessToken(forceRefresh: Boolean): String {
                refresh.add(forceRefresh)
                return "fixture-${refresh.size}"
            }
        }
        val oauth = mockk<ProviderOAuthService>()
        coEvery { oauth.tokenSource(config.id) } returns source
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests.add(request)
            val (code, body) = reply(requests.size)
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code)
                .message("fixture").body(body.toResponseBody()).build()
        }.build()
        return ModelApiService(client, mockk<Context>(relaxed = true)).apply { oauthService = oauth }
    }

    @Test fun discoveryUsesAccountAndReturnsOnlyModelNames() = runTest {
        val api = service(ProviderOAuthKind.OPENAI_CODEX) {
            200 to """{"models":[{"slug":"m"}],"debug":"not-for-ui"}"""
        }
        val result = api.fetchModels(config).getOrThrow()
        assertEquals(listOf("m"), result.models)
        val request = requests.single()
        assertEquals("chatgpt.com", request.url.host)
        assertEquals("/backend-api/codex/models", request.url.encodedPath)
        assertEquals(listOf("Bearer fixture-1"), request.headers("Authorization"))
        assertNull(request.header("X-Api-Key"))
        assertTrue(result.debugInfo.requestHeaders.isEmpty())
        assertTrue(result.debugInfo.responseBody.isEmpty())
    }

    @Test fun unauthorizedRefreshesOnlyOnceWithoutExposingBody() = runTest {
        val api = service(ProviderOAuthKind.GITHUB_COPILOT) { 401 to "not-for-ui" }
        val result = api.testModel(config, "test")
        assertFalse(result.success)
        assertEquals(listOf(false, true), refresh)
        assertEquals(2, requests.size)
        assertEquals("https://api.githubcopilot.com/chat/completions", requests.last().url.toString())
        assertEquals("Bearer fixture-2", requests.last().header("Authorization"))
        assertFalse(result.toString().contains("not-for-ui"))
        assertTrue(result.requestHeaders.isEmpty())
    }

    @Test fun rateLimitDoesNotRefreshOrUseOldRelay() = runTest {
        val api = service(ProviderOAuthKind.XAI) { 429 to "busy" }
        assertEquals(429, api.testModel(config, "test").responseCode)
        assertEquals("https://api.x.ai/v1/chat/completions", requests.single().url.toString())
        assertEquals(listOf(false), refresh)
    }
}
