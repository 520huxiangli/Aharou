package com.aharou.feature.agent.domain.tool

import com.aharou.feature.agent.domain.tool.vdisplay.ScreenActionSemantics
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenActionSemanticsTest {

    @Test
    fun tapTargetDescriptionIsSensitiveForIrreversibleActions() {
        assertTrue(ScreenActionSemantics.assess("红色的删除按钮").isSensitive)
        assertTrue(ScreenActionSemantics.assess("Pay now").isSensitive)
    }

    @Test
    fun ordinaryTapTargetDescriptionRemainsNonSensitive() {
        assertFalse(ScreenActionSemantics.assess("打开设置").isSensitive)
    }
}
