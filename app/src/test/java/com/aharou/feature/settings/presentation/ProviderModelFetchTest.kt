package com.aharou.feature.settings.presentation

import com.aharou.feature.settings.domain.model.AIProviderConfig
import com.aharou.feature.settings.domain.model.ProviderType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ProviderModelFetchTest {
    private val provider = AIProviderConfig(
        id = "a", name = "A", type = ProviderType.OPENAI, apiKey = "", baseUrl = "", defaultModel = ""
    )

    @Test fun `关闭后重开同一供应商时迟到的响应不能参与对齐`() = runTest {
        val first = ProviderModelFetch(provider.id, false)
        val release = CompletableDeferred<Unit>()
        first.start(this, provider) {
            withContext(NonCancellable) { release.await() }
            FetchState.Success(listOf("old"))
        }
        runCurrent()
        assertSame(FetchState.Loading, first.state.value)
        first.close()
        val next = ProviderModelFetch(provider.id, false)
        next.start(this, provider) { FetchState.Success(listOf(" new ")) }
        runCurrent()
        release.complete(Unit)
        runCurrent()
        first.start(this, provider) { error("已关闭的弹窗不应重新发起请求") }
        assertSame(FetchState.Idle, first.state.value)
        assertTrue(first.staleModels(provider.id, listOf("new")).isEmpty())
        assertEquals(listOf("old"), next.staleModels(provider.id, listOf("new", "old")))
    }

    @Test fun `其他供应商和演示不能发出请求或删模型`() = runTest {
        val dialog = ProviderModelFetch(provider.id, false)
        val other = provider.copy(id = "b")
        dialog.start(this, other) { error("供应商不匹配") }
        assertSame(FetchState.Idle, dialog.state.value)
        dialog.start(this, provider) { FetchState.Success(listOf("a-model")) }
        runCurrent()
        assertTrue(dialog.staleModels(other.id, listOf("b-model")).isEmpty())
        val demo = ProviderModelFetch(provider.id, true)
        demo.start(this, provider) { error("演示不应请求模型") }
        assertEquals(FetchState.Success(listOf(ONBOARDING_DEMO_MODEL)), demo.state.value)
        assertTrue(demo.staleModels(provider.id, listOf("a-model")).isEmpty())
    }

    @Test fun `同一弹窗重试后忽略旧结果且空列表和失败不参与对齐`() = runTest {
        val dialog = ProviderModelFetch(provider.id, false)
        val release = CompletableDeferred<Unit>()
        dialog.start(this, provider) {
            withContext(NonCancellable) { release.await() }
            FetchState.Success(listOf("old"))
        }
        runCurrent()
        dialog.start(this, provider) { FetchState.Success(listOf(" ")) }
        runCurrent()
        release.complete(Unit)
        runCurrent()
        assertEquals(FetchState.Success(listOf(" ")), dialog.state.value)
        assertTrue(dialog.staleModels(provider.id, listOf("new")).isEmpty())
        dialog.start(this, provider) { FetchState.Error("offline") }
        runCurrent()
        assertTrue(dialog.staleModels(provider.id, listOf("new")).isEmpty())
    }
}
