package com.aharou.feature.plugin.data

import com.aharou.feature.plugin.domain.ManifestParseResult
import com.aharou.feature.plugin.domain.PluginManifestParser
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/**
 * 把开发者目录打成插件包，复用现有 zip 校验与安装管线。
 *
 * 只接受普通文件，跳过符号链接与常见构建/依赖目录；包大小与文件数上限和安装器保持一致。
 */
object PluginDevPackageBuilder {

    /** 逐文件累计的是未压缩体积，压缩包本身另有一道上限；必须与安装器一致，
     * 否则侧载会出现「打包成功、安装被拒」且报错点远离真实原因。 */
    private val LIMITS = PluginPackageReader.Limits()
    private val SKIPPED_DIRS = setOf(".git", "node_modules", ".venv", "__pycache__", ".idea")

    fun zip(sourceDir: File, target: File) = pack(sourceDir, target, null)

    internal fun zipDev(sourceDir: File, target: File, identity: PluginDevIdentity) {
        require(sourceDir.name == identity.dirName && !Files.isSymbolicLink(sourceDir.toPath()))
        val manifest = File(sourceDir, PluginPackageReader.MANIFEST_FILE)
        require(manifest.isFile && !Files.isSymbolicLink(manifest.toPath()))
        require(manifest.length() <= PluginManifestParser.MAX_MANIFEST_BYTES)
        val text = manifest.readText()
        val parsed = PluginManifestParser.parse(text)
        require(parsed is ManifestParseResult.Success && parsed.manifest.id == identity.sourceId)
        val original = Json.parseToJsonElement(text).jsonObject
        val dev = JsonObject(original + ("id" to JsonPrimitive(identity.id))).toString().toByteArray()
        require(dev.size <= PluginManifestParser.MAX_MANIFEST_BYTES)
        pack(sourceDir, target, dev)
    }

    private fun pack(sourceDir: File, target: File, devManifest: ByteArray?) {
        require(sourceDir.isDirectory) { "not a directory: ${sourceDir.path}" }
        target.parentFile?.mkdirs()
        var files = 0
        var bytes = 0L
        ZipOutputStream(target.outputStream().buffered()).use { zip ->
            sourceDir.walkTopDown()
                .onEnter { it == sourceDir || (it.name !in SKIPPED_DIRS && !Files.isSymbolicLink(it.toPath())) }
                .filter { it.isFile && !Files.isSymbolicLink(it.toPath()) }
                .sortedBy { it.relativeTo(sourceDir).invariantSeparatorsPath }
                .forEach { file ->
                    if (file.canonicalFile.toPath().startsWith(sourceDir.canonicalFile.toPath()).not()) return@forEach
                    files++
                    val name = file.relativeTo(sourceDir).invariantSeparatorsPath
                    val replacement = devManifest?.takeIf { name == PluginPackageReader.MANIFEST_FILE }
                    val length = replacement?.size?.toLong() ?: file.length()
                    bytes += length
                    if (length > LIMITS.maxEntryBytes) throw IllegalArgumentException("file too large: ${file.name}")
                    if (files > LIMITS.maxEntries) throw IllegalArgumentException("too many files")
                    if (bytes > LIMITS.maxTotalBytes) throw IllegalArgumentException("package too large")
                    zip.putNextEntry(ZipEntry(name))
                    if (replacement != null) zip.write(replacement)
                    else file.inputStream().buffered().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
        }
        // 解压总量与压缩包体积是两道独立上限：漏了这一道仍能打出安装器会拒收的包。
        if (target.length() > LIMITS.maxArchiveBytes) {
            target.delete()
            throw IllegalArgumentException("archive too large: ${target.length()} bytes")
        }
    }
}
