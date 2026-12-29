package com.aharou.feature.agent.domain.suggestion

import com.aharou.R
import com.aharou.feature.agent.domain.tool.device.WeatherHandler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CareEventsTest {
    private val unknown = WeatherHandler.Forecast("Test", "2030-01-03", null, null, null, null, null, null, null)

    @Test fun noInventedWeatherFromMissingData() {
        assertTrue(weatherReasons(unknown).isEmpty())
        assertTrue(weatherReasons(unknown.copy(code = 1, rain = 20)).isEmpty())
        assertEquals(listOf(R.string.care_rain_chance), weatherReasons(unknown.copy(rain = 60)))
        assertEquals(listOf(R.string.care_storm, R.string.care_drop),
            weatherReasons(unknown.copy(code = 95, rain = 90, high = 8.0, previousHigh = 15.0)))
    }

    @Test fun quietHoursIncludeStartButExcludeEnd() {
        val prefs = CarePreferences()
        assertTrue(prefs.quiet(23))
        assertTrue(prefs.quiet(0))
        assertFalse(prefs.quiet(8))
        assertFalse(prefs.copy(quietEnd = 23).quiet(23))
        assertFalse(prefs.copy(quietEnd = 24).valid())
        assertFalse(prefs.copy(birthday = "02-30").valid())
    }

    @Test fun directRefusalOnly() {
        assertTrue(declinesCare("我对这些不感兴趣。"))
        assertTrue(declinesCare("别再推荐这些了"))
        assertFalse(declinesCare("如果我说我对这些不感兴趣，会怎样？"))
        assertFalse(declinesCare("我没有说我不感兴趣"))
    }

    @Test fun interestsAndReversibleTopicFiltering() {
        assertEquals("Kotlin", interestMatch("Kotlin updates", listOf("喜欢 Kotlin")))
        assertNull(interestMatch("Kotlin updates", listOf("不喜欢 Kotlin")))
        val item = Suggestion("1", "Kotlin 版本", "", "", source = "test", origin = "rss:demo", isNew = true)
        val feed = AboutYouSnapshot()
        val muted = CarePreferences(muted = setOf("Kotlin"))
        assertFalse(feed.canRemind(item, muted))
        assertTrue(feed.canRemind(item, muted.copy(muted = emptySet())))
        assertFalse(item.copy(origin = "calendar").mutedBy(muted.muted))
        assertFalse(feed.copy(localSeen = setOf("1")).canRemind(item, CarePreferences()))
        assertFalse(feed.copy(hiddenTopics = setOf(item.topicKey)).canRemind(item, CarePreferences()))
    }
}
