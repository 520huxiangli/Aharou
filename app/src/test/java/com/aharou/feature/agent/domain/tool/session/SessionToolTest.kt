package com.aharou.feature.agent.domain.tool.session

import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.data.local.dao.ChatSessionDao
import com.aharou.feature.agent.data.local.entity.ChatSessionEntity
import com.aharou.feature.agent.domain.model.AgentContext
import com.aharou.feature.agent.domain.model.AgentMode
import com.aharou.feature.agent.domain.model.ReasoningEffort
import com.aharou.feature.agent.domain.session.MessagePersistenceUseCase
import com.aharou.feature.agent.domain.session.SessionUseCase
import com.aharou.feature.agent.domain.tool.ToolCapability
import com.aharou.feature.agent.domain.tool.ToolResult
import com.aharou.feature.settings.domain.model.AIProviderConfig
import com.aharou.feature.settings.domain.model.ProviderType
import com.aharou.feature.settings.domain.repository.AIProviderRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.slot
import io.mockk.unmockkObject
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SessionToolTest {

    private lateinit var sessionUseCase: SessionUseCase
    private lateinit var chatSessionDao: ChatSessionDao
    private lateinit var messagePersistenceUseCase: MessagePersistenceUseCase
    private lateinit var aiProviderRepository: AIProviderRepository
    private lateinit var tool: SessionTool

    private val workspace = "/workspace/project-a"
    private val otherWorkspace = "/workspace/project-b"
    private val currentSessionId = "current-session-1"
    private val context = AgentContext(
        currentFile = null,
        selectedCode = null,
        projectRoot = workspace,
        language = null,
        sessionId = currentSessionId,
    )

    private val enabledProvider = AIProviderConfig(
        id = "p1",
        name = "TestProvider",
        type = ProviderType.OPENAI,
        apiKey = "sk-test",
        baseUrl = "https://example.invalid",
        defaultModel = "m1",
        models = listOf("m1", "m2"),
        selectedModel = "m1",
        isEnabled = true,
    )

    @Before
    fun setUp() {
        mockkObject(FileLogger)
        every { FileLogger.e(any(), any(), any()) } returns Unit
        sessionUseCase = mockk(relaxed = true)
        chatSessionDao = mockk(relaxed = true)
        messagePersistenceUseCase = mockk(relaxed = true)
        aiProviderRepository = mockk(relaxed = true)
        tool = SessionTool(
            sessionUseCase = sessionUseCase,
            chatSessionDao = chatSessionDao,
            messagePersistenceUseCase = messagePersistenceUseCase,
            aiProviderRepository = aiProviderRepository,
        )

        coEvery { sessionUseCase.getSessionById(currentSessionId) } returns ChatSessionEntity(
            id = currentSessionId,
            title = "当前会话",
            createdAt = 100L,
            updatedAt = 200L,
            workspacePath = workspace,
        )
    }

    @After
    fun tearDown() {
        unmockkObject(FileLogger)
    }

    @Test
    fun malformedActionNeverFallsBackToPrivateList() = runTest {
        for (value in listOf(JsonNull, JsonObject(emptyMap()), JsonArray(listOf(JsonPrimitive("read"))), JsonPrimitive(1))) {
            val args = mapOf("action" to value)
            assertTrue(tool.argumentError(args) != null)
            val result = tool.executeWithContext(args, context)
            assertEquals("INVALID_ARGS", (result as ToolResult.Error).code)
        }
        coVerify(exactly = 0) { chatSessionDao.getRootSessionsByWorkspaceOnce(any()) }
    }

    @Test
    fun `权限能力划分_读动作走READ_AGENT_CONFIG而写动作走MODIFY_SESSION_STATE`() {
        listOf("list", "search", "read").forEach { act ->
            assertEquals(
                "动作 $act 应走 READ_AGENT_CONFIG",
                setOf(ToolCapability.READ_AGENT_CONFIG),
                tool.effectiveCapabilities(mapOf("action" to JsonPrimitive(act))),
            )
        }
        listOf("set_model", "set_reasoning_effort", "create", "rename", "pin", "delete").forEach { act ->
            assertEquals(
                "动作 $act 应走 MODIFY_SESSION_STATE",
                setOf(ToolCapability.MODIFY_SESSION_STATE),
                tool.effectiveCapabilities(mapOf("action" to JsonPrimitive(act))),
            )
        }
    }

    @Test
    fun `list返回当前工作区会话并包含isPinned字段`() = runTest {
        coEvery { chatSessionDao.getRootSessionsByWorkspaceOnce(workspace) } returns listOf(
            ChatSessionEntity(
                id = "s-pinned",
                title = "置顶会话",
                createdAt = 10L,
                updatedAt = 50L,
                workspacePath = workspace,
                isPinned = true,
                providerId = "p1",
                model = "m1",
            ),
            ChatSessionEntity(
                id = "s-normal",
                title = "普通会话",
                createdAt = 20L,
                updatedAt = 40L,
                workspacePath = workspace,
                isPinned = false,
            ),
        )

        val result = tool.executeWithContext(mapOf("action" to JsonPrimitive("list")), context)
        assertTrue(result is ToolResult.Success)
        val obj = (result as ToolResult.Success).data.jsonObject
        assertEquals(2, obj["count"]!!.jsonPrimitive.int)
        val arr = obj["sessions"]!!.jsonArray
        assertTrue(arr[0].jsonObject["isPinned"]!!.jsonPrimitive.boolean)
        assertFalse(arr[1].jsonObject["isPinned"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun `create使用默认参数在当前工作区新建根会话`() = runTest {
        val defaultEntity = ChatSessionEntity(
            id = "new-session-id",
            title = "新会话",
            createdAt = 1000L,
            updatedAt = 1000L,
            workspacePath = workspace,
            mode = AgentMode.AUTO.name,
            reasoningEffort = ReasoningEffort.DEFAULT.name,
        )
        every {
            sessionUseCase.newSessionEntity(
                workspacePath = workspace,
                providerId = null,
                model = null,
                reasoningEffort = ReasoningEffort.DEFAULT.name,
            )
        } returns defaultEntity

        val result = tool.executeWithContext(mapOf("action" to JsonPrimitive("create")), context)
        assertTrue(result is ToolResult.Success)
        val obj = (result as ToolResult.Success).data.jsonObject
        assertEquals("new-session-id", obj["id"]!!.jsonPrimitive.content)
        assertEquals("新会话", obj["title"]!!.jsonPrimitive.content)
        assertEquals(workspace, obj["workspace"]!!.jsonPrimitive.content)
        assertEquals("", obj["providerId"]!!.jsonPrimitive.content)
        assertEquals("", obj["model"]!!.jsonPrimitive.content)
        assertEquals(ReasoningEffort.DEFAULT.name, obj["reasoningEffort"]!!.jsonPrimitive.content)

        coVerify(exactly = 1) { chatSessionDao.upsert(defaultEntity) }
    }

    @Test
    fun `create支持自定义标题超60字符截断与指定供应商模型和思考强度`() = runTest {
        val longTitle = "超长标题".repeat(20) // 80 字符
        val expectedTitle = longTitle.take(60)
        val baseEntity = ChatSessionEntity(
            id = "new-2",
            title = "新会话",
            createdAt = 2000L,
            updatedAt = 2000L,
            workspacePath = workspace,
            providerId = "p1",
            model = "m2",
            reasoningEffort = ReasoningEffort.HIGH.name,
        )
        coEvery { aiProviderRepository.getProviderById("p1") } returns enabledProvider
        every {
            sessionUseCase.newSessionEntity(
                workspacePath = workspace,
                providerId = "p1",
                model = "m2",
                reasoningEffort = ReasoningEffort.HIGH.name,
            )
        } returns baseEntity

        val upserted = slot<ChatSessionEntity>()
        coEvery { chatSessionDao.upsert(capture(upserted)) } returns Unit

        val result = tool.executeWithContext(
            mapOf(
                "action" to JsonPrimitive("create"),
                "title" to JsonPrimitive("  $longTitle  "),
                "provider_id" to JsonPrimitive("p1"),
                "model" to JsonPrimitive("m2"),
                "reasoning_effort" to JsonPrimitive("high"),
            ),
            context,
        )

        assertTrue(result is ToolResult.Success)
        val obj = (result as ToolResult.Success).data.jsonObject
        assertEquals(expectedTitle, obj["title"]!!.jsonPrimitive.content)
        assertEquals(60, obj["title"]!!.jsonPrimitive.content.length)
        assertEquals("p1", obj["providerId"]!!.jsonPrimitive.content)
        assertEquals("m2", obj["model"]!!.jsonPrimitive.content)
        assertEquals(ReasoningEffort.HIGH.name, obj["reasoningEffort"]!!.jsonPrimitive.content)
        assertEquals(expectedTitle, upserted.captured.title)
    }

    @Test
    fun `create校验失败场景_只传model不传provider_id和禁用供应商及未知模型和非法思考强度`() = runTest {
        val missingProvider = tool.executeWithContext(
            mapOf("action" to JsonPrimitive("create"), "model" to JsonPrimitive("m1")),
            context,
        )
        assertEquals("MISSING_PROVIDER_ID", (missingProvider as ToolResult.Error).code)

        coEvery { aiProviderRepository.getProviderById("missing") } returns null
        val notFoundProvider = tool.executeWithContext(
            mapOf("action" to JsonPrimitive("create"), "provider_id" to JsonPrimitive("missing")),
            context,
        )
        assertEquals("PROVIDER_NOT_FOUND", (notFoundProvider as ToolResult.Error).code)

        coEvery { aiProviderRepository.getProviderById("disabled") } returns enabledProvider.copy(
            id = "disabled",
            isEnabled = false,
        )
        val disabledResult = tool.executeWithContext(
            mapOf("action" to JsonPrimitive("create"), "provider_id" to JsonPrimitive("disabled")),
            context,
        )
        assertEquals("PROVIDER_DISABLED", (disabledResult as ToolResult.Error).code)

        coEvery { aiProviderRepository.getProviderById("p1") } returns enabledProvider
        val badModel = tool.executeWithContext(
            mapOf(
                "action" to JsonPrimitive("create"),
                "provider_id" to JsonPrimitive("p1"),
                "model" to JsonPrimitive("nonexistent-model"),
            ),
            context,
        )
        assertEquals("MODEL_NOT_FOUND", (badModel as ToolResult.Error).code)

        val badEffort = tool.executeWithContext(
            mapOf(
                "action" to JsonPrimitive("create"),
                "reasoning_effort" to JsonPrimitive("turbo"),
            ),
            context,
        )
        assertEquals("INVALID_ARGS", (badEffort as ToolResult.Error).code)
        coVerify(exactly = 0) { chatSessionDao.upsert(any()) }
    }

    @Test
    fun `read拒绝跨工作区会话且不读取消息`() = runTest {
        coEvery { sessionUseCase.getSessionById("other-read") } returns ChatSessionEntity(
            id = "other-read",
            title = "跨区会话",
            createdAt = 10L,
            updatedAt = 20L,
            workspacePath = otherWorkspace,
        )

        val result = tool.executeWithContext(
            mapOf(
                "action" to JsonPrimitive("read"),
                "session_id" to JsonPrimitive("other-read"),
            ),
            context,
        )

        assertEquals("CROSS_WORKSPACE_DENIED", (result as ToolResult.Error).code)
        coVerify(exactly = 0) { messagePersistenceUseCase.getMessagesOnce("other-read") }
    }

    @Test
    fun `rename成功修改当前工作区会话标题并更新updatedAt`() = runTest {
        coEvery { sessionUseCase.getSessionById("s-2") } returns ChatSessionEntity(
            id = "s-2",
            title = "旧标题",
            createdAt = 10L,
            updatedAt = 20L,
            workspacePath = workspace,
        )

        val result = tool.executeWithContext(
            mapOf(
                "action" to JsonPrimitive("rename"),
                "session_id" to JsonPrimitive("s-2"),
                "title" to JsonPrimitive("  新标题  "),
            ),
            context,
        )
        assertTrue(result is ToolResult.Success)
        val obj = (result as ToolResult.Success).data.jsonObject
        assertEquals("s-2", obj["sessionId"]!!.jsonPrimitive.content)
        assertEquals("新标题", obj["title"]!!.jsonPrimitive.content)

        coVerify(exactly = 1) { chatSessionDao.updateTitle("s-2", "新标题") }
        coVerify(exactly = 1) { chatSessionDao.touch("s-2", any()) }
    }

    @Test
    fun `rename拒绝空标题与跨工作区会话`() = runTest {
        val missingTitle = tool.executeWithContext(
            mapOf(
                "action" to JsonPrimitive("rename"),
                "session_id" to JsonPrimitive("s-2"),
                "title" to JsonPrimitive("   "),
            ),
            context,
        )
        assertEquals("MISSING_ARGS", (missingTitle as ToolResult.Error).code)

        coEvery { sessionUseCase.getSessionById("other-1") } returns ChatSessionEntity(
            id = "other-1",
            title = "别的工作区",
            createdAt = 10L,
            updatedAt = 20L,
            workspacePath = otherWorkspace,
        )
        val cross = tool.executeWithContext(
            mapOf(
                "action" to JsonPrimitive("rename"),
                "session_id" to JsonPrimitive("other-1"),
                "title" to JsonPrimitive("改名"),
            ),
            context,
        )
        assertEquals("CROSS_WORKSPACE_DENIED", (cross as ToolResult.Error).code)
        coVerify(exactly = 0) { chatSessionDao.updateTitle(any(), any()) }
    }

    @Test
    fun `pin支持置顶与取消置顶并拒绝跨工作区和非布尔参数`() = runTest {
        coEvery { sessionUseCase.getSessionById("s-3") } returns ChatSessionEntity(
            id = "s-3",
            title = "目标会话",
            createdAt = 10L,
            updatedAt = 20L,
            workspacePath = workspace,
        )
        coEvery { sessionUseCase.getSessionById("other-2") } returns ChatSessionEntity(
            id = "other-2",
            title = "跨区会话",
            createdAt = 10L,
            updatedAt = 20L,
            workspacePath = otherWorkspace,
        )

        val pinOk = tool.executeWithContext(
            mapOf(
                "action" to JsonPrimitive("pin"),
                "session_id" to JsonPrimitive("s-3"),
                "pinned" to JsonPrimitive(true),
            ),
            context,
        )
        assertTrue(pinOk is ToolResult.Success)
        assertTrue((pinOk as ToolResult.Success).data.jsonObject["isPinned"]!!.jsonPrimitive.boolean)
        coVerify(exactly = 1) { chatSessionDao.updatePinned("s-3", true) }

        val unpinOk = tool.executeWithContext(
            mapOf(
                "action" to JsonPrimitive("pin"),
                "session_id" to JsonPrimitive("s-3"),
                "pinned" to JsonPrimitive(false),
            ),
            context,
        )
        assertTrue(unpinOk is ToolResult.Success)
        assertFalse((unpinOk as ToolResult.Success).data.jsonObject["isPinned"]!!.jsonPrimitive.boolean)
        coVerify(exactly = 1) { chatSessionDao.updatePinned("s-3", false) }

        val invalidBool = tool.executeWithContext(
            mapOf(
                "action" to JsonPrimitive("pin"),
                "session_id" to JsonPrimitive("s-3"),
                "pinned" to JsonPrimitive("yes"),
            ),
            context,
        )
        assertEquals("INVALID_ARGS", (invalidBool as ToolResult.Error).code)

        val cross = tool.executeWithContext(
            mapOf(
                "action" to JsonPrimitive("pin"),
                "session_id" to JsonPrimitive("other-2"),
                "pinned" to JsonPrimitive(true),
            ),
            context,
        )
        assertEquals("CROSS_WORKSPACE_DENIED", (cross as ToolResult.Error).code)
    }

    @Test
    fun `delete成功删除当前工作区会话及其子会话`() = runTest {
        coEvery { sessionUseCase.getSessionById("s-del") } returns ChatSessionEntity(
            id = "s-del",
            title = "待删会话",
            createdAt = 10L,
            updatedAt = 20L,
            workspacePath = workspace,
        )
        coEvery { sessionUseCase.deleteSession("s-del") } returns listOf("s-del", "sub-1")

        val result = tool.executeWithContext(
            mapOf(
                "action" to JsonPrimitive("delete"),
                "session_id" to JsonPrimitive("s-del"),
            ),
            context,
        )
        assertTrue(result is ToolResult.Success)
        val obj = (result as ToolResult.Success).data.jsonObject
        assertEquals(2, obj["count"]!!.jsonPrimitive.int)
        assertEquals(listOf("s-del", "sub-1"), obj["deletedIds"]!!.jsonArray.map { it.jsonPrimitive.content })
        coVerify(exactly = 1) { sessionUseCase.deleteSession("s-del") }
    }

    @Test
    fun `delete严禁删除当前正在执行的会话`() = runTest {
        val result = tool.executeWithContext(
            mapOf(
                "action" to JsonPrimitive("delete"),
                "session_id" to JsonPrimitive(currentSessionId),
            ),
            context,
        )
        assertTrue(result is ToolResult.Error)
        assertEquals("CANNOT_DELETE_CURRENT_SESSION", (result as ToolResult.Error).code)
        coVerify(exactly = 0) { sessionUseCase.deleteSession(any()) }
    }

    @Test
    fun `delete拒绝不存在的会话与跨工作区会话`() = runTest {
        coEvery { sessionUseCase.getSessionById("missing-id") } returns null
        val notFound = tool.executeWithContext(
            mapOf(
                "action" to JsonPrimitive("delete"),
                "session_id" to JsonPrimitive("missing-id"),
            ),
            context,
        )
        assertEquals("SESSION_NOT_FOUND", (notFound as ToolResult.Error).code)

        coEvery { sessionUseCase.getSessionById("other-del") } returns ChatSessionEntity(
            id = "other-del",
            title = "跨区待删",
            createdAt = 10L,
            updatedAt = 20L,
            workspacePath = otherWorkspace,
        )
        val cross = tool.executeWithContext(
            mapOf(
                "action" to JsonPrimitive("delete"),
                "session_id" to JsonPrimitive("other-del"),
            ),
            context,
        )
        assertEquals("CROSS_WORKSPACE_DENIED", (cross as ToolResult.Error).code)
        coVerify(exactly = 0) { sessionUseCase.deleteSession(any()) }
    }

    @Test
    fun `无工作区上下文时返回NO_WORKSPACE错误`() = runTest {
        val emptyContext = AgentContext(
            currentFile = null,
            selectedCode = null,
            projectRoot = "",
            language = null,
            sessionId = null,
        )
        val result = tool.executeWithContext(mapOf("action" to JsonPrimitive("create")), emptyContext)
        assertEquals("NO_WORKSPACE", (result as ToolResult.Error).code)
        coVerify(exactly = 0) { chatSessionDao.upsert(any()) }
    }
}
