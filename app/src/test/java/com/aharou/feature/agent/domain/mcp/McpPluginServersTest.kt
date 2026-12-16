package com.aharou.feature.agent.domain.mcp

import com.aharou.core.watch.FileChangeHub
import com.aharou.feature.agent.domain.container.ContainerInstaller
import com.aharou.feature.agent.domain.tool.ToolRegistry
import com.aharou.feature.plugin.domain.InstalledPlugin
import com.aharou.feature.plugin.domain.PluginManager
import com.aharou.feature.plugin.domain.PluginMcpServer
import com.aharou.feature.vault.VaultRepository
import com.aharou.feature.workspace.domain.ProjectAharouRoot
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class McpPluginServersTest {
    @get:Rule val temp = TemporaryFolder()
    private val name = "plugin__demo__api__server"
    private val original = McpServerConfig(name, url = "https://example.invalid/first")
    private val manager = mockk<PluginManager>()
    private val snapshots = MutableStateFlow<List<InstalledPlugin>>(emptyList())
    private val source = McpPluginServers { manager }
    private var active = emptyList<McpServerConfig>()

    init {
        every { manager.plugins } returns snapshots
        every { manager.activeMcpServers() } answers {
            active.map { PluginMcpServer("demo", "api", "server", it) }
        }
    }

    @Test fun `只发布去重后的有效配置变化`() = runTest {
        val events = Channel<List<McpServerConfig>>(Channel.UNLIMITED)
        backgroundScope.launch { source.changes.collect { events.send(it) } }
        assertEquals(emptyList<McpServerConfig>(), events.receive())
        active = listOf(original, original.copy(enabled = false))
        snapshots.value = listOf(mockk())
        assertEquals(listOf(original), events.receive())
        active = listOf(original)
        snapshots.value = listOf(mockk())
        kotlinx.coroutines.yield()
        active = listOf(original.copy(enabled = false))
        snapshots.value = listOf(mockk())
        assertEquals(active, events.receive())
        active = emptyList()
        snapshots.value = emptyList()
        assertTrue(events.receive().isEmpty())
    }

    @Test fun `工作区分别更新服务且同名手写项不重连不落盘插件配置`() = runTest {
        val global = temp.newFolder("global")
        val a = temp.newFolder("a")
        val b = temp.newFolder("b")
        val c = temp.newFolder("c")
        val installer = mockk<ContainerInstaller>()
        every { installer.aharouDir } returns global
        val root = mockk<ProjectAharouRoot>()
        every { root.forPath(any()) } answers { File(firstArg<String>()) }
        val hub = mockk<FileChangeHub>()
        every { hub.watchAicode() } returns emptyFlow()
        every { hub.watchWorkspace(any()) } returns emptyFlow()
        val repo = McpConfigRepository(installer, mockk(relaxed = true), root, hub, source)
        val manual = original.copy(url = "https://example.invalid/manual")
        val projectFile = File(b, "mcp.json").apply { writeText(repo.serialize(listOf(manual))) }
        val vault = mockk<VaultRepository>()
        every { vault.resolve(any(), false) } answers { firstArg<String>() }
        val registry = ToolRegistry()
        val runtime = McpManager(
            configRepository = repo, oauthClient = mockk(), toolRegistry = registry,
            okHttpClient = offlineClient(), containerEngine = mockk(), remoteConnection = mockk(),
            workspaceRepository = mockk(), containerSettingsRepository = mockk(), profileResolver = mockk(),
            vault = vault, encryptionFactory = mockk()
        )
        runtime.onActiveWorkspaceChanged(a.path)
        runtime.getToolsForWorkspace(b.path)
        runtime.getToolsForWorkspace(c.path)
        val existing = requireNotNull(runtime.clientFor(name, b.path))
        active = listOf(original)
        runtime.refreshPluginServers()
        assertEquals(setOf(McpTool.buildNamespacedName(name, "first")), registry.getToolNames())
        assertEquals(listOf("first"), runtime.getToolsForWorkspace(c.path).map { it.remoteName })
        assertTrue(repo.getEffectiveEntriesFor(a.path).isEmpty())
        assertEquals(listOf(manual), repo.getEffectiveServersFor(b.path))
        active = listOf(original.copy(url = "https://example.invalid/second"))
        runtime.refreshPluginServers()
        assertEquals(setOf(McpTool.buildNamespacedName(name, "second")), registry.getToolNames())
        assertEquals(listOf("second"), runtime.getToolsForWorkspace(c.path).map { it.remoteName })
        runtime.onActiveWorkspaceChanged(b.path)
        assertEquals(setOf(McpTool.buildNamespacedName(name, "manual")), registry.getToolNames())
        runtime.onActiveWorkspaceChanged(a.path)
        active = listOf(original.copy(enabled = false))
        runtime.refreshPluginServers()
        assertTrue(registry.getToolNames().isEmpty())
        assertNull(runtime.clientFor(name, c.path))
        assertEquals(McpServerStatus.State.DISABLED, runtime.statusesFor(a.path).single().state)
        active = listOf(original)
        runtime.refreshPluginServers()
        assertEquals(setOf(McpTool.buildNamespacedName(name, "first")), registry.getToolNames())
        active = emptyList()
        runtime.refreshPluginServers()
        assertTrue(registry.getToolNames().isEmpty())
        assertTrue(runtime.statusesFor(a.path).isEmpty())
        assertTrue(runtime.statusesFor(c.path).isEmpty())
        assertSame(existing, runtime.clientFor(name, b.path))
        assertEquals(repo.serialize(listOf(manual)), projectFile.readText())
        assertTrue(listOf(global, a, c).all { !File(it, "mcp.json").exists() })
    }

    private fun offlineClient() = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        val buffer = Buffer()
        requireNotNull(request.body).writeTo(buffer)
        val id = Json.parseToJsonElement(buffer.readUtf8()).jsonObject["id"]
        val tool = request.url.pathSegments.last()
        val response = """{"jsonrpc":"2.0","id":$id,"result":{"tools":[{"name":"$tool"}]}}"""
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("fixture")
            .body(response.toResponseBody()).build()
    }.build()
}
