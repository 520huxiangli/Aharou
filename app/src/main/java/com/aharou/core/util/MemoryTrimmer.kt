package com.aharou.core.util

import android.content.ComponentCallbacks2
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 进程级共享内存缓存的统一裁剪注册表。
 *
 * 各处的 `object` 缓存（缩略图、Markdown 预处理/高亮等）注册自己的回调，
 * 由 `AIEditorApp.onTrimMemory(level)` 统一按内存压力级别触发裁剪或清空，
 * 避免 `AIEditorApp` 直接耦合所有 UI/业务缓存实现。
 */
object MemoryTrimmer {

    fun interface Listener {
        fun trim(level: Int)
    }

    private val listeners = CopyOnWriteArrayList<Listener>()

    fun register(listener: Listener) {
        listeners.addIfAbsent(listener)
    }

    fun unregister(listener: Listener) {
        listeners.remove(listener)
    }

    fun trimAll(level: Int) {
        listeners.forEach { listener ->
            runCatching { listener.trim(level) }
        }
    }

    fun clearAll() {
        trimAll(ComponentCallbacks2.TRIM_MEMORY_COMPLETE)
    }
}
