package com.aharou.feature.settings.presentation.component

import org.junit.Assert.assertEquals
import org.junit.Test

class AppPermissionsSectionTest {
    @Test
    fun permissionNotDeniedBeforeRequestsSystemPromptOnFirstTap() {
        assertEquals(
            RuntimePermissionAction.REQUEST,
            runtimePermissionAction(deniedBefore = false, shouldShowRationale = false)
        )
    }

    @Test
    fun permissionDeniedWithRationaleRequestsAgain() {
        assertEquals(
            RuntimePermissionAction.REQUEST,
            runtimePermissionAction(deniedBefore = true, shouldShowRationale = true)
        )
    }

    @Test
    fun permissionDeniedWithoutRationaleOpensSettings() {
        assertEquals(
            RuntimePermissionAction.OPEN_SETTINGS,
            runtimePermissionAction(deniedBefore = true, shouldShowRationale = false)
        )
    }
}
