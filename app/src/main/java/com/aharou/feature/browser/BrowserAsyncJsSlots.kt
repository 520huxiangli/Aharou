package com.aharou.feature.browser

import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/**
 * 网页也能访问桥，不能让下一次调用的标识从前一次推算出来。
 *
 * 为什么要给每次 Promise 执行绑定独立 `requestId`：
 * 旧实现共用单个 `asyncJsDeferred`，当上一条慢脚本在 30s 超时返回后，页面里的异步任务仍在跑；
 * 若它在第 31s 调回 `__aharou__.resolve(...)`，就会把下一条刚发出的调用提前决议成旧结果（跨调用串包）。
 */
internal class BrowserAsyncJsSlots {

    private val pending = ConcurrentHashMap<String, CompletableDeferred<String>>()

    fun allocate(): Pair<String, CompletableDeferred<String>> {
        val id = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<String>()
        pending[id] = deferred
        return id to deferred
    }

    fun resolve(requestId: String, value: String): Boolean =
        pending.remove(requestId)?.complete(value) ?: false

    fun reject(requestId: String, error: String): Boolean =
        pending.remove(requestId)?.complete("{\"error\":${JSONObject.quote(error)}}") ?: false

    suspend fun awaitAndClear(
        requestId: String,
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

internal class BrowserBlobRequests {
    // 未绑定工作区也是合法下载，不能和找不到请求混为一谈。
    class Request(val workspace: File?)
    private val pending = ConcurrentHashMap<String, Request>()

    fun allocate(workspace: File?): String = UUID.randomUUID().toString().also {
        pending[it] = Request(workspace)
    }

    fun take(requestId: String): Request? = pending.remove(requestId)
}
