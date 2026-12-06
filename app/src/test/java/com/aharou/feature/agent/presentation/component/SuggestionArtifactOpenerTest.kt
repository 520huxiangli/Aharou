package com.aharou.feature.agent.presentation.component

import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SuggestionArtifactOpenerTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun sameRelativePathResolvesOnlyAgainstTheSpecifiedWorkspace() {
        val first = temp.newFolder("first")
        val second = temp.newFolder("second")
        val relative = "outputs/report.md"
        temp.newFolder("first", "outputs")
        temp.newFolder("second", "outputs")
        val firstFile = temp.newFile("first/$relative")
        val secondFile = temp.newFile("second/$relative")

        assertEquals(firstFile.canonicalFile, resolveSuggestionArtifact(first.path, relative))
        assertEquals(secondFile.canonicalFile, resolveSuggestionArtifact(second.path, relative))
        Files.delete(firstFile.toPath())
        assertNull(resolveSuggestionArtifact(first.path, relative))
        assertEquals(secondFile.canonicalFile, resolveSuggestionArtifact(second.path, relative))
    }

    @Test fun onlyAnExistingRegularFileAtAnUnambiguousRelativePathCanBeOpened() {
        val root = temp.newFolder("workspace")
        temp.newFolder("workspace", "outputs")
        val report = temp.newFile("workspace/report.md")
        for (invalid in listOf("", " ", report.absolutePath, ".", "./report.md", "outputs/../report.md", "outputs//file", "outputs")) {
            assertNull(invalid, resolveSuggestionArtifact(root.path, invalid))
        }
        assertNull(resolveSuggestionArtifact("workspace", "report.md"))
    }

    @Test fun symlinkIntoASiblingWithTheSamePrefixDoesNotConferOwnership() {
        val root = temp.newFolder("workspace")
        val sibling = temp.newFolder("workspace-backup")
        val outside = temp.newFile("workspace-backup/report.md")
        Files.createSymbolicLink(root.resolve("shortcut").toPath(), sibling.toPath())
        Files.createSymbolicLink(root.resolve("report.md").toPath(), outside.toPath())

        assertNull(resolveSuggestionArtifact(root.path, "shortcut/report.md"))
        assertNull(resolveSuggestionArtifact(root.path, "report.md"))
    }
}
