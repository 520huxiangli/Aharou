package com.aharou.feature.terminal.domain

// 系统可能延迟投递启动请求，服务只能按当前仍活跃的来源重建通知，不能重放过期的加减计数。
internal class KeepaliveSessions {
    private val paths = linkedMapOf<String, String>()

    @Synchronized
    fun register(key: String, path: String?): Boolean = paths.put(key, path.orEmpty()) != path.orEmpty()

    @Synchronized
    fun remove(key: String): Boolean = paths.remove(key) != null

    @Synchronized
    fun snapshot(): List<String> = paths.values.toList()
}
