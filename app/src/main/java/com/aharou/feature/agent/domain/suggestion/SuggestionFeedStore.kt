package com.aharou.feature.agent.domain.suggestion

import android.content.Context
import android.util.AtomicFile
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.FileNotFoundException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal data class SuggestionFeedKey(val sessionId: String?, val projectRoot: String?) {
    val fileName: String
        get() {
            val fields = listOf(projectRoot, sessionId).joinToString("") { value ->
                if (value == null) "-1:" else "${value.length}:$value"
            }
            return stableSuggestionId(fields) + ".json"
        }
}

internal fun stableSuggestionId(text: String): String = MessageDigest.getInstance("SHA-256")
    .digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

@Singleton
class SuggestionFeedStore @Inject constructor(@ApplicationContext context: Context) {
    private val directory = File(context.noBackupFilesDir, "suggestion-feeds")
    private val json = Json { ignoreUnknownKeys = true }
    private val entries = ConcurrentHashMap<SuggestionFeedKey, Entry>()

    private class Entry {
        val writes = Mutex()
        val state = MutableStateFlow<AboutYouSnapshot?>(null)
    }

    internal fun observe(key: SuggestionFeedKey): Flow<AboutYouSnapshot> = flow {
        read(key)
        emitAll(entries.getValue(key).state.filterNotNull())
    }

    internal suspend fun read(key: SuggestionFeedKey): AboutYouSnapshot = change(key) { it }

    internal suspend fun change(
        key: SuggestionFeedKey,
        transform: (AboutYouSnapshot) -> AboutYouSnapshot,
    ): AboutYouSnapshot = withContext(Dispatchers.IO) {
        val entry = entries.computeIfAbsent(key) { Entry() }
        entry.writes.withLock {
            val file = AtomicFile(File(directory, key.fileName))
            val previous = entry.state.value ?: try {
                file.openRead().bufferedReader(Charsets.UTF_8).use { json.decodeFromString<AboutYouSnapshot>(it.readText()) }
            } catch (e: FileNotFoundException) {
                if (file.baseFile.exists()) throw e
                AboutYouSnapshot()
            }
            val next = transform(previous)
            if (next != previous) {
                val bytes = json.encodeToString(next).toByteArray(Charsets.UTF_8)
                val stream = file.startWrite()
                try {
                    stream.write(bytes)
                    file.finishWrite(stream)
                } catch (error: Throwable) {
                    file.failWrite(stream)
                    throw error
                }
            }
            entry.state.value = next
            next
        }
    }
}
