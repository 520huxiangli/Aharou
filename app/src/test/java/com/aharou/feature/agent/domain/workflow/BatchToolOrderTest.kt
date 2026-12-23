package com.aharou.feature.agent.domain.workflow

import com.aharou.feature.agent.domain.tool.ToolCall
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertTrue
import org.junit.Test

class BatchToolOrderTest {
    private fun call(name: String, path: String? = null) = ToolCall(
        id = name + (path ?: ""), name = name,
        arguments = path?.let { mapOf("path" to JsonPrimitive(it)) }.orEmpty()
    )

    @Test
    fun commandsKeepOrderWithFilesOnBothSides() = runTest {
        val calls = listOf(call("writeFile", "a"), call("Bash"), call("editFile", "b"), call("terminal"))
        val order = BatchToolOrder.plan(calls) { it }
        assertTrue(order.waitsForWrites[0].isEmpty())
        assertTrue(order.waitsForWrites[1].contains(requireNotNull(order.signal(0))))
        assertTrue(order.waitsForWrites[2].contains(requireNotNull(order.signal(1))))
        assertTrue(order.waitsForWrites[3].contains(requireNotNull(order.signal(0))))
        assertTrue(order.waitsForWrites[3].contains(requireNotNull(order.signal(1))))
        assertTrue(order.waitsForWrites[3].contains(requireNotNull(order.signal(2))))
    }

    @Test
    fun pathReadsWaitForWritesButIndependentReadsDoNot() = runTest {
        val calls = listOf(call("writeFile", "a"), call("readFile", "a"), call("readFile", "b"))
        val order = BatchToolOrder.plan(calls) { it }
        assertTrue(order.waitsForWrites[1].contains(requireNotNull(order.signal(0))))
        assertTrue(order.waitsForWrites[2].isEmpty())
    }
}
