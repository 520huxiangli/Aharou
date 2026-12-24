package com.aharou.feature.settings.data.repository

import com.aharou.feature.agent.domain.container.ContainerProfile
import com.aharou.feature.agent.domain.container.RootfsSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ContainerProfileCodecTest {
    @Test
    fun missingIsEmptyButInvalidOrUnknownSourceAbortsWholeList() {
        assertEquals(emptyList<ContainerProfile>(), ContainerProfileCodec.decode(null))
        assertEquals(emptyList<ContainerProfile>(), ContainerProfileCodec.decode("[]"))
        for (raw in listOf("", "[", "null", "{}", "[{}]", "[{\"rootfsSource\":{}}]")) {
            assertNull(ContainerProfileCodec.decode(raw))
        }
        val builtin = ContainerProfile.BUILTIN_ALPINE
        val valid = ContainerProfileCodec.encode(listOf(builtin, builtin.copy(id = "second")))
        assertNull(ContainerProfileCodec.decode(valid.replaceFirst("\"asset\"", "\"future.RootfsSource.New\"")))
    }

    @Test
    fun mixedVersionsPreserveUriAndDecodeAllSources() {
        val builtin = ContainerProfile.BUILTIN_ALPINE
        val local = builtin.copy(id = "local", isBuiltin = false,
            rootfsSource = RootfsSource.LocalFile("file:///old.RootfsSource.Asset"))
        val remote = builtin.copy(id = "remote", isBuiltin = false, mode = ExecutionMode.REMOTE_SSH,
            rootfsSource = RootfsSource.RemoteSsh("server", "/project"))
        val expected = listOf(builtin, local, remote)
        val encoded = ContainerProfileCodec.encode(expected)
        assertEquals(expected, ContainerProfileCodec.decode(encoded))
        val mixed = encoded.replace("\"asset\"", "\"com.aharou.feature.agent.domain.container.RootfsSource.Asset\"")
            .replace("\"local_file\"", "\"com.aicode.feature.agent.domain.container.RootfsSource.LocalFile\"")
        assertEquals(expected, ContainerProfileCodec.decode(mixed))
        val legacy = mixed.replace("\"remote_ssh\"", "\"other.feature.execution.domain.RootfsSource.RemoteSsh\"")
        assertEquals(expected, ContainerProfileCodec.decode(legacy))
    }
}
