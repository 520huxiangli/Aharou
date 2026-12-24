package com.aharou.feature.plugin.data

import com.aharou.feature.plugin.domain.PluginApi
import com.aharou.feature.plugin.domain.PluginErrorCode
import com.aharou.feature.plugin.domain.PluginInstallResult
import com.aharou.feature.plugin.domain.PluginManager
import com.aharou.feature.plugin.domain.PluginManifestParser
import com.aharou.feature.plugin.domain.PluginPreviewResult
import java.io.File
import java.util.zip.ZipFile
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PluginDevPackageBuilderTest {
    @get:Rule val tmp = TemporaryFolder()

    private val identity = PluginDevIdentity("sample.widget", "working-copy")
    private val source by lazy {
        tmp.newFolder(identity.dirName).apply {
            resolve("plugin.json").writeText(manifest(identity.sourceId))
            resolve("index.html").writeText("<html></html>")
        }
    }
    private val manager by lazy { PluginManager(tmp.newFolder("plugins"), PluginApi.VERSION, { 1L }) }

    private fun manifest(id: String) = """{
        "manifestVersion":1,"id":"$id","publisher":"sample","version":"1.0.0",
        "name":"Widget","description":"Sample","license":"MIT",
        "repository":"https://example.org/sample/widget","engines":{"pluginApi":"^1.0.0"},
        "contributes":{"configPage":"index.html"}
    }""".trimIndent()

    private fun archive(dev: Boolean): File = tmp.newFile().also {
        if (dev) PluginDevPackageBuilder.zipDev(source, it, identity)
        else PluginDevPackageBuilder.zip(source, it)
    }

    private suspend fun preview(dev: Boolean, auto: Boolean = false) = archive(dev).inputStream().use {
        if (dev) manager.previewDev(it, identity, auto) else manager.preview(it)
    }

    @Test fun identityIsValidStableAndBoundToBothSourceAndDirectory() {
        val longId = "${"a".repeat(32)}.${"z".repeat(32)}"
        val devId = PluginDevIdentity(longId, "one").id
        assertTrue(PluginManifestParser.isValidPluginId(devId))
        assertNotEquals(longId, devId)
        assertEquals(devId, PluginDevIdentity(longId, "one").id)
        assertNotEquals(devId, PluginDevIdentity(longId, "two").id)
        assertNotEquals(devId, PluginDevIdentity(longId.dropLast(1), "one").id)
    }

    @Test fun onlyDevArchiveIsRewrittenAndSourceChangesInvalidateSelection() {
        val original = manifest(identity.sourceId)
        archive(true)
        assertEquals(original, source.resolve("plugin.json").readText())
        ZipFile(archive(false)).use { zip ->
            assertEquals(original, zip.getInputStream(zip.getEntry("plugin.json")).bufferedReader().use { it.readText() })
        }
        source.resolve("plugin.json").writeText(manifest("sample.changed"))
        assertThrows(IllegalArgumentException::class.java) { archive(true) }
    }

    @Test fun devUpdateDoesNotInvalidateUnrelatedPreviewOrTouchProductionData() = runBlocking {
        val prod = (preview(false) as PluginPreviewResult.Ready).preview
        val dev = (preview(true) as PluginPreviewResult.Ready).preview
        assertEquals(identity.id, dev.manifest.id)
        assertTrue(manager.install(dev.token, identity.origin) is PluginInstallResult.Installed)
        assertTrue(manager.install(prod.token) is PluginInstallResult.Installed)
        assertTrue(manager.setEnabled(prod.manifest.id, true))
        val data = manager.dataDirFor(prod.manifest.id).apply { mkdirs() }.resolve("state")
        data.writeText("production")
        val update = (preview(false) as PluginPreviewResult.Ready).preview
        val reload = (preview(true, auto = true) as PluginPreviewResult.Ready).preview
        assertTrue(manager.install(reload.token, identity.origin) is PluginInstallResult.Installed)
        assertTrue(manager.install(update.token) is PluginInstallResult.Installed)
        manager.refresh()
        assertTrue(manager.plugins.value.single { it.id == prod.manifest.id }.record.enabled)
        assertFalse(manager.plugins.value.single { identity.owns(it.record) }.record.enabled)
        assertNotEquals(manager.installDirFor(identity.id), manager.installDirFor(identity.sourceId))
        assertFalse(manager.dataDirFor(identity.id).resolve("state").exists())
        assertEquals("production", data.readText())
    }

    @Test fun collidingLocalInstallCannotBeOverwrittenOrToggledAsDev() = runBlocking {
        val dev = (preview(true) as PluginPreviewResult.Ready).preview
        val local = archive(true).inputStream().use { manager.preview(it) } as PluginPreviewResult.Ready
        assertTrue(manager.install(local.preview.token) is PluginInstallResult.Installed)
        assertTrue(manager.install(dev.token, identity.origin) is PluginInstallResult.Failed)
        assertTrue(manager.discard(dev.token))
        assertFalse(identity.owns(manager.plugins.value.single().record))
        val conflict = preview(true) as PluginPreviewResult.Failed
        assertEquals(PluginErrorCode.DUPLICATE_ID, conflict.errors.first().code)
    }

    @Test fun autoReloadNeverReinstallsAfterUninstallOrReplacesManualPreview() = runBlocking {
        assertTrue(preview(true, auto = true) is PluginPreviewResult.Failed)
        val initial = (preview(true) as PluginPreviewResult.Ready).preview
        assertTrue(manager.install(initial.token, identity.origin) is PluginInstallResult.Installed)
        val reload = (preview(true, auto = true) as PluginPreviewResult.Ready).preview
        val manual = (preview(true) as PluginPreviewResult.Ready).preview
        assertTrue(manager.install(reload.token, identity.origin) is PluginInstallResult.Failed)
        assertTrue(manager.discard(reload.token))
        assertTrue(preview(true, auto = true) is PluginPreviewResult.Failed)
        assertTrue(manager.install(manual.token, identity.origin) is PluginInstallResult.Installed)
        assertTrue(archive(true).inputStream().use { manager.preview(it) } is PluginPreviewResult.Failed)
        val next = (preview(true, auto = true) as PluginPreviewResult.Ready).preview
        manager.uninstall(identity.id)
        assertTrue(manager.install(next.token, identity.origin) is PluginInstallResult.Failed)
        assertTrue(manager.plugins.value.isEmpty())
    }
}
