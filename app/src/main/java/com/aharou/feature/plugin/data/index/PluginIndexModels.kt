package com.aharou.feature.plugin.data.index

import com.aharou.feature.plugin.domain.LocalizedText
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal val PluginIndexJson = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    isLenient = false
}

@Serializable
data class PluginIndexDocument(
    @SerialName("schema_version") val schemaVersion: Int,
    val plugins: List<PluginIndexPlugin> = emptyList()
)

@Serializable
data class PluginIndexPlugin(
    val id: String,
    @Serializable(with = LocalizedTextJsonSerializer::class) val name: LocalizedText,
    @Serializable(with = LocalizedTextJsonSerializer::class) val description: LocalizedText,
    val author: String,
    /** 作者展示名（如用户个人中心昵称）；为空时界面退回 [author]。 */
    @SerialName("author_display")
    @Serializable(with = LocalizedTextJsonSerializer::class)
    val authorDisplay: LocalizedText? = null,
    val repository: String,
    /** 官方仓库内托管的插件包地址；非空时优先于 GitHub Release。 */
    @SerialName("package") val packageUrl: String? = null,
    val logo: String? = null,
    val homepage: String? = null,
    val license: String? = null,
    val tags: List<String> = emptyList(),
    val version: String? = null,
    @SerialName("min_app_version") val minAppVersion: String? = null,
    /** AiCode 商店用插件接口版本作门槛；与 App 版本不同源，优先于 [minAppVersion]。 */
    @SerialName("min_plugin_api_version") val minPluginApiVersion: String? = null,
    val sha256: JsonElement? = null
)

/**
 * 索引里的名称与描述可以写成单一字符串，或语言标签到文本的映射，
 * 与插件清单的本地化文本格式一致；语言标签统一为小写、`-` 分隔。
 */
internal object LocalizedTextJsonSerializer : KSerializer<LocalizedText> {

    override val descriptor: SerialDescriptor = JsonElement.serializer().descriptor

    override fun deserialize(decoder: Decoder): LocalizedText {
        val input = decoder as? JsonDecoder
            ?: throw SerializationException("本地化文本仅支持 JSON")
        return when (val element = input.decodeJsonElement()) {
            is JsonPrimitive -> {
                if (!element.isString) throw SerializationException("本地化文本必须是字符串或语言映射")
                LocalizedText.single(element.content.trim())
            }
            is JsonObject -> {
                if (element.isEmpty()) throw SerializationException("本地化文本映射不能为空")
                val values = LinkedHashMap<String, String>()
                element.forEach { (tag, value) ->
                    val text = (value as? JsonPrimitive)?.takeIf { it.isString }?.content
                        ?: throw SerializationException("语言映射的值必须是字符串: $tag")
                    val normalized = LocalizedText.normalize(tag)
                    if (values.put(normalized, text.trim()) != null) {
                        throw SerializationException("语言标签重复: $tag")
                    }
                }
                LocalizedText(values)
            }
            else -> throw SerializationException("本地化文本必须是字符串或语言映射")
        }
    }

    override fun serialize(encoder: Encoder, value: LocalizedText) {
        val output = encoder as? JsonEncoder
            ?: throw SerializationException("本地化文本仅支持 JSON")
        if (value.values.keys == setOf(LocalizedText.DEFAULT_KEY)) {
            output.encodeString(value.values.getValue(LocalizedText.DEFAULT_KEY))
        } else {
            output.encodeJsonElement(JsonObject(value.values.mapValues { JsonPrimitive(it.value) }))
        }
    }
}

object PluginTags {
    const val PROVIDER = "provider"
    const val TOOL = "tool"
    const val SKILL = "skill"
    const val AGENT = "agent"
    const val MCP = "mcp"
    const val UI = "ui"
    const val INTEGRATION = "integration"
    const val EDITOR = "editor"
    const val OTHER = "other"

    val ALL = setOf(PROVIDER, TOOL, SKILL, AGENT, MCP, UI, INTEGRATION, EDITOR, OTHER)

    /**
     * 把索引里的标签收敛到本版本认识的集合：未知标签归入 [OTHER]。
     * 索引仓库新增标签时，旧版本 App 仍能正常展示与筛选，而不是解析失败。
     */
    fun normalize(tags: List<String>): List<String> =
        tags.map { tag -> tag.takeIf { it in ALL } ?: OTHER }.distinct()
}
