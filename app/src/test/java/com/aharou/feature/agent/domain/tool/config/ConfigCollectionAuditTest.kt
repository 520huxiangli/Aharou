package com.aharou.feature.agent.domain.tool.config

import com.aharou.core.config.audit.ConfigAuditStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfigCollectionAuditTest {
    @Test fun sameChildLinksAddAndRemoveWithoutRecordingTheRawId() {
        val path = "network.vpn_profiles"
        val id = "fixture-account\nwith/private-data"
        val added = collectionAuditEntry(path, id, true, ConfigAuditStatus.APPLIED)
        assertEquals("network", added.scope)
        assertTrue(added.key.startsWith("$path.#"))
        assertTrue(added.key.substringAfter('#').matches(Regex("[0-9a-f]{20}")))
        assertFalse(added.toString().contains("fixture-account"))
        assertEquals("null", added.oldValueJSON)
        assertEquals("\"••• (hidden)\"", added.newValueJSON)
        assertEquals(added.at, added.confirmedAt)
        for (status in listOf(ConfigAuditStatus.APPLIED, ConfigAuditStatus.REJECTED, ConfigAuditStatus.TIMEOUT)) {
            val removed = collectionAuditEntry(path, id, false, status)
            assertEquals(added.key, removed.key)
            assertNotEquals(added.id, removed.id)
            assertEquals(status, removed.status)
            assertFalse(removed.toString().contains("private-data"))
            assertEquals(added.newValueJSON, removed.oldValueJSON)
            assertEquals("null", removed.newValueJSON)
            if (status != ConfigAuditStatus.APPLIED) assertNull(removed.confirmedAt)
        }
    }

    @Test fun markerDistinguishesChildrenAndDoesNotLinkDifferentCollections() {
        fun marker(path: String, id: String) =
            collectionAuditEntry(path, id, true, ConfigAuditStatus.APPLIED).key.substringAfter('#')
        assertNotEquals(marker("providers", "a"), marker("providers", "b"))
        assertNotEquals(marker("providers", "a"), marker("credentials", "a"))
    }

    @Test fun cancelledAdditionDoesNotInventAnId() {
        for (status in listOf(ConfigAuditStatus.REJECTED, ConfigAuditStatus.TIMEOUT)) {
            val attempt = collectionAuditEntry("providers", null, true, status)
            assertEquals("providers", attempt.key)
            assertNull(attempt.confirmedAt)
            assertEquals(status, attempt.status)
        }
    }
}
