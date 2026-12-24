package com.aharou.feature.settings.data.repository

import com.aharou.feature.agent.domain.container.ContainerProfile
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal object ContainerProfileCodec {
    private val json = Json { ignoreUnknownKeys = true }
    private val serializer = ListSerializer(ContainerProfile.serializer())

    fun encode(profiles: List<ContainerProfile>): String = json.encodeToString(serializer, profiles)

    fun decode(raw: String?): List<ContainerProfile>? {
        if (raw == null) return emptyList()
        return try {
            json.decodeFromString(serializer, raw)
        } catch (_: IllegalArgumentException) {
            // 旧版使用全限定类名；只迁移类型字段，不替换 URI、参数和环境变量中的同名片段。
            try {
                val profiles = json.parseToJsonElement(raw).jsonArray.map { entry ->
                    val profile = entry.jsonObject
                    val source = profile.getValue("rootfsSource").jsonObject
                    val old = source.getValue("type").jsonPrimitive.content
                    val type = when (old.substringAfterLast(".RootfsSource.", "")) {
                        "Asset" -> "asset"
                        "LocalFile" -> "local_file"
                        "RemoteSsh" -> "remote_ssh"
                        else -> return@map entry
                    }
                    val migrated = JsonObject(source + ("type" to JsonPrimitive(type)))
                    JsonObject(profile + ("rootfsSource" to migrated))
                }
                json.decodeFromJsonElement(serializer, JsonArray(profiles))
            } catch (_: IllegalArgumentException) {
                null
            } catch (_: NoSuchElementException) {
                null
            }
        }
    }
}
