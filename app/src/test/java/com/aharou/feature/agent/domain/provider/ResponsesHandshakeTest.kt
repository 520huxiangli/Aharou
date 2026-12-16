package com.aharou.feature.agent.domain.provider

import com.aharou.feature.agent.data.remote.openai.OpenAIApi
import com.aharou.feature.agent.domain.model.AgentMessage
import com.aharou.feature.auth.domain.OAuthReauthRequiredException
import io.mockk.mockk
import java.net.SocketTimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class ResponsesHandshakeTest {
    @Test fun onlyUnsupportedUpgradeFallsBack() = runTest {
        for (code in listOf(404, 405, 426, 501)) {
            val result = initialResponsesSocket<Unit> { throw WebSocketHandshakeException(code, "") }
            assertNull(result)
        }
        val errors = listOf(400, 401, 403, 408, 429, 500, 502, 503, 504, 1006).map {
            WebSocketHandshakeException(it, "")
        } + listOf(SocketTimeoutException(), CancellationException("cancelled"))
        for (error in errors) {
            val actual = runCatching { initialResponsesSocket<Unit> { throw error } }.exceptionOrNull()
            assertSame(error, actual)
        }
    }

    @Test fun failureAfterOpeningCannotSelectHttp() = runTest {
        var sent = 0
        var fallback = 0
        val failure = WebSocketHandshakeException(405, "")
        val result = runCatching {
            val send = initialResponsesSocket<() -> Unit> { { sent++; throw failure } }
            if (send == null) fallback++ else send()
        }
        assertSame(failure, result.exceptionOrNull())
        assertEquals(1, sent)
        assertEquals(0, fallback)
    }

    @Test fun accountHandshakeUsesTheProviderAndNotAnOldCustomHeader() = runTest {
        val adapter = OpenAIAdapter(mockk<OpenAIApi>()).apply {
            credentialMode = CredentialMode.OAUTH
            baseUrl = "https://example.invalid/"
            useResponseApi = true
            customHeaders = mapOf("authorization" to "obsolete")
            oauthTokenProvider = { "fixture" }
            oauthHeaderProvider = { mapOf("X-Fixture" to "present") }
        }
        val request = adapter.webSocketRequest()
        assertEquals(listOf("Bearer fixture"), request.headers("Authorization"))
        assertEquals("present", request.header("X-Fixture"))
        assertEquals("/v1/responses", request.url.encodedPath)
    }

    @Test fun accountInstructionsStaySeparateOnHttpSocketAndFullFallback() {
        val adapter = OpenAIAdapter(mockk<OpenAIApi>()).apply {
            credentialMode = CredentialMode.OAUTH
            useResponseApi = true
        }
        val first = listOf(AgentMessage.UserMessage(content = "one"))
        val next = first + AgentMessage.UserMessage(content = "two")
        val http = adapter.buildResponsesRequest("guide", next, emptyList(), null, stream = true)
        val initial = adapter.prepareResponsesSocketRequest("guide", first, emptyList(), null, false)
        adapter.responsesWebSocket.previousResponseId = "previous"
        adapter.responsesWebSocket.submittedMessages = first
        val delta = adapter.prepareResponsesSocketRequest("guide", next, emptyList(), null, false)
        val fallback = delta.asFullRequest()
        for (request in listOf(http, initial.request, delta.request, fallback.request)) {
            assertEquals("guide", request["instructions"])
            assertFalse(request["input"].toString().contains("guide"))
        }
        assertEquals(1, (delta.request["input"] as List<*>).size)
        assertEquals(http["input"], fallback.request["input"])
        assertFalse(fallback.request.containsKey("previous_response_id"))
    }

    @Test fun transientFailureAndCancellationDoNotBecomeReauth() = runTest {
        val adapter = OpenAIAdapter(mockk<OpenAIApi>()).apply { credentialMode = CredentialMode.OAUTH }
        for (failure in listOf(SocketTimeoutException(), CancellationException("stop"))) {
            adapter.oauthTokenProvider = { throw failure }
            assertSame(failure, runCatching { adapter.oauthAccessToken() }.exceptionOrNull())
        }
        adapter.oauthTokenProvider = { throw OAuthReauthRequiredException("expired") }
        assertTrue(runCatching { adapter.oauthAccessToken() }.exceptionOrNull() is OAuthLoginRequiredException)
    }
}
