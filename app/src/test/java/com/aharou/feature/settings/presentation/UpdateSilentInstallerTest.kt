package com.aharou.feature.settings.presentation

import com.aharou.feature.agent.domain.shell.SHELL_EXIT_TIMEOUT
import com.aharou.feature.agent.domain.shell.ShellCommandResult
import com.aharou.feature.settings.data.repository.checkDue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateSilentInstallerTest {
    @Test fun checkIntervalsAreElapsedTimeNotCalendarDays() {
        val start = 86_399_000L
        assertTrue(checkDue(start, 0L, false))
        assertFalse(checkDue(start + 7199999, start, false))
        assertTrue(checkDue(start + 7200000, start, false))
        assertFalse(checkDue(start + 299999, start, true))
        assertTrue(checkDue(start + 300000, start, true))
        assertTrue(checkDue(start - 1, start, false))
    }

    @Test fun stagesBeforeInstallationAndOnlyPassesTheFileThroughStdin() {
        val cmd = stagedUpdateCommand("/storage/emulated/0/A'B.apk", "a".repeat(64))
        assertTrue(cmd.contains("mktemp -d /data/local/tmp/aharou-update."))
        assertTrue(cmd.contains("cp '/storage/emulated/0/A'\"'\"'B.apk'"))
        assertTrue(cmd.indexOf("trap ") < cmd.indexOf("cp "))
        assertTrue(cmd.indexOf("sha256sum") < cmd.indexOf("pm install"))
        assertEquals("pm install -r -S \"\$size\" < \"\$apk\"", cmd.lineSequence().last())
    }

    @Test fun installRequiresExplicitSuccessAndCleanExit() {
        assertNull(installFailure(ShellCommandResult("Performing Streamed Install\nSuccess\n", 0)))
        assertEquals("PM_EXIT_255", installFailure(ShellCommandResult("Success", 255)))
        assertEquals("PM_EXIT_0", installFailure(ShellCommandResult("Failure", 0)))
        assertEquals("INSTALL_TIMEOUT", installFailure(ShellCommandResult("timeout", SHELL_EXIT_TIMEOUT)))
    }

    @Test fun reportsOnlyRecognizedFailureCode() {
        assertEquals("INSTALL_FAILED_UPDATE_INCOMPATIBLE", installFailure(ShellCommandResult(
            "Failure [INSTALL_FAILED_UPDATE_INCOMPATIBLE: private diagnostic]", 1
        )))
        assertEquals("APK_COPY", installFailure(ShellCommandResult("private path", 72)))
        assertEquals("APK_SHA256", installFailure(ShellCommandResult("", 74)))
    }
}
