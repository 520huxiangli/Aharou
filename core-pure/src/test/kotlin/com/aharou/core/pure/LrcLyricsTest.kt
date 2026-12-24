package com.aharou.core.pure

import org.junit.Assert.assertEquals
import org.junit.Test

class LrcLyricsTest {
    @Test
    fun parsesMultipleTimestampsOffsetAndEnhancedWordTags() {
        val raw = "\uFEFF[ti:Song]\r\n[offset:-500]\r\n[00:01.5][00:10.25]Hello\r\n" +
            "[00:05.123]<00:05.123>逐<00:05.600>字\r\n[ar:Artist]\r\n\r\n"
        assertEquals(
            listOf(
                LyricLine(2_000, "Hello"),
                LyricLine(5_623, "逐字"),
                LyricLine(10_750, "Hello"),
            ),
            LrcLyrics.parse(raw),
        )
    }

    @Test
    fun plainTextSpreadsAcrossKnownOrUnknownDuration() {
        val lines = LrcLyrics.parse("第一句\n\n[ti:x]\n第二句\n第三句", fallbackDurationMs = 9_000)
        assertEquals(listOf(LyricLine(0, "第一句"), LyricLine(3_000, "第二句"), LyricLine(6_000, "第三句")), lines)
        val unknown = LrcLyrics.parse("a\nb")
        assertEquals(listOf(LyricLine(0, "a"), LyricLine(3_000, "b")), unknown)
        assertEquals(emptyList<LyricLine>(), LrcLyrics.parse(""))
    }

    @Test
    fun activeLineIndexHandlesBeforeFirstDuplicatesAndEnd() {
        val lines = listOf(LyricLine(1_000, "a"), LyricLine(2_000, "b"), LyricLine(2_000, "c"), LyricLine(5_000, "d"))
        assertEquals(-1, LrcLyrics.activeLineIndex(lines, 999))
        assertEquals(0, LrcLyrics.activeLineIndex(lines, 1_000))
        assertEquals(2, LrcLyrics.activeLineIndex(lines, 3_500))
        assertEquals(3, LrcLyrics.activeLineIndex(lines, 60_000))
        assertEquals(-1, LrcLyrics.activeLineIndex(emptyList(), 0))
    }
}
