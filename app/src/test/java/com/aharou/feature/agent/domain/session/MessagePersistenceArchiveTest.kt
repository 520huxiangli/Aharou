package com.aharou.feature.agent.domain.session

import com.aharou.feature.agent.data.local.dao.AgentMessageDao
import com.aharou.feature.agent.data.local.dao.toHistoryRow
import com.aharou.feature.agent.data.local.database.AgentDatabase
import com.aharou.feature.agent.data.local.entity.AgentMessageEntity
import com.aharou.feature.agent.domain.model.AgentMessage
import com.aharou.feature.agent.presentation.MessageRole
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class MessagePersistenceArchiveTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val dao = mockk<AgentMessageDao>(relaxed = true)
    private val database = mockk<AgentDatabase>(relaxed = true)

    private fun persistence(store: MessageArchiveStore) = MessagePersistenceUseCase(dao, database, store)

    private fun entity(id: String, role: MessageRole, timestamp: Long) = AgentMessageEntity(
        id = id,
        sessionId = "session",
        role = role.name,
        content = "long".repeat(60_000),
        timestamp = timestamp
    )

    @Test
    fun persistedContentAndReasoningRemainCompleteAfterHistoryReload() = runTest {
        val store = MessageArchiveStore(File(temporaryFolder.root, "archive"))
        val saved = slot<AgentMessageEntity>()
        coEvery { dao.insert(capture(saved)) } returns Unit
        val useCase = persistence(store)
        val content = "content".repeat(50_000)
        val reasoning = "reasoning".repeat(50_000)
        useCase.persist("session", MessageRole.ASSISTANT, content, id = "message", reasoning = reasoning)
        assertTrue(saved.captured.content.toByteArray().size <= MessagePersistenceUseCase.MAX_CONTENT_BYTES)
        assertTrue(requireNotNull(saved.captured.reasoning).toByteArray().size <= MessagePersistenceUseCase.MAX_CONTENT_BYTES)
        coEvery { dao.getHistoryRowsBySessionOnce("session") } returns listOf(saved.captured.toHistoryRow())
        val reloaded = persistence(MessageArchiveStore(File(temporaryFolder.root, "archive")))
        assertEquals(content, reloaded.restore(saved.captured).content)
        assertEquals(reasoning, reloaded.restore(saved.captured).reasoning)
        val history = reloaded.buildHistory("session", "[running]").single() as AgentMessage.AssistantMessage
        assertEquals(content, history.content)
        assertEquals(reasoning, history.reasoning)
    }

    @Test
    fun updateContentPreservesOldSnapshotAndStoresBoundedNewSnapshot() = runTest {
        val store = MessageArchiveStore(File(temporaryFolder.root, "archive"))
        val original = entity("message", MessageRole.ASSISTANT, 1)
        val old = store.prepareForStorage(original)
        coEvery { dao.getMessageById("message") } returns old
        val savedContent = slot<String>()
        coEvery { dao.updateMessageContent("message", capture(savedContent)) } returns Unit
        val replacement = "new".repeat(100_000)
        persistence(store).updateContent("message", replacement)
        assertTrue(savedContent.captured.toByteArray().size <= MessagePersistenceUseCase.MAX_CONTENT_BYTES)
        assertEquals(replacement, store.restore(old.copy(content = savedContent.captured)).content)
        assertEquals(original, store.restore(old))
    }

    @Test
    fun deletingUserAlsoDeletesLaterRowsAndTheirArchives() = runTest {
        val store = mockk<MessageArchiveStore>(relaxed = true)
        val user = entity("user", MessageRole.USER, 1)
        val response = entity("assistant", MessageRole.ASSISTANT, 2)
        coEvery { dao.getMessageById("user") } returns user
        coEvery { dao.getMessagesBySessionOnce("session") } returns listOf(user, response)
        persistence(store).deleteMessage("user")
        coVerify(exactly = 1) { dao.deleteMessagesAfterTimestamp("session", 1) }
        coVerify(exactly = 1) { dao.deleteMessageById("user") }
        coVerify(exactly = 1) { store.deleteMessage("session", "user") }
        coVerify(exactly = 1) { store.deleteMessage("session", "assistant") }
    }

    @Test
    fun rewindDeletesOlderSummaryAndMarkerArchivesButPreservesEarlierMessages() = runTest {
        val store = mockk<MessageArchiveStore>(relaxed = true)
        val kept = entity("kept", MessageRole.USER, 1)
        val summary = entity("summary", MessageRole.ASSISTANT, 2).copy(isContextSummary = true)
        val marker = entity("marker", MessageRole.USER, 3).copy(isCompactionMarker = true)
        val removed = entity("removed", MessageRole.ASSISTANT, 4)
        coEvery { dao.getMessagesBySessionOnce("session") } returns listOf(kept, summary, marker, removed)
        persistence(store).rewindConversation("session", 4)
        coVerify(exactly = 1) { dao.rewindConversation("session", 4) }
        coVerify(exactly = 0) { store.deleteMessage("session", "kept") }
        coVerify(exactly = 1) { store.deleteMessage("session", "summary") }
        coVerify(exactly = 1) { store.deleteMessage("session", "marker") }
        coVerify(exactly = 1) { store.deleteMessage("session", "removed") }
    }

    @Test
    fun deletingFromTimestampOnlyRemovesArchivesForDeletedRows() = runTest {
        val store = mockk<MessageArchiveStore>(relaxed = true)
        val user = entity("user", MessageRole.USER, 1)
        val response = entity("assistant", MessageRole.ASSISTANT, 2)
        coEvery { dao.getMessagesBySessionOnce("session") } returns listOf(user, response)
        persistence(store).deleteMessagesFromTimestamp("session", 2)
        coVerify(exactly = 1) { dao.deleteMessagesFromTimestamp("session", 2) }
        coVerify(exactly = 0) { store.deleteMessage("session", "user") }
        coVerify(exactly = 1) { store.deleteMessage("session", "assistant") }
    }

    @Test
    fun cachedToolImageStaysPrivateAndOnlyMatchesOriginalMessage() = runTest {
        val root = File(temporaryFolder.root, "archive")
        val cache = File(temporaryFolder.root, "cache")
        val saved = slot<AgentMessageEntity>()
        coEvery { dao.insert(capture(saved)) } returns Unit
        val image = com.aharou.feature.agent.domain.model.AgentImage("image/png", "AQID")
        persistence(MessageArchiveStore(root, cache)).persist(
            "session", MessageRole.TOOL, "ok", id = "tool_c1", toolName = "browser", toolCallId = "c1", toolImages = listOf(image)
        )
        val row = saved.captured
        assertTrue(row.attachmentsJson == null && !root.exists())
        val declaration = entity("assistant", MessageRole.ASSISTANT, 1L).copy(
            content = "", toolCallsJson = """[{"id":"c1","name":"browser","arguments":{}}]"""
        )
        coEvery { dao.getHistoryRowsBySessionOnce("session") } returns listOf(declaration.toHistoryRow(), row.toHistoryRow())
        val store = MessageArchiveStore(root, cache)
        val result = persistence(store).buildHistory("session", "[running]").last() as AgentMessage.ToolResultMessage
        assertTrue(!result.images.single().isMaterialized)
        assertEquals(image, result.images.single())
        assertTrue(store.cachedToolImages(row.copy(sessionId = "other")).isEmpty())
        assertTrue(store.cachedToolImages(row.copy(timestamp = row.timestamp + 1)).isEmpty())
        store.deleteMessage(row.sessionId, row.id)
        val cleared = persistence(store).buildHistory("session", "[running]").last() as AgentMessage.ToolResultMessage
        assertTrue(cleared.images.isEmpty())
        assertEquals("ok", cleared.result)
    }

    @Test
    fun toolImageReplaysFromAttachmentUnderSharedImageBudget() = runTest {
        val file = temporaryFolder.newFile("generated.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val attachment = com.aharou.feature.agent.presentation.AgentAttachment(
            fileName = file.name, containerPath = "/ws/generated.png", localPath = file.absolutePath,
            mimeType = "image/png", sizeBytes = file.length(), isImage = true
        )
        val declaration = entity("assistant", MessageRole.ASSISTANT, 1L).copy(
            content = "", toolCallsJson = """[{"id":"c1","name":"generateImage","arguments":{}}]"""
        )
        val tool = entity("tool_c1", MessageRole.TOOL, 2L).copy(
            content = "ok", toolName = "generateImage", toolCallId = "c1",
            attachmentsJson = kotlinx.serialization.json.Json.encodeToString(
                kotlinx.serialization.builtins.ListSerializer(com.aharou.feature.agent.presentation.AgentAttachment.serializer()),
                listOf(attachment)
            )
        )
        coEvery { dao.getHistoryRowsBySessionOnce("session") } returns listOf(declaration.toHistoryRow(), tool.toHistoryRow())
        val useCase = persistence(MessageArchiveStore(File(temporaryFolder.root, "archive")))
        val result = useCase.buildHistory("session", "[running]").last() as AgentMessage.ToolResultMessage
        assertEquals(attachment.containerPath, result.images.single().path)
        assertEquals("ok", result.result)
        val projected = com.aharou.feature.agent.domain.workflow.keepNewestImages(listOf(result, result.copy(id = "c2")), 1)
        assertTrue((projected.first() as AgentMessage.ToolResultMessage).images.isEmpty())
        assertEquals(1, (projected.last() as AgentMessage.ToolResultMessage).images.size)
    }

    @Test
    fun buildHistoryReturnsLazyImagesWithoutEagerDiskReadUntilBase64Requested() = runTest {
        val store = MessageArchiveStore(File(temporaryFolder.root, "archive"))
        val img1 = File(temporaryFolder.root, "old.png").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        val img2 = File(temporaryFolder.root, "new.png").apply { writeBytes(byteArrayOf(5, 6, 7, 8)) }
        val json = kotlinx.serialization.json.Json { encodeDefaults = true }
        val row1 = AgentMessageEntity(
            id = "u1",
            sessionId = "session",
            role = MessageRole.USER.name,
            content = "first",
            timestamp = 1L,
            attachmentsJson = json.encodeToString(
                kotlinx.serialization.builtins.ListSerializer(com.aharou.feature.agent.presentation.AgentAttachment.serializer()),
                listOf(
                    com.aharou.feature.agent.presentation.AgentAttachment(
                        fileName = "old.png",
                        containerPath = "/ws/old.png",
                        localPath = img1.absolutePath,
                        mimeType = "image/png",
                        sizeBytes = 4L,
                        isImage = true
                    )
                )
            )
        )
        val row2 = AgentMessageEntity(
            id = "u2",
            sessionId = "session",
            role = MessageRole.USER.name,
            content = "second",
            timestamp = 2L,
            attachmentsJson = json.encodeToString(
                kotlinx.serialization.builtins.ListSerializer(com.aharou.feature.agent.presentation.AgentAttachment.serializer()),
                listOf(
                    com.aharou.feature.agent.presentation.AgentAttachment(
                        fileName = "new.png",
                        containerPath = "/ws/new.png",
                        localPath = img2.absolutePath,
                        mimeType = "image/png",
                        sizeBytes = 4L,
                        isImage = true
                    )
                )
            )
        )
        coEvery { dao.getHistoryRowsBySessionOnce("session") } returns listOf(row1.toHistoryRow(), row2.toHistoryRow())

        val history = persistence(store).buildHistory("session", "[running]")
        val firstImages = (history[0] as AgentMessage.UserMessage).images
        val secondImages = (history[1] as AgentMessage.UserMessage).images
        assertEquals(1, firstImages.size)
        assertEquals(1, secondImages.size)
        // buildHistory 刚结束时两张图片均为 lazy 未物化态，零磁盘字节读取
        org.junit.Assert.assertFalse(firstImages[0].isMaterialized)
        org.junit.Assert.assertFalse(secondImages[0].isMaterialized)

        // 模拟 keepNewestImages 仅保留最新 1 张图并读取其 base64Data
        val expectedNewBase64 = java.util.Base64.getEncoder().encodeToString(byteArrayOf(5, 6, 7, 8))
        assertEquals(expectedNewBase64, secondImages[0].base64Data)
        assertTrue(secondImages[0].isMaterialized)
        org.junit.Assert.assertFalse(firstImages[0].isMaterialized)
    }
}
