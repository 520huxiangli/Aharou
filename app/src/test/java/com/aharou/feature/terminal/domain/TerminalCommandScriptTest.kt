package com.aharou.feature.terminal.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

class TerminalCommandScriptTest {
    private fun runScript(script: String, input: String = ""): Pair<Int, String> {
        assumeTrue(File("/bin/sh").canExecute())
        val process = ProcessBuilder("/bin/sh", "-c", script).redirectErrorStream(true).start()
        try {
            process.outputStream.bufferedWriter().use { it.write(input) }
            assertTrue(process.waitFor(5, TimeUnit.SECONDS))
            return process.exitValue() to process.inputStream.bufferedReader().use { it.readText() }
        } finally {
            process.destroyForcibly()
        }
    }

    @Test
    fun persistentCommand_preservesDirectoryAndExportForNextInput() {
        val script = terminalCommandScript("cd /\nexport TERM_TEST_VALUE='a b' # trailing comment", "/bin/sh")
        val (code, output) = runScript(script, "pwd\nprintf '%s\\n' \"\$TERM_TEST_VALUE\"\n")
        assertEquals(0, code)
        assertEquals(listOf("[command exited: 0]", "/", "a b"), output.trim().lines())
    }

    @Test
    fun oneShotCommand_reportsExplicitExitAfterMultilineOutput() {
        val script = terminalCommandScript("cat <<'EOF'\nfirst\nEOF\nprintf second\nexit 17")
        val (code, output) = runScript(script)
        assertEquals(17, code)
        assertEquals("first\nsecond\n[command exited: 17]\n", output)
    }

    @Test
    fun oneShotCommand_reportsErrexitWithoutRunningLaterLines() {
        val (code, output) = runScript(terminalCommandScript("set -e\nfalse\necho unreachable"))
        assertEquals(1, code)
        assertEquals("[command exited: 1]", output.trim())
    }
}
