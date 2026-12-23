package com.aharou.feature.editor.lsp

import com.aharou.feature.agent.domain.container.CommandEngine
import com.aharou.feature.agent.domain.container.CommandResult
import com.aharou.feature.workspace.domain.FileAccessProvider
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class LanguageServerInstallerTest {
    private val engine = mockk<CommandEngine>()
    private val installer = LanguageServerInstaller(engine, mockk<FileAccessProvider>(relaxed = true))

    @Test
    fun luaFallbackUsesOfficialAssetDigestsBeforeExtractionAndOnlyWarns() = runBlocking {
        var script = ""
        coEvery { engine.runCommandSyncIfReady(any(), null, any()) } answers {
            val command = firstArg<String>()
            if (command.startsWith("set -e")) {
                script = command
                CommandResult("LSP SHA-256 verification failed", 0)
            } else CommandResult("", 1)
        }
        val result = installer.install(LanguageExtension.LUA)
        assertTrue(result.success)
        assertTrue(result.output.contains("verification failed"))
        val expected = mapOf(
            "linux-arm64" to "abd2572e8fc929dc838a81ffb8473c5bce0bf39bfe8edb4b120b3b623176ce83",
            "linux-x64" to "e9235d2d72ef55bc41cf8c99cda2ed64777682024b4bb81f5dea425060c5cbb8"
        )
        for ((arch, digest) in expected) {
            assertTrue(script.contains("$arch) asset=\"lua-language-server-3.19.1-$arch.tar.gz\"; digest='$digest'"))
        }
        assertTrue(script.contains("linux-armhf.tar.gz\"; digest=''"))
        assertTrue(script.contains("sha256sum -c - || echo"))
        assertTrue(script.contains("metadata or verifier unavailable"))
        assertTrue(script.indexOf("sha256sum -c -") < script.indexOf("tar -xzf"))
    }

    @Test
    fun sameExtensionWaitsThroughPostInstallProbeAndCancelledWaiterDoesNotInstall() = runBlocking {
        val probeStarted = CompletableDeferred<Unit>()
        val releaseProbe = CompletableDeferred<Unit>()
        val calls = CopyOnWriteArrayList<String>()
        coEvery { engine.runCommandSyncIfReady(any(), null, any()) } coAnswers {
            when (val command = firstArg<String>()) {
                "command -v apk" -> CommandResult("/bin/apk", 0)
                "apk add --no-cache lua-language-server" -> {
                    calls.add("install")
                    CommandResult("", 0)
                }
                "command -v lua-language-server" -> {
                    probeStarted.complete(Unit)
                    releaseProbe.await()
                    calls.add("probe")
                    CommandResult("/bin/lua-language-server", 0)
                }
                "apk info -v lua-language-server" -> CommandResult("lua-language-server-3.19.1", 0)
                else -> error("Unexpected command: $command")
            }
        }
        withTimeout(10_000) {
            val first = async { installer.install(LanguageExtension.LUA) }
            probeStarted.await()
            val cancelled = async(start = CoroutineStart.UNDISPATCHED) { installer.install(LanguageExtension.LUA) }
            val second = async(start = CoroutineStart.UNDISPATCHED) { installer.install(LanguageExtension.LUA) }
            cancelled.cancelAndJoin()
            assertFalse(second.isCompleted)
            assertEquals(listOf("install"), calls.toList())
            releaseProbe.complete(Unit)
            assertTrue(first.await().success)
            assertTrue(second.await().success)
            assertEquals(listOf("install", "probe", "install", "probe"), calls.toList())
        }
    }
}
