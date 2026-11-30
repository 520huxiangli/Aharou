package com.aharou.core.pure

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 容器绑定规则校验与 POSIX shell 转义的裸 JVM 单测。
 */
class ContainerBindingPolicyTest {

    @Test
    fun validAbsoluteBindingPasses() {
        assertNull(validateContainerBinding("/sdcard:/mnt/sdcard"))
        assertNull(validateContainerBinding(" /data/local/tmp : /tmp/host "))
    }

    @Test
    fun rejectsNullByteAndMissingColon() {
        assertNotNull(validateContainerBinding("/sdcard\u0000:/mnt/sdcard"))
        assertNotNull(validateContainerBinding("/sdcard"))
        assertNotNull(validateContainerBinding(":/mnt/sdcard"))
        assertNotNull(validateContainerBinding("/sdcard:"))
    }

    @Test
    fun rejectsRelativePathsAndParentTraversal() {
        assertTrue(validateContainerBinding("sdcard:/mnt/sdcard")!!.contains("宿主路径"))
        assertTrue(validateContainerBinding("/sdcard:mnt/sdcard")!!.contains("容器路径"))
        assertTrue(validateContainerBinding("/sdcard/../a:/mnt/sdcard")!!.contains(".."))
        assertTrue(validateContainerBinding("/sdcard:/mnt/../etc")!!.contains(".."))
    }

    @Test
    fun posixShellQuoteEscapesSingleQuotesAndSpaces() {
        assertEquals("'/root/workspace'", posixShellQuote("/root/workspace"))
        assertEquals("'/data/my dir/it'\\''s'", posixShellQuote("/data/my dir/it's"))
        assertEquals("''", posixShellQuote(""))
    }
}
