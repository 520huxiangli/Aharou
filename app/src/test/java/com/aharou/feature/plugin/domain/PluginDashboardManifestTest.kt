package com.aharou.feature.plugin.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginDashboardManifestTest {
    private val panel = """{"id":"usage","title":{"en":"Usage","default":"Stats"},"handler":"panel.stats"}"""
    private val toolbar = """{"id":"open","title":"Open","slot":"chat.input.toolbar","handler":"panel.open"}"""

    private fun parse(contributions: String, runtime: Boolean = true): ManifestParseResult =
        PluginManifestParser.parse(
            """{
                "manifestVersion":1,"id":"demo.stats","name":"Stats","publisher":"demo",
                "repository":"https://example.org/demo/stats","description":"Stats","version":"1.0.0",
                "license":"MIT","engines":{"pluginApi":"1.0.0"},
                ${if (runtime) """"runtime":{"type":"javascript","entry":"index.js"},""" else ""}
                "contributes":{$contributions}
            }"""
        )

    @Test fun panelAndToolbarAreCountedAndLocalized() {
        val result = parse(""""dashboards":[$panel],"uiEntries":[$toolbar]""") as ManifestParseResult.Success
        val ref = result.manifest.dashboards.single()
        assertEquals("Usage", ref.title.resolve("en-US"))
        assertEquals(2, result.manifest.contributionCount)
        assertEquals(PluginUiEntryKind.ACTION, result.manifest.uiEntries.single().kind)
        assertTrue(ref.refreshesOn("session"))
        assertTrue(ref.refreshesOn("done"))
        assertFalse(ref.refreshesOn("llm"))
    }

    @Test fun explicitRefreshReasonsReplaceDefaults() {
        val custom = panel.dropLast(1) + """, "refreshOn":["LLM"," manual "]}"""
        val result = parse(""""dashboards":[$custom]""") as ManifestParseResult.Success
        val ref = result.manifest.dashboards.single()
        assertTrue(ref.refreshesOn("llm"))
        assertTrue(ref.refreshesOn("manual"))
        assertFalse(ref.refreshesOn("done"))
    }

    @Test fun invalidDeclarationsAreRejected() {
        for (value in listOf("null", "[3]", "[\"unknown\"]", "[\"llm\",\"LLM\"]")) {
            val invalid = panel.dropLast(1) + """, "refreshOn":$value}"""
            assertTrue(parse(""""dashboards":[$invalid]""") is ManifestParseResult.Failure)
        }
        assertTrue(parse(""""dashboards":[$panel,$panel]""") is ManifestParseResult.Failure)
        assertTrue(parse(""""dashboards":[$panel,$panel,$panel]""") is ManifestParseResult.Failure)
        assertTrue(parse(""""dashboards":[$panel]""", runtime = false) is ManifestParseResult.Failure)
        val page = toolbar.replace("\"handler\":\"panel.open\"", "\"page\":\"ui.html\"")
        assertTrue(parse(""""uiEntries":[$page]""") is ManifestParseResult.Failure)
    }

    @Test fun legacyPagesRemainRuntimeOptional() {
        val result = parse("\"configPage\":\"index.html\"", runtime = false) as ManifestParseResult.Success
        assertTrue(result.manifest.dashboards.isEmpty())
        assertEquals(1, result.manifest.contributionCount)
    }
}
