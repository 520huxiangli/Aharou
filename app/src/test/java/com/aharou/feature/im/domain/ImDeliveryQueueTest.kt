package com.aharou.feature.im.domain

import com.aharou.feature.im.domain.model.ImAttachment
import com.aharou.feature.im.domain.model.ImInboundMessage
import com.aharou.feature.im.domain.model.ImUpdate
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ImDeliveryQueueTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun update(id: Long) = ImUpdate.Message(ImInboundMessage(
        id, "chat", "sender", "name", "title", "消息 $id", false, id.toString(), null,
        attachments = listOf(ImAttachment(ImAttachment.Kind.FILE, url = "file-$id")),
        replyToText = "quote-$id"
    ))

    @Test fun overflowIsAnonymousAndRoundTripsFieldsAndOrder() = runTest {
        val received = mutableListOf<ImUpdate>()
        val gate = CompletableDeferred<Unit>()
        val messages = (1L..134L).map(::update)
        val done = CompletableDeferred<Unit>()
        val queue = ImDeliveryQueue(this, 2, tmp.root) {
            gate.await()
            received += it
            if (received.size == messages.size) done.complete(Unit)
        }
        try {
            messages.forEach { queue.add("chat", it) }
            assertTrue(tmp.root.listFiles().orEmpty().isEmpty())
        } finally { gate.complete(Unit) }
        done.await()
        assertEquals(messages, received)
    }

    @Test fun unavailableCacheWaitsForSpaceWithoutDroppingTheHeldUpdate() = runTest {
        val gate = CompletableDeferred<Unit>()
        val received = mutableListOf<Long>()
        val queue = ImDeliveryQueue(this, 1, File(tmp.root, "missing")) { gate.await(); received += it.updateId }
        val sender = launch { for (id in 1L..130L) queue.add("chat", update(id)) }
        try {
            testScheduler.runCurrent()
            assertFalse(sender.isCompleted)
        } finally { gate.complete(Unit) }
        sender.join()
        testScheduler.advanceUntilIdle()
        assertEquals((1L..130L).toList(), received)
    }
}
