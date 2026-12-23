package com.aharou.feature.agent.domain.workflow

import com.aharou.feature.agent.domain.model.AgentImage
import com.aharou.feature.agent.domain.model.AgentMessage
import com.aharou.feature.agent.domain.model.AgentMode
import com.aharou.feature.agent.domain.tool.ToolCall
import com.aharou.feature.workspace.domain.FileAccessProvider
import com.aharou.feature.workspace.domain.PathHomeResolver
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class TurnCheckpointTest {
    private val files = mockk<FileAccessProvider>(relaxed = true)
    private val paths = mockk<PathHomeResolver>().also { every { it.aharouRoot() } returns "/fixture" }
    private val planner = ContextTrimPlanner(files, paths)
    private val cache = TurnCache<TrimCheckpoint>()
    private val scope = TurnScope("session", "provider", "model")
    private val reuse = TrimReuse(cache, scope, 10_000, 90, 6000, true)

    @Test fun modeReminderFollowsScopeTextAndReenable() {
        val reminders = ModeReminderCache()
        fun take(root: String, text: String?) = reminders.take("s", root, AgentMode.PLAN, text)
        assertEquals("one", take("a", "one"))
        assertNull(take("a", "one"))
        assertEquals("two", take("a", "two"))
        assertEquals("two", take("b", "two"))
        assertEquals("two", take("a", "two"))
        assertNull(take("a", null))
        assertEquals("two", take("a", "two"))
        assertNull(reminders.take("s", "a", AgentMode.BUILD, null))
        assertEquals("two", take("a", "two"))
    }

    private fun assistant(id: String) = AgentMessage.AssistantMessage(id = id, content = "answer", reasoning = "汉".repeat(500))

    @Test fun lastProtectedIterationsAreNeverIncludedInTheCut() {
        for (keep in listOf(1, 3)) {
            val history = List(keep + 1) { assistant("a$it") }
            val plan = planner.planTrim(history, 1, true, "", emptyList(), keep)
            assertEquals("a0", plan.keys.reasoning)
            assertEquals("", (plan.messages.first() as AgentMessage.AssistantMessage).reasoning)
            for (i in 1..keep) assertSame(history[i], plan.messages[i])
            assertTrue(history[0].reasoning.isNotEmpty())
        }
    }

    @Test fun unfinishedAndSignedHistoryRemainProtected() {
        val signed = assistant("signed").copy(signature = "sig")
        val pending = assistant("pending").copy(toolCalls = listOf(ToolCall("t", "readFile", emptyMap())))
        val history = listOf(signed, pending) + List(4) { assistant("new$it") }
        val plan = planner.planTrim(history, 1, true, "", emptyList(), 3)
        assertFalse(plan.changed)
        assertSame(history, plan.messages)
    }

    @Test fun appendedHistoryReusesOnlyVerifiedPrefixAndRegeneratesReferences() {
        val call = assistant("old").copy(toolCalls = listOf(ToolCall("t", "search", emptyMap())))
        val output = AgentMessage.ToolResultMessage(id = "t", toolName = "search", result = "大".repeat(15_000))
        val history = listOf(call, output) + List(3) { assistant("a$it") }
        val first = planner.planTrim(history, 6000, true, "", emptyList(), 3, reuse)
        assertTrue(first.after <= 6000)
        assertEquals("old", first.keys.shrink)
        val appended = history + AgentMessage.UserMessage(content = "next")
        val second = planner.planTrim(appended, 6000, true, "", emptyList(), 3, reuse)
        assertTrue(second.steps.any { it.startsWith("reuse(") })
        assertEquals(first.messages, second.messages.dropLast(1))
        assertSame(appended.last(), second.messages.last())
        assertNull(output.modelResult)
        assertEquals(output.result, (second.messages[1] as AgentMessage.ToolResultMessage).result)
        every { paths.aharouRoot() } returns "/changed"
        val fresh = planner.planTrim(appended, 6000, true, "", emptyList(), 3, reuse)
        assertTrue((fresh.messages[1] as AgentMessage.ToolResultMessage).modelResult!!.contains("/changed/"))
    }

    @Test fun changedPrefixPolicyOrScopeDiscardsCachedCuts() {
        val original = listOf(assistant("old"), assistant("tail"))
        val keys = original.map { it.id }
        reuse.remember(original, keys, intArrayOf(1, 0, 0))
        assertTrue(reuse.lookup(original, keys, 1)!!.contentEquals(intArrayOf(1, 0, 0)))
        assertNull(reuse.lookup(original, keys, 0))
        assertNull(reuse.lookup(original, keys.reversed(), 1))
        assertNull(reuse.lookup(listOf(original[0].copy(content = "edited")) + original[1], keys, 1))
        assertNull(TrimReuse(cache, scope, 9000, 90, 6000, true).lookup(original, keys, 1))
        assertNull(TrimReuse(cache, scope.copy(model = "new"), 10_000, 90, 6000, true).lookup(original, keys, 1))
        assertNull(TrimReuse(cache, scope.copy(session = "another"), 10_000, 90, 6000, true).lookup(original, keys, 1))
    }

    @Test fun rewindOfUntrimmedTailInvalidatesAStillReachableCut() {
        val original = List(7) { assistant("a$it") }
        val keys = original.map { it.id }
        reuse.remember(original, keys, intArrayOf(2, 0, 0))
        assertNull(reuse.lookup(original.dropLast(1), keys.dropLast(1), 3))
        val edited = original.dropLast(1) + original.last().copy(content = "edited")
        assertNull(reuse.lookup(edited, keys, 4))
        val appended = original + assistant("new")
        assertTrue(reuse.lookup(appended, keys + "new", 5)!!.contentEquals(intArrayOf(2, 0, 0)))
    }

    @Test fun fingerprintDoesNotLoadImageBytes() {
        val image = AgentImage.lazy("image/png", "/image") { error("unexpected image read") }
        historyDigest(listOf(AgentMessage.UserMessage(content = "hi", images = listOf(image))))
        assertFalse(image.isMaterialized)
    }
}
