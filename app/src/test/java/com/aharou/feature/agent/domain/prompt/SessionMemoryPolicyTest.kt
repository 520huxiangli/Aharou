package com.aharou.feature.agent.domain.prompt

import android.content.Context
import android.content.SharedPreferences
import com.aharou.feature.agent.data.local.dao.ChatSessionDao
import com.aharou.feature.agent.data.local.entity.ChatSessionEntity
import com.aharou.feature.agent.domain.memory.Memory
import com.aharou.feature.agent.domain.memory.MemoryRepository
import com.aharou.feature.agent.domain.memory.MemoryScope
import com.aharou.feature.agent.domain.model.AgentContext
import com.aharou.feature.agent.domain.model.AgentMessage
import com.aharou.feature.agent.domain.workflow.RequestProjector
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionMemoryPolicyTest {
    private val context = mockk<Context>()
    private val dao = mockk<ChatSessionDao>()
    private val values = mutableMapOf<String, String>()
    private val policy: SessionMemoryPolicy

    init {
        val prefs = mockk<SharedPreferences>()
        val editor = mockk<SharedPreferences.Editor>(relaxed = true)
        every { context.getSharedPreferences(any(), Context.MODE_PRIVATE) } returns prefs
        every { prefs.getString(any(), null) } answers { values[firstArg<String>()] }
        every { prefs.edit() } returns editor
        every { editor.putString(any(), any()) } answers {
            values[firstArg<String>()] = secondArg<String>()
            editor
        }
        every { editor.remove(any()) } answers { values.remove(firstArg<String>()); editor }
        coEvery { dao.getById(any()) } answers {
            val id = firstArg<String>()
            ChatSessionEntity(id, id, 0, 0, parentId = if (id == "child") "root" else null)
        }
        policy = SessionMemoryPolicy(context, dao)
    }

    @Test fun settingsPersistButNamesAreProcessLocal() = runTest {
        assertEquals(SessionMemoryMode.NORMAL, policy.mode(null))
        policy.setMode("root", SessionMemoryMode.GLOBAL_ONLY)
        policy.recordInjection("root", listOf("global:fixture"))
        assertEquals(SessionMemoryMode.GLOBAL_ONLY, policy.observe("root").first())
        assertTrue(policy.lastInjection("child").first().isEmpty())
        val recreated = SessionMemoryPolicy(context, dao)
        assertEquals(SessionMemoryMode.GLOBAL_ONLY, recreated.effectiveMode("child"))
        assertTrue(recreated.lastInjection("root").first().isEmpty())
        recreated.setMode("child", SessionMemoryMode.PROJECT_ONLY)
        assertEquals(SessionMemoryMode.INDEPENDENT, recreated.effectiveMode("child"))
        recreated.setMode("root", SessionMemoryMode.NORMAL)
        assertEquals(SessionMemoryMode.PROJECT_ONLY, recreated.effectiveMode("child"))
    }

    @Test fun nonNormalModesNeverPermitWrites() {
        for (mode in SessionMemoryMode.entries.filterNot { it == SessionMemoryMode.NORMAL }) {
            for (action in listOf("save", "edit", "delete", "sync", "compact", "distill", "log", "fact", "mindstream", "undo", "core")) {
                assertFalse("$mode:$action", mode.permits(action, null, true))
            }
            assertEquals(mode.readsGlobal, mode.permits("core", null, false))
            for (action in listOf("list", "read", "search", "stats", "recall_test")) {
                assertEquals(mode != SessionMemoryMode.INDEPENDENT, mode.permits(action, null, false))
                assertFalse(SessionMemoryMode.PROJECT_ONLY.permits(action, MemoryScope.GLOBAL, false))
                assertFalse(SessionMemoryMode.GLOBAL_ONLY.permits(action, MemoryScope.PROJECT, false))
            }
        }
    }

    @Test fun prefixRecordsOnlyRenderedNamesAndNeverReusesAnotherScope() = runTest {
        val repository = mockk<MemoryRepository>(relaxed = true)
        val catalog = mockk<PromptFragmentCatalog>()
        every { catalog.disabledBlocks() } returns emptySet()
        val global = Memory("example", "summary", MemoryScope.GLOBAL, content = "private fixture")
        val huge = global.copy(name = "excluded", description = "x".repeat(MemoryPromptRenderer.MAX_INDEX_CHARS))
        every { repository.listMemoriesForPrompt("/test", "", allowedScope = MemoryScope.GLOBAL) } returns listOf(global, huge)
        every { repository.listMemoriesForPrompt("/test", "", allowedScope = MemoryScope.PROJECT) } returns
            listOf(global.copy(name = "project-item", scope = MemoryScope.PROJECT))
        val provider = SystemPromptProvider(
            context, mockk(), repository, mockk(), mockk(), mockk(), mockk(), mockk(), catalog,
            mockk(), dao, mockk(), mockk(), mockk(), policy
        )
        val ctx = AgentContext(null, null, "/test", null, sessionId = "child")
        val messages = listOf(AgentMessage.UserMessage(content = "fixture"))
        policy.setMode("root", SessionMemoryMode.GLOBAL_ONLY)
        assertTrue(provider.memoryPrefixBlock(ctx).orEmpty().contains("example"))
        assertTrue(policy.lastInjection("child").first().isEmpty())
        val projector = RequestProjector("system", emptyList(), true, false, mockk(), 0)
        val initial = projector.project(messages, provider.requestMemory(ctx))
        assertTrue(policy.lastInjection("child").first().isEmpty())
        provider.recordMemoryInjection(ctx, initial.injectedNames)
        assertEquals(listOf("global:example"), policy.lastInjection("child").first())
        val repeated = projector.project(initial.messages, provider.requestMemory(ctx))
        assertSame(initial.messages, repeated.messages)
        provider.recordMemoryInjection(ctx, repeated.injectedNames)
        assertTrue(policy.lastInjection("child").first().isEmpty())
        policy.setMode("root", SessionMemoryMode.PROJECT_ONLY)
        val project = projector.project(messages, provider.requestMemory(ctx))
        assertFalse((project.messages.single() as AgentMessage.UserMessage).content.contains("example"))
        provider.recordMemoryInjection(ctx, project.injectedNames)
        assertEquals(listOf("project:project-item"), policy.lastInjection("child").first())
        policy.setMode("root", SessionMemoryMode.INDEPENDENT)
        val independent = projector.project(messages, provider.requestMemory(ctx))
        assertSame(messages, independent.messages)
        provider.recordMemoryInjection(ctx, independent.injectedNames)
        assertTrue(policy.lastInjection("child").first().isEmpty())
        verify(exactly = 2) { repository.listMemoriesForPrompt(any(), any(), any(), any()) }
    }
}
