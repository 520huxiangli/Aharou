package com.aharou.feature.agent.presentation.component

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageSelectionTest {
    @Test fun holdingBeforeLongPressDoesNotPinTheList() {
        val pause = MessageSelectionPause()
        assertFalse(pause.canFollow(pointerDown = true))
        assertTrue(pause.canFollow(pointerDown = false))
    }

    @Test fun selectionSurvivesFingerUpAndNestedScrolling() {
        val pause = MessageSelectionPause()
        pause.select()
        assertFalse(pause.canFollow(false))
        pause.onScrollSettled(movedOuter = false, atBottom = true)
        assertFalse(pause.canFollow(false))
        pause.onScrollSettled(movedOuter = true, atBottom = false)
        assertFalse(pause.canFollow(false))
        pause.onScrollSettled(movedOuter = true, atBottom = true)
        assertTrue(pause.canFollow(false))
    }

    @Test fun explicitReturnResumesOnlyAfterFingerUp() {
        val pause = MessageSelectionPause()
        pause.select()
        pause.resume()
        assertFalse(pause.canFollow(true))
        assertTrue(pause.canFollow(false))
    }

    @Test fun staleSelectAllDoesNotInvalidateNewSelection() {
        val menu = SelectionMenuGuard()
        menu.begin()
        val stale = requireNotNull(menu.invalidRevision())
        assertTrue(menu.stillInvalid(stale))
        menu.begin()
        assertFalse(menu.stillInvalid(stale))
        menu.copyAvailable()
        assertNull(menu.invalidRevision())
        menu.begin()
        assertNotNull(menu.invalidRevision())
    }

    @Test fun copyAppearingInSameFrameCancelsReset() {
        val menu = SelectionMenuGuard()
        menu.begin()
        val revision = requireNotNull(menu.invalidRevision())
        menu.copyAvailable()
        assertFalse(menu.stillInvalid(revision))
    }
}
