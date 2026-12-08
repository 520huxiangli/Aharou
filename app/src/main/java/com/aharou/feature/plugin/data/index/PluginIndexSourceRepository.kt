package com.aharou.feature.plugin.data.index

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.aharou.core.datastore.preferencesCorruptionHandler
import dagger.hilt.android.qualifiers.ApplicationContext
import java.net.URI
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

private val Context.pluginIndexDataStore by preferencesDataStore(
    name = "plugin_index_sources",
    corruptionHandler = preferencesCorruptionHandler
)

/** 一个索引来源。身份由规范化地址派生，改显示名称不会改变来源身份。 */
data class PluginIndexSource(
    val id: String,
    val name: String,
    val indexUrl: String,
    val official: Boolean,
    /** 宿主内置来源：与官方源一样不可被用户删除或编辑。 */
    val builtin: Boolean = false,
    val lastFetchedAt: Long = 0
) {
    val rootUrl: String get() = indexUrl.substringBeforeLast('/') + "/"
}

object PluginIndexDefaults {
    const val OFFICIAL_URL = "https://cnb.cool/huxiangli/aharou-plugins/-/git/raw/main/plugins/index.json"
    const val OFFICIAL_NAME = "Aharou 官方插件"
    const val OFFICIAL_ID = "aharou.official"

    /** 上游 AiCode 官方商店：插件清单与 Aharou 同源，作为内置来源直接接入。 */
    const val AICODE_URL = "https://raw.githubusercontent.com/jieapi/AiCode-Plugins-Store/main/index.json"
    const val AICODE_NAME = "AiCode 插件商店"
    const val AICODE_ID = "aicode.official"

    val official = PluginIndexSource(
        id = OFFICIAL_ID,
        name = OFFICIAL_NAME,
        indexUrl = OFFICIAL_URL,
        official = true,
        builtin = true
    )

    val aicode = PluginIndexSource(
        id = AICODE_ID,
        name = AICODE_NAME,
        indexUrl = AICODE_URL,
        official = false,
        builtin = true
    )
}

@Serializable
private data class StoredSource(
    val id: String,
    val name: String,
    val indexUrl: String,
    val lastFetchedAt: Long = 0
)

@Serializable
private data class StoredSources(val sources: List<StoredSource> = emptyList())

/**
 * 索引来源的持久化。官方来源永远由宿主常量提供且固定排在最前；
 * 自定义来源只有一个按行编辑的地址列表，列表顺序就是商店里各来源条目的叠加顺序。
 */
@Singleton
class PluginIndexSourceRepository @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    val sources: Flow<List<PluginIndexSource>> = context.pluginIndexDataStore.data.map { preferences ->
        val stored = preferences[KEY]?.let { raw ->
            runCatching { PluginIndexJson.decodeFromString<StoredSources>(raw) }.getOrNull()
        } ?: StoredSources()
        buildList {
            add(
                PluginIndexDefaults.official.copy(
                    lastFetchedAt = stored.sources.firstOrNull { it.id == PluginIndexDefaults.OFFICIAL_ID }?.lastFetchedAt ?: 0
                )
            )
            add(
                PluginIndexDefaults.aicode.copy(
                    lastFetchedAt = stored.sources.firstOrNull { it.id == PluginIndexDefaults.AICODE_ID }?.lastFetchedAt ?: 0
                )
            )
            stored.sources
                .filter { it.id != PluginIndexDefaults.OFFICIAL_ID && it.id != PluginIndexDefaults.AICODE_ID }
                .map { it.toModel() }
                .forEach(::add)
        }
    }

    /** 自定义来源地址，顺序即展示顺序；官方来源不在其中。 */
    val customIndexUrls: Flow<List<String>> = sources.map { list ->
        list.filterNot { it.official || it.builtin }.map { it.indexUrl }
    }

    /** 用输入行整体替换自定义来源；空行、无效地址与重复地址会被忽略，其余保持输入顺序。 */
    suspend fun setCustomSources(lines: List<String>): Result<Unit> = runCatching {
        val existing = sources.first().filterNot { it.official || it.builtin }.associateBy { it.indexUrl }
        val next = linkedMapOf<String, PluginIndexSource>()
        lines.forEach { raw ->
            val url = runCatching { normalizeIndexUrl(raw) }.getOrNull() ?: return@forEach
            if (url in next) return@forEach
            next[url] = existing[url] ?: PluginIndexSource(
                id = sourceId(url),
                name = defaultName(url),
                indexUrl = url,
                official = false
            )
        }
        updateStored { stored ->
            val builtinEntries = stored.sources.filter {
                it.id == PluginIndexDefaults.OFFICIAL_ID || it.id == PluginIndexDefaults.AICODE_ID
            }
            stored.copy(sources = builtinEntries + next.values.map { it.toStored() })
        }
    }

    /** 记录最近一次成功拉取时间，仅用于离线展示。 */
    suspend fun markFetched(id: String, fetchedAt: Long) {
        updateStored { stored ->
            when {
                stored.sources.any { it.id == id } -> stored.copy(
                    sources = stored.sources.map {
                        if (it.id == id) it.copy(lastFetchedAt = fetchedAt) else it
                    }
                )
                id == PluginIndexDefaults.OFFICIAL_ID -> stored.copy(
                    sources = stored.sources + StoredSource(
                        id = PluginIndexDefaults.OFFICIAL_ID,
                        name = PluginIndexDefaults.OFFICIAL_NAME,
                        indexUrl = PluginIndexDefaults.OFFICIAL_URL,
                        lastFetchedAt = fetchedAt
                    )
                )
                id == PluginIndexDefaults.AICODE_ID -> stored.copy(
                    sources = stored.sources + StoredSource(
                        id = PluginIndexDefaults.AICODE_ID,
                        name = PluginIndexDefaults.AICODE_NAME,
                        indexUrl = PluginIndexDefaults.AICODE_URL,
                        lastFetchedAt = fetchedAt
                    )
                )
                else -> stored
            }
        }
    }

    private suspend fun updateStored(block: (StoredSources) -> StoredSources) {
        context.pluginIndexDataStore.edit { preferences ->
            val current = preferences[KEY]?.let { raw ->
                runCatching { PluginIndexJson.decodeFromString<StoredSources>(raw) }.getOrNull()
            } ?: StoredSources()
            preferences[KEY] = PluginIndexJson.encodeToString(block(current))
        }
    }

    private fun StoredSource.toModel() = PluginIndexSource(
        id = id,
        name = name,
        indexUrl = indexUrl,
        official = false,
        lastFetchedAt = lastFetchedAt
    )

    private fun PluginIndexSource.toStored() = StoredSource(
        id = id,
        name = name,
        indexUrl = indexUrl,
        lastFetchedAt = lastFetchedAt
    )

    private companion object {
        val KEY = stringPreferencesKey("sources_json")

        fun normalizeIndexUrl(raw: String): String {
            val text = raw.trim()
            val uri = URI(text)
            require(uri.scheme == "https" || uri.scheme == "http") { "scheme" }
            require(uri.host != null) { "host" }
            require(uri.userInfo == null) { "userInfo" }
            require(!text.contains('#')) { "fragment" }
            return text
        }

        /** 自定义来源没有单独的名称输入，用主机名作展示名。 */
        fun defaultName(indexUrl: String): String =
            runCatching { URI(indexUrl).host }.getOrNull() ?: indexUrl

        fun sourceId(indexUrl: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(indexUrl.toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }.take(24)
        }
    }
}
