package com.aharou.feature.browser

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
internal data class BrowserTabSnapshot(
    val tabURLs: Map<Int, String>,
    val selectedTabId: Int,
    val sessionViewportWidth: Int = 0,
    val sessionViewportHeight: Int = 0,
)

internal class BrowserTabStateWriter(
    ioScope: CoroutineScope,
    private val directory: () -> File,
    private val onFailure: (Exception) -> Unit,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val operations = Channel<() -> Unit>(Channel.UNLIMITED)

    init {
        // 读也必须排在已提交的写之后，否则快速切回会话时会恢复旧标签。
        ioScope.launch {
            for (operation in operations) operation()
        }
    }

    fun save(sessionId: String, snapshot: BrowserTabSnapshot) {
        operations.trySend {
            try {
                val dir = directory().apply { mkdirs() }
                val target = File(dir, "$sessionId.json")
                val temp = File.createTempFile("tabs-", ".tmp", dir)
                try {
                    temp.writeText(json.encodeToString(snapshot))
                    Files.move(
                        temp.toPath(), target.toPath(),
                        StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING,
                    )
                } finally {
                    temp.delete()
                }
            } catch (e: Exception) {
                onFailure(e)
            }
        }.getOrThrow()
    }

    suspend fun load(sessionId: String): BrowserTabSnapshot? {
        val result = CompletableDeferred<BrowserTabSnapshot?>()
        operations.send {
            val snapshot = try {
                val file = File(directory(), "$sessionId.json")
                if (file.exists()) json.decodeFromString<BrowserTabSnapshot>(file.readText()) else null
            } catch (e: Exception) {
                onFailure(e)
                null
            }
            result.complete(snapshot)
        }
        return result.await()
    }
}
