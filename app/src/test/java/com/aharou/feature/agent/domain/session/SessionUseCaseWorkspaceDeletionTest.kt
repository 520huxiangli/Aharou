package com.aharou.feature.agent.domain.session

import com.aharou.feature.agent.data.local.dao.AgentMessageDao
import com.aharou.feature.agent.data.local.dao.AgentTaskDao
import com.aharou.feature.agent.data.local.dao.ChatSessionDao
import com.aharou.feature.agent.data.local.dao.TodoItemDao
import com.aharou.feature.agent.data.local.dao.ToolCallReceiptDao
import com.aharou.feature.agent.data.local.entity.ChatSessionEntity
import com.aharou.feature.agent.domain.checkpoint.CheckpointManager
import com.aharou.feature.agent.domain.tool.ToolRegistry
import dagger.Lazy
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/** 删除会话与删除工作区时级联清理多层子会话、5 张子表、外部归档与 Checkpoint 快照的行为。 */
class SessionUseCaseWorkspaceDeletionTest {

    private fun session(id: String, workspacePath: String, parentId: String? = null) = ChatSessionEntity(
        id = id,
        title = "t",
        createdAt = 0L,
        updatedAt = 0L,
        workspacePath = workspacePath,
        parentId = parentId
    )

    @Test
    fun deleteSessionsByWorkspace_deletesMessagesSubTablesCheckpointsAndNestedDescendants() = runTest {
        val chatDao = mockk<ChatSessionDao>(relaxed = true)
        val messageDao = mockk<AgentMessageDao>(relaxed = true)
        val todoDao = mockk<TodoItemDao>(relaxed = true)
        val taskDao = mockk<AgentTaskDao>(relaxed = true)
        val receiptDao = mockk<ToolCallReceiptDao>(relaxed = true)
        val checkpoints = mockk<CheckpointManager>(relaxed = true)
        val archives = mockk<MessageArchiveStore>(relaxed = true)

        coEvery { chatDao.getAllSessionsByWorkspaceOnce("/ws/a") } returns listOf(
            session("root", "/ws/a"),
            session("sub", "/ws/a", parentId = "root")
        )
        coEvery { chatDao.getSubSessionsByParentOnce("root") } returns listOf(
            session("sub", "/ws/a", parentId = "root")
        )
        coEvery { chatDao.getSubSessionsByParentOnce("sub") } returns listOf(
            session("grandchild", "/ws/other", parentId = "sub")
        )
        coEvery { chatDao.getSubSessionsByParentOnce("grandchild") } returns emptyList()

        val registry = ToolRegistry()
        registry.activate(listOf("a"), "/ws/other", "grandchild")
        registry.activate(listOf("a"), "/ws/other", "unrelated")
        val useCase = SessionUseCase(chatDao, messageDao, archives, todoDao, taskDao, receiptDao,
            Lazy { checkpoints }, Lazy { registry })
        val deleted = useCase.deleteSessionsByWorkspace("/ws/a")
        assertEquals(false, registry.isActivated("a", "/ws/other", "grandchild"))
        assertEquals(true, registry.isActivated("a", "/ws/other", "unrelated"))

        assertEquals(3, deleted)
        val expectedIds = listOf("root", "sub", "grandchild")
        expectedIds.forEach { sid ->
            coVerify(exactly = 1) { messageDao.deleteBySession(sid) }
            coVerify(exactly = 1) { archives.deleteSession(sid) }
            coVerify(exactly = 1) { checkpoints.clearSessionCheckpoints(sid) }
        }
        coVerify(exactly = 1) { todoDao.deleteBySessions(expectedIds) }
        coVerify(exactly = 1) { taskDao.deleteBySessions(expectedIds) }
        coVerify(exactly = 1) { receiptDao.deleteBySessions(expectedIds) }
        coVerify(exactly = 1) { chatDao.deleteContextOperationsBySessions(expectedIds) }
        coVerify(exactly = 1) { chatDao.deletePendingQuestionsBySessions(expectedIds) }
        coVerify(exactly = 1) { chatDao.deleteByWorkspace("/ws/a") }
        coVerify(exactly = 1) { chatDao.deleteByIds(listOf("grandchild")) }
    }

    @Test
    fun deleteSession_traversesMultiLevelSubSessionsWithCycleGuardAndPurgesAllResources() = runTest {
        val chatDao = mockk<ChatSessionDao>(relaxed = true)
        val messageDao = mockk<AgentMessageDao>(relaxed = true)
        val todoDao = mockk<TodoItemDao>(relaxed = true)
        val taskDao = mockk<AgentTaskDao>(relaxed = true)
        val receiptDao = mockk<ToolCallReceiptDao>(relaxed = true)
        val checkpoints = mockk<CheckpointManager>(relaxed = true)
        val archives = mockk<MessageArchiveStore>(relaxed = true)

        coEvery { chatDao.getSubSessionsByParentOnce("root") } returns listOf(
            session("sub1", "/ws", parentId = "root"),
            session("sub2", "/ws", parentId = "root")
        )
        coEvery { chatDao.getSubSessionsByParentOnce("sub1") } returns listOf(
            session("grand1", "/ws", parentId = "sub1"),
            // 构造异常环验证防死循环
            session("root", "/ws", parentId = "sub1")
        )
        coEvery { chatDao.getSubSessionsByParentOnce("sub2") } returns emptyList()
        coEvery { chatDao.getSubSessionsByParentOnce("grand1") } returns emptyList()

        val registry = ToolRegistry()
        registry.activate(listOf("a"), "/ws", "root")
        registry.activate(listOf("b"), "/ws", "grand1")
        val useCase = SessionUseCase(chatDao, messageDao, archives, todoDao, taskDao, receiptDao,
            Lazy { checkpoints }, Lazy { registry })
        val deletedIds = useCase.deleteSession("root")
        assertEquals(false, registry.isActivated("a", "/ws", "root"))
        assertEquals(false, registry.isActivated("b", "/ws", "grand1"))

        val expected = listOf("root", "sub1", "sub2", "grand1")
        assertEquals(expected, deletedIds)
        expected.forEach { sid ->
            coVerify(exactly = 1) { messageDao.deleteBySession(sid) }
            coVerify(exactly = 1) { archives.deleteSession(sid) }
            coVerify(exactly = 1) { checkpoints.clearSessionCheckpoints(sid) }
        }
        coVerify(exactly = 1) { todoDao.deleteBySessions(expected) }
        coVerify(exactly = 1) { taskDao.deleteBySessions(expected) }
        coVerify(exactly = 1) { receiptDao.deleteBySessions(expected) }
        coVerify(exactly = 1) { chatDao.deleteContextOperationsBySessions(expected) }
        coVerify(exactly = 1) { chatDao.deletePendingQuestionsBySessions(expected) }
        coVerify(exactly = 1) { chatDao.deleteByIds(expected) }
    }

    @Test
    fun deleteSessionsByWorkspace_noSessions_skipsDeletion() = runTest {
        val chatDao = mockk<ChatSessionDao>(relaxed = true)
        val messageDao = mockk<AgentMessageDao>(relaxed = true)
        coEvery { chatDao.getAllSessionsByWorkspaceOnce("/ws/empty") } returns emptyList()

        val archives = mockk<MessageArchiveStore>(relaxed = true)
        val useCase = SessionUseCase(chatDao, messageDao, archives)
        val deleted = useCase.deleteSessionsByWorkspace("/ws/empty")

        assertEquals(0, deleted)
        coVerify(exactly = 0) { messageDao.deleteBySession(any()) }
        coVerify(exactly = 0) { chatDao.deleteByWorkspace(any()) }
        coVerify(exactly = 0) { archives.deleteSession(any()) }
    }
}