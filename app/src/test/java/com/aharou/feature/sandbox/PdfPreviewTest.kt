package com.aharou.feature.sandbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PdfPreviewTest {
    @Test
    fun regularPagePreservesAspectRatioAndReducedModeQuartersAllocation() {
        val page = PdfPageInfo(600, 800)
        assertEquals(PdfPageInfo(1200, 1600), page.renderSize(reduced = false))
        assertEquals(PdfPageInfo(600, 800), page.renderSize(reduced = true))
        assertEquals(0.75f, page.displayRatio, 0f)
    }

    @Test
    fun extremePagesCannotOverflowBitmapOrLayoutDimensions() {
        val pages = listOf(
            PdfPageInfo(1, Int.MAX_VALUE), PdfPageInfo(Int.MAX_VALUE, 1),
            PdfPageInfo(Int.MAX_VALUE, Int.MAX_VALUE), PdfPageInfo(15, 32), PdfPageInfo(1, 4)
        )
        for (page in pages) {
            assertTrue(page.displayRatio in 0.125f..8f)
            for (reduced in listOf(false, true)) {
                val size = page.renderSize(reduced)
                val maxBytes = (if (reduced) 3L else 12L) * 1024 * 1024
                assertTrue(size.width in 1..1200)
                assertTrue(size.height in 1..2560)
                assertTrue(size.width.toLong() * size.height * 4 <= maxBytes)
            }
        }
        assertEquals(PdfPageInfo(640, 2560), PdfPageInfo(1, 4).renderSize(reduced = false))
    }

    @Test(expected = IllegalArgumentException::class)
    fun zeroWidthRejectedBeforeScaling() {
        PdfPageInfo(0, 100)
    }

    @Test(expected = IllegalArgumentException::class)
    fun negativeHeightRejectedBeforeScaling() {
        PdfPageInfo(100, -1)
    }
}
