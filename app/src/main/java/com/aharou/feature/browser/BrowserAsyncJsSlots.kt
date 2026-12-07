package com.aharou.feature.browser

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/**
 * WebView 异步 JS 桥接回调复用槽（按递增 `requestId` 精确对号入座）。
 *
 * 为什么要给每次 Promise 执行绑定独立 `requestId`：
 * 旧实现共用单个 `asyncJsDeferred`，当上一条慢脚本在 30s 超时返回后，页面里的异步任务仍在跑；
 * 若它在第 31s 调回 `__aharou__.resolve(...)`，就会把下一条刚发出的调用提前决议成旧结果（跨调用串包）。
 */
internal class BrowserAsyncJsSlots {

    private val nextId = AtomicLong(1L)
    private val pending = ConcurrentHashMap<Long, CompletableDeferred<String>>()

    fun allocate(): Pair<Long, CompletableDeferred<String>> {
        val id = nextId.getAndIncrement()
        val deferred = CompletableDeferred<String>()
        pending[id] = deferred
        return id to deferred
    }

    fun resolve(requestId: Long, value: String): Boolean =
        pending.remove(requestId)?.complete(value) ?: false

    fun reject(requestId: Long, error: String): Boolean =
        pending.remove(requestId)?.complete("{\"error\":${JSONObject.quote(error)}}") ?: false

    suspend fun awaitAndClear(
        requestId: Long,
        deferred: CompletableDeferred<String>,
        timeoutMs: Long,
    ): String? {
        return try {
            withTimeoutOrNull(timeoutMs) { deferred.await() }
        } finally {
            pending.remove(requestId, deferred)
        }
    }

    fun activeCount(): Int = pending.size
}
