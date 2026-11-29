package com.aharou.core.pure

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 容器初始化归因与重试判定的性质用例。
 *
 * 这些用例只用 JVM 与 JUnit，不需要 Robolectric——[ContainerInitFailure] 特意不含
 * Android 依赖就是为了这一条（`scripts/check_pure_logic.py` 守住）。
 */
class ContainerInitFailureTest {

    private class SilentFailure : Exception()

    @Test
    fun exceptionMessageWinsOverGenericText() {
        assertEquals(
            "容器校验失败：缺 /bin/bash",
            initFailureMessage(IllegalStateException("容器校验失败：缺 /bin/bash"), 8192)
        )
    }

    @Test
    fun blankMessageFallsBackByType() {
        assertEquals("内存不足，无法解压容器", initFailureMessage(OutOfMemoryError(), 8192))
        assertTrue(initFailureMessage(IOException(), 8192).startsWith("读写容器文件失败"))
        assertTrue(initFailureMessage(SilentFailure(), 8192).startsWith("容器初始化失败"))
    }

    @Test
    fun criticallyLowSpaceIsMentioned() {
        val text = initFailureMessage(IOException("解压失败"), 200)
        assertTrue(text.contains("解压失败"))
        assertTrue(text.contains("剩余空间 200MB"))
    }

    @Test
    fun deterministicFailuresAreNotWorthRetrying() {
        assertFalse(isRetryableInitFailure(IllegalStateException("布局缺失")))
        assertFalse(isRetryableInitFailure(OutOfMemoryError()))
        assertFalse(isRetryableInitFailure(CancellationException("取消")))
        assertTrue(isRetryableInitFailure(IOException("读流中断")))
    }

    @Test
    fun transientFailureIsRetriedOnce() = runBlocking {
        var calls = 0
        retryInit(attempts = 2, delayMs = 0) {
            calls++
            if (calls == 1) throw IOException("瞬时故障")
        }
        assertEquals(2, calls)
    }

    @Test
    fun deterministicFailureRunsOnlyOnce() = runBlocking {
        var calls = 0
        try {
            retryInit(attempts = 3, delayMs = 0) {
                calls++
                throw IllegalStateException("布局缺失")
            }
            fail("应当把原异常抛给调用方")
        } catch (e: IllegalStateException) {
            assertEquals("布局缺失", e.message)
        }
        assertEquals(1, calls)
    }

    @Test
    fun cancellationIsPropagatedAndNotRetried() = runBlocking {
        var calls = 0
        try {
            retryInit(attempts = 3, delayMs = 0) {
                calls++
                throw CancellationException("已取消")
            }
            fail("取消必须原样抛出")
        } catch (e: CancellationException) {
            // 预期内：取消不是可重试的失败。
        }
        assertEquals(1, calls)
    }
}
