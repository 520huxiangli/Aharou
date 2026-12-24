package com.aharou.feature.plugin.runtime

import com.aharou.feature.agent.data.local.dao.SessionDashboardUsage
import com.aharou.feature.plugin.domain.LocalizedText
import com.aharou.feature.plugin.domain.PluginDashboardRef
import com.aharou.feature.plugin.presentation.PluginPanelState
import com.aharou.feature.settings.domain.model.ActionButtonElement
import com.aharou.feature.settings.domain.model.AdaptiveCardRoot
import com.aharou.feature.settings.domain.model.DashboardContext
import com.aharou.feature.settings.domain.model.InputTextElement
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginDashboardServiceTest {
    private val title = LocalizedText.single("Usage")
    private val target = PluginPanelTarget(
        "demo.stats", "rev", "usage", title, "stats.render",
        PluginDashboardRef("usage", title, "stats.render")
    )
    private val context = DashboardContext(
        sessionId = "one", refreshReason = "session", buttonTitle = "private", inputs = mapOf("other" to "private")
    )
    private val usage = SessionDashboardUsage(2, 20, 830, 32.5, 4.0, 58, 13, 120, 25, 6)
    private val cardText = """{"type":"AdaptiveCard","body":[
        {"type":"Container","items":[{"type":"Input.Text","id":"comment","value":"default"},
         {"type":"Input.Number","id":"count","value":3}]},
        {"type":"ActionSubmit","title":"Send","id":"post"},
        {"type":"ActionButton","title":"Save","id":"save","actionType":"submit"}
    ]}"""

    @Test fun panelContextIsAllowlistedAndUsesFullSessionCounts() {
        val render = panelArguments(target, context, usage, null, null)
        val data = render.getValue("context").jsonObject
        assertEquals(JsonPrimitive("render"), render["kind"])
        assertEquals(JsonPrimitive(58), data["messageCount"])
        assertEquals(JsonPrimitive(13), data["userTurnCount"])
        assertEquals(JsonPrimitive(32.5), data["avgTtfbMillis"])
        assertEquals(JsonPrimitive(6), data["lastCachedTokens"])
        assertFalse(render.toString().contains("private"))
        assertFalse("formValues" in render)
    }

    @Test fun submitsCurrentFieldsOnlyWithDefaultsAndNumericTypes() {
        val card = requireNotNull(parsePanelResult(JsonPrimitive(cardText), false).card)
        val buttons = card.body.filterIsInstance<ActionButtonElement>()
        assertEquals(listOf("post", "save"), buttons.map { it.id })
        assertTrue(buttons.all { it.actionType == "submit" })
        val values = card.panelFormValues(mapOf("comment" to "hello", "absent" to "private"))
        assertEquals(Json.parseToJsonElement("""{"comment":"hello","count":3}"""), values)
        val args = panelArguments(target, context, usage, "post", values)
        assertEquals(JsonPrimitive("action"), args["kind"])
        assertEquals(JsonPrimitive("post"), args["action"]?.jsonObject?.get("id"))
        assertEquals(values, args["formValues"])
    }

    @Test fun toolbarAcceptsBareOrWrappedCardsAndLegacyMessages() {
        val direct = parsePanelResult(Json.parseToJsonElement(cardText), true)
        val wrapped = parsePanelResult(Json.parseToJsonElement("""{"message":"ok","card":$cardText}"""), true)
        assertEquals(direct.card, wrapped.card)
        assertEquals("ok", wrapped.message)
        assertEquals("ok", parsePanelResult(Json.parseToJsonElement("""{"message":"ok"}"""), true).message)
        val args = panelArguments(target.copy(dashboard = null), context, null, "save", requireNotNull(direct.card).panelFormValues(emptyMap()))
        assertEquals(JsonPrimitive("chat.input.toolbar"), args["slot"])
        assertEquals(JsonPrimitive("one"), args["sessionId"])
        assertFalse("context" in args)
        assertFalse(args.toString().contains("private"))
    }

    @Test fun refreshAndFailureKeepTheCardAndOtherSessionsAreIsolated() = runBlocking {
        val service = mockk<PluginDashboardService>()
        val card = AdaptiveCardRoot(body = listOf(InputTextElement("field")))
        val response = CompletableDeferred<PluginPanelResult>()
        coEvery { service.invoke(target, any(), null, null, any()) } returns PluginPanelResult(card, null)
        coEvery { service.invoke(target, any(), null, card, any()) } coAnswers { response.await() }
        val one = PluginPanelState("one", target, this, service)
        val two = PluginPanelState("two", target, this, service)
        one.refresh(context, "session")
        two.refresh(context, "session")
        yield()
        one.edit("field", "unsent")
        one.refresh(context, "manual")
        yield()
        assertTrue(one.busy)
        assertEquals(card, one.card)
        assertEquals(null, two.card)
        assertTrue(two.inputs.isEmpty())
        response.completeExceptionally(IllegalStateException())
        yield()
        assertTrue(one.failed)
        assertFalse(one.busy)
        assertEquals(card, one.card)
        assertEquals("unsent", one.inputs["field"])
    }
}
