package com.aharou.feature.agent.domain.suggestion

import com.aharou.feature.agent.data.local.entity.AgentMessageEntity
import com.aharou.feature.agent.presentation.AgentAttachment
import java.io.File
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SuggestionArtifactsTest {
    @get:Rule val temp = TemporaryFolder()
    private val session = "fixture-session"

    @Test fun onlySuccessfulOwnedFileReceiptsBecomeCardsNotTextThatMentionsAFile() {
        val root = temp.newFolder("workspace")
        temp.newFile("workspace/first.md")
        temp.newFile("workspace/other.md")
        val valid = receipt("first.md")
        val other = receipt("other.md")
        val invalid = listOf(
            other.copy(sessionId = "different-session"),
            other.copy(isError = true),
            other.copy(isContextExcluded = true),
            other.copy(content = other.content.replace("success", "error")),
            other.copy(toolName = "readFile"),
            other.copy(role = "ASSISTANT", toolName = null),
            receipt("missing.md"),
        )
        for (bad in invalid) {
            val cards = suggestionArtifacts(root, session, listOf(valid, bad, valid.copy(id = "repeat")))
            assertEquals(bad.id, listOf("first.md"), cards.map { it.artifactPath })
        }
    }

    @Test fun uploadedAttachmentRequiresMatchingLocalAndContainerPathsNotJustTheFileName() {
        val root = temp.newFolder("workspace")
        val ownedFile = temp.newFile("workspace/report.md")
        temp.newFolder("workspace-backup")
        val otherFile = temp.newFile("workspace-backup/report.md")
        val user = receipt("report.md").copy(role = "USER", toolName = null, content = "", attachmentsJson = metadata(ownedFile))

        assertEquals(listOf("report.md"), suggestionArtifacts(root, session, listOf(user)).map { it.artifactPath })
        assertTrue(suggestionArtifacts(root, session, listOf(user.copy(attachmentsJson = metadata(otherFile)))).isEmpty())
        assertTrue(suggestionArtifacts(root, session, listOf(user.copy(sessionId = "different-session"))).isEmpty())
    }

    private fun metadata(local: File): String = Json.encodeToString(listOf(
        AgentAttachment("report.md", "~/workspace/report.md", local.absolutePath, "text/markdown", 0L, false),
    ))

    private fun receipt(name: String) = AgentMessageEntity(
        id = name, sessionId = session, role = "TOOL", toolName = "sendFile", timestamp = 1L,
        content = """{"status":"success","data":{"files":[{"path":"~/workspace/$name"}]}}""",
    )
}
