package com.aharou.feature.git.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class CloneProgressParserTest {

    @Test
    fun parse_remoteCountingAndCompressing_returnsIndeterminatePhase() {
        val counting = CloneProgressParser.parse("remote: Counting objects: 100% (512/512), done.")
        assertEquals(CloneProgress(percent = null, phase = ClonePhase.COUNTING), counting)

        val compressing = CloneProgressParser.parse("remote: Compressing objects: 42% (100/238)")
        assertEquals(CloneProgress(percent = null, phase = ClonePhase.COMPRESSING), compressing)
    }

    @Test
    fun parse_receivingObjects_extractsBytesAndSpeed() {
        val line = "Receiving objects:  62% (1000/1612), 88.53 MiB | 4.21 MiB/s"
        val p = CloneProgressParser.parse(line)
        assertNotNull(p)
        assertEquals(ClonePhase.RECEIVING, p!!.phase)
        assertEquals(2 + 62 * 66 / 100, p.percent)
        assertEquals((88.53 * 1024 * 1024).toLong(), p.receivedBytes)
        assertEquals((4.21 * 1024 * 1024).toLong(), p.speedBytesPerSec)
    }

    @Test
    fun parse_resolvingAndCheckout_mapToWeightedRange() {
        val resolving = CloneProgressParser.parse("Resolving deltas: 50% (100/200)")
        assertEquals(ClonePhase.RESOLVING, resolving!!.phase)
        assertEquals(68 + 50 * 14 / 100, resolving.percent)

        val checkoutMid = CloneProgressParser.parse("Checking out files: 50% (500/1000)")
        assertEquals(ClonePhase.CHECKOUT, checkoutMid!!.phase)
        assertEquals(82 + 50 * 18 / 100, checkoutMid.percent)

        val checkoutDone = CloneProgressParser.parse("Updating files: 100% (1000/1000), done.")
        assertEquals(ClonePhase.DONE, checkoutDone!!.phase)
        assertEquals(100, checkoutDone.percent)
    }

    @Test
    fun parse_unrelatedLine_returnsNull() {
        assertNull(CloneProgressParser.parse("Cloning into '.'..."))
    }
}
