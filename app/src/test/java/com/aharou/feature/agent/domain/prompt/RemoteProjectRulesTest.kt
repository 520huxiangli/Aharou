package com.aharou.feature.agent.domain.prompt

import com.aharou.feature.agent.domain.container.ActiveRemoteConnectionResolver
import com.aharou.feature.agent.domain.container.ContainerInstaller
import com.aharou.feature.agent.domain.container.ContainerProfile
import com.aharou.feature.agent.domain.container.ContainerProfileResolver
import com.aharou.feature.agent.domain.container.RemoteConnectionConfig
import com.aharou.feature.agent.domain.container.RemoteSshConnection
import com.aharou.feature.agent.domain.container.RootfsSource
import com.aharou.feature.agent.domain.container.SftpConnectionSnapshot
import com.aharou.feature.agent.domain.context.ProjectIndex
import com.aharou.feature.agent.domain.model.AgentContext
import com.aharou.feature.settings.data.repository.ExecutionMode
import com.aharou.feature.workspace.domain.FileAccessProvider
import com.aharou.feature.workspace.domain.FileEntry
import com.aharou.feature.workspace.domain.RemoteSftpFileAccess
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RemoteProjectRulesTest {
    @get:Rule val temp = TemporaryFolder()
    private val profiles = mockk<ContainerProfileResolver>()
    private val configs = mockk<ActiveRemoteConnectionResolver>()
    private val connection = mockk<RemoteSshConnection>()
    private val files = mockk<RemoteSftpFileAccess>()
    private val bound = mockk<FileAccessProvider>()
    private val remote = RemoteProjectRules(profiles, configs, connection, files)
    private val profile = ContainerProfile(
        "session-profile", "fixture", RootfsSource.RemoteSsh("fixture", "/remote"), null,
        isBuiltin = false, mode = ExecutionMode.REMOTE_SSH,
    )
    private val config = mockk<RemoteConnectionConfig>()
    private val snapshot = SftpConnectionSnapshot(config, null)
    private val global = RuleBudget.renderGlobal(RuleBudget.resolve(null))
    private val root = "/remote/project"
    private val main = "~/workspace/AGENTS.md"
    private val dir = "~/workspace/rules.d"

    @Before fun setUp() {
        every { profiles.forWorkspace(root) } returns profile
        coEvery { configs.configForProfile(profile.id) } returns config
        every { connection.isConnected() } returns true
        every { connection.fileAccessSnapshot } returns snapshot
        every { connection.config } returns config
        every { files.forWorkspace(root) } returns bound
        every { bound.isFile(any()) } returns true
        every { bound.isDirectory(dir) } returns false
        every { bound.readLines(main) } returns sequenceOf("remote-marker")
    }

    @Test fun probeFailureIsNotTreatedAsMissingFile() {
        every { bound.isFile(main) } throws java.io.IOException("stat failed")
        assertNull(remote.render(root, profile, global))
        verify(exactly = 1) { bound.isFile(main) }
    }

    @Test fun firstMainAndSortedTopLevelMarkdownFragmentsOnly() {
        every { bound.isDirectory(dir) } returns true
        every { bound.listFiles(dir) } returns listOf(
            FileEntry("20.md", false, 1, 0), FileEntry("other.txt", false, 1, 0),
            FileEntry("sub.md", true, 0, 0), FileEntry("../outside.md", false, 1, 0),
            FileEntry("10.md", false, 1, 0),
        )
        every { bound.readLines("$dir/20.md") } returns sequenceOf("second")
        every { bound.readLines("$dir/10.md") } returns sequenceOf("first")
        val text = requireNotNull(remote.render(root, profile, global))
        assertTrue(text.endsWith("remote-marker\n\nfirst\n\nsecond"))
        verify(exactly = 1) { bound.isFile(any()) }
        verify(exactly = 1) { files.forWorkspace(root) }
        coVerify(exactly = 2) { configs.configForProfile(profile.id) }
    }

    @Test fun fallbackMainUsesTheSameRemainingBudgetAsLocalRulesAndStopsReading() {
        val home = temp.newFolder("home")
        val project = temp.newFolder("project")
        home.resolve("rules.md").writeText("x".repeat(RuleBudget.TOTAL_CHARS))
        val line = "abcd".repeat(12_000)
        project.resolve("CLAUDE.md").writeText("$line\n$line")
        val local = RuleBudget.render(RuleBudget.resolve(home), RuleBudget.resolve(project))
        every { bound.isFile(main) } returns false
        var exhausted = false
        every { bound.readLines("~/workspace/CLAUDE.md") } returns sequence {
            yield(line)
            yield(line)
            exhausted = true
        }
        assertEquals(local.project.text, remote.render(root, profile, local.global))
        assertFalse(exhausted)
    }

    @Test fun disconnectedAndMismatchedProfilesNeverBindOrConnect() {
        every { connection.isConnected() } returns false
        assertNull(remote.render(root, profile, global))
        every { connection.isConnected() } returns true
        coEvery { configs.configForProfile(profile.id) } returns null
        assertNull(remote.render(root, profile, global))
        coEvery { configs.configForProfile(profile.id) } returns mockk<RemoteConnectionConfig>()
        assertNull(remote.render(root, profile, global))
        verify(exactly = 0) { files.forWorkspace(any()) }
        coVerify(exactly = 0) { connection.connect(any()) }
        coVerify(exactly = 0) { connection.connect() }
        coVerify(exactly = 0) { connection.tryReconnectIfDisconnected() }
    }

    @Test fun replacedSnapshotOrProfileDuringReadDiscardsTheWholeRemoteLayer() {
        var current = snapshot
        every { connection.fileAccessSnapshot } answers { current }
        every { bound.readLines(main) } answers {
            current = snapshot.copy()
            sequenceOf("stale")
        }
        assertNull(remote.render(root, profile, global))
        every { bound.readLines(main) } returns sequenceOf("stale")
        coEvery { configs.configForProfile(profile.id) } returnsMany listOf(config, null)
        assertNull(remote.render(root, profile, global))
        coEvery { configs.configForProfile(profile.id) } returns config
        var selected = profile
        every { profiles.forWorkspace(root) } answers { selected }
        every { bound.readLines(main) } answers {
            selected = ContainerProfile.BUILTIN_ALPINE
            sequenceOf("stale")
        }
        assertNull(remote.render(root, profile, global))
    }

    @Test fun disconnectWhileReadingDiscardsContentAndRetriesOnNextRender() {
        var online = true
        every { connection.isConnected() } answers { online }
        every { bound.readLines(main) } returns sequence {
            yield("stale")
            online = false
        }
        assertNull(remote.render(root, profile, global))
        online = true
        every { bound.readLines(main) } returns sequenceOf("fresh")
        assertTrue(requireNotNull(remote.render(root, profile, global)).endsWith("fresh"))
    }

    @Test fun systemPromptKeepsLocalGlobalAndRetriesWithoutReusingTheSamePathLocalSnapshot() {
        val home = temp.newFolder("home")
        val project = temp.newFolder("project")
        home.resolve("AGENTS.md").writeText("global-marker")
        project.resolve("AGENTS.md").writeText("local-marker")
        val installer = mockk<ContainerInstaller> { every { aharouDir } returns home }
        val catalog = mockk<PromptFragmentCatalog> {
            every { disabledBlocks() } returns InjectionBlock.entries.map { it.key }.toSet() - InjectionBlock.PROJECT_RULES.key
            every { renderStatic(any()) } returns PromptVars.PROJECT_RULES_VAR
        }
        val index = mockk<ProjectIndex> { every { build(any()) } returns null }
        val provider = SystemPromptProvider(
            mockk(), mockk(), mockk(), mockk(), mockk(), installer, mockk(), mockk(),
            catalog, mockk(), mockk(), mockk(), profiles, index, mockk(), remote,
        )
        val ctx = AgentContext(null, null, project.path, null, sessionId = "session")
        every { profiles.forWorkspace(project.path) } returns ContainerProfile.BUILTIN_ALPINE
        assertTrue("local-marker" in provider.build(ctx))
        verify(exactly = 0) { files.forWorkspace(any()) }
        every { profiles.forWorkspace(project.path) } returns profile
        every { files.forWorkspace(project.path) } returns bound
        every { connection.isConnected() } returns false
        val offline = provider.build(ctx)
        assertTrue("global-marker" in offline)
        assertFalse("local-marker" in offline)
        every { connection.isConnected() } returns true
        val online = provider.build(ctx)
        assertTrue("global-marker" in online && "remote-marker" in online)
        assertFalse("local-marker" in online)
        every { connection.isConnected() } returns false
        assertEquals(offline, provider.build(ctx))
    }
}
