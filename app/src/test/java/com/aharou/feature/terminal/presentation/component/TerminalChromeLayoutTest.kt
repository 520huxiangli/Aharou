package com.aharou.feature.terminal.presentation.component

import com.termux.view.TerminalView
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 终端页在键盘弹起时是否收起顶栏与标签栏。
 *
 * 横屏手机键盘弹起后可用高度只剩一百多 dp，固定开销会把终端内容区压到 0 高，
 * 输入与回车都失效；判定只看「键盘弹起后剩余高度」。
 */
class TerminalChromeLayoutTest {

    @Test
    fun noIme_keepsChrome() {
        assertFalse(shouldCollapseTerminalChrome(screenHeightDp = 400, imeHeightDp = 0f))
    }

    @Test
    fun landscapeWithKeyboard_collapsesChrome() {
        // 横屏常见：屏幕高 400dp、键盘占 280dp，剩余 120dp 装不下固定开销。
        assertTrue(shouldCollapseTerminalChrome(screenHeightDp = 400, imeHeightDp = 280f))
    }

    @Test
    fun portraitWithKeyboard_keepsChrome() {
        // 竖屏：屏幕高 800dp、键盘占 300dp，剩余 500dp 够用。
        assertFalse(shouldCollapseTerminalChrome(screenHeightDp = 800, imeHeightDp = 300f))
    }

    @Test
    fun remainingExactlyThreshold_keepsChrome() {
        assertFalse(shouldCollapseTerminalChrome(screenHeightDp = 600, imeHeightDp = 280f))
    }

    @Test
    fun remainingJustBelowThreshold_collapsesChrome() {
        assertTrue(shouldCollapseTerminalChrome(screenHeightDp = 599, imeHeightDp = 280f))
    }
}

class TerminalSearchJumpTest {
    @Test
    fun historySearch_redrawsWithoutResettingScrollback() {
        val view = mockk<TerminalView>(relaxUnitFun = true)
        SearchMatch(49, 100, "hit").showIn(view, visibleRows = 20, historyRows = 80)
        SearchMatch(0, 100, "hit").showIn(view, visibleRows = 20, historyRows = 80)
        SearchMatch(99, 100, "hit").showIn(view, visibleRows = 20, historyRows = 80)
        verifyOrder {
            view.topRow = -40
            view.invalidate()
            view.topRow = -80
            view.invalidate()
            view.topRow = 0
            view.invalidate()
        }
        verify(exactly = 0) { view.onScreenUpdated() }
    }
}
