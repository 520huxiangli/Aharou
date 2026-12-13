package com.aharou.feature.agent.presentation.component

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.aharou.feature.agent.domain.model.AgentImage
import com.aharou.feature.agent.presentation.QueuedRequest
import com.aharou.feature.agent.presentation.SessionQueueController
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class AttachmentRequestTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()

    private fun shot(name: String): PendingUploadAttachment {
        val path = "~/workspace/.aharou/attachments/$name"
        val image = AgentImage(mimeType = "image/png", base64Data = "c2hvdA==", path = path)
        return PendingUploadAttachment(name, path, "", "image/png", 4L, image)
    }

    @Test fun mixedAttachmentsKeepPathsAndImagesInOrder() {
        val first = shot("first.png")
        val file = PendingUploadAttachment("note.txt", "~/workspace/note.txt", "/private/note.txt", "text/plain", 3L)
        val last = shot("last.png")
        val pending = listOf(first, file, last)
        val result = prepareAttachmentRequest(context, "compare", pending)
        assertTrue(result.modelRequest.startsWith("compare\n\n"))
        assertEquals(pending.map { it.containerPath }, result.attachments.map { it.containerPath })
        val positions = pending.map { result.modelRequest.indexOf(it.containerPath) }
        assertTrue(positions.first() >= 0 && positions.zipWithNext().all { it.first < it.second })
        pending.forEach { assertEquals(2, result.modelRequest.split(it.containerPath).size) }
        assertEquals(listOf(first.image, last.image), result.images)
        assertFalse(result.modelRequest.contains(file.localPath))
        assertFalse(result.modelRequest.contains("c2hvdA=="))
    }

    @Test fun imageOnlyQueueEditPreservesPathAndImage() {
        val shot = shot("only.png")
        val result = prepareAttachmentRequest(context, "", listOf(shot))
        assertTrue(result.modelRequest.contains(shot.containerPath))
        val queue = SessionQueueController()
        queue.enqueue("s", QueuedRequest("item", "", result.modelRequest, null, null, "/test", result.images, result.attachments))
        queue.update("s", "item", "first")
        queue.update("s", "item", "second")
        val updated = requireNotNull(queue.peekFirst("s"))
        assertEquals("second\n\n${result.modelRequest}", updated.modelRequest)
        assertEquals(result.images, updated.inputImages)
    }

    @Test fun missingLocalCopyKeepsPathAndOriginalImageFlag() = runTest {
        val original = prepareAttachmentRequest(context, "retry", listOf(shot("old.png")))
        val restored = restoreAttachmentRequest(context, "retry", Json.encodeToString(original.attachments))
        assertEquals(original.modelRequest, restored.modelRequest)
        assertEquals(original.attachments, restored.attachments)
        assertTrue(restored.attachments.single().isImage)
        assertTrue(restored.images.isEmpty())
    }

    @Test fun plainTextIsUnchanged() {
        val request = prepareAttachmentRequest(context, "hello", emptyList())
        assertEquals("hello", request.modelRequest)
        assertTrue(request.images.isEmpty() && request.attachments.isEmpty())
    }
}
