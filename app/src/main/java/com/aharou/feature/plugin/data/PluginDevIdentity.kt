package com.aharou.feature.plugin.data

import com.aharou.feature.plugin.domain.PluginInstallOrigin
import com.aharou.feature.plugin.domain.PluginManifestParser
import java.security.MessageDigest

internal class PluginDevIdentity(val sourceId: String, val dirName: String) {
    init {
        require(PluginManifestParser.isValidPluginId(sourceId))
        require(dirName.isNotEmpty() && dirName != "." && dirName != ".." && '/' !in dirName)
    }

    val origin = PluginInstallOrigin(kind = PluginInstallOrigin.KIND_DEV, sourceName = "$sourceId/$dirName")

    // 发布者必须保持不变，第二段最多 32 个字符；同一源码的不同工作副本也要隔离。
    val id: String = run {
        val digest = MessageDigest.getInstance("SHA-256").digest("$sourceId/$dirName".toByteArray())
        val suffix = digest.take(10).joinToString("") { "%02x".format(it) }
        val publisher = sourceId.substringBefore('.')
        val name = sourceId.substringAfter('.').take(7)
        val candidate = "$publisher.dev-$name-$suffix"
        if (candidate != sourceId) candidate else "$publisher.dev-$suffix"
    }

    fun owns(record: PluginRecord): Boolean = record.id == id &&
        record.origin == origin.kind && record.sourceName == origin.sourceName
}
