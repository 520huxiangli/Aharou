package com.aharou.feature.im.domain

import com.aharou.feature.im.domain.model.ImUpdate
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 普通消息按聊天轮转；审批和停止不占用执行名额。 */
internal class ImDeliveryQueue(
    private val scope: CoroutineScope,
    private val parallelism: Int,
    cacheDir: File,
    private val process: suspend (ImUpdate) -> Unit
) {
    private sealed interface Entry {
        class Resident(val update: ImUpdate) : Entry
        class Spilled(val slot: ImOverflowStore.Slot) : Entry
    }

    private val waiting = linkedMapOf<String, ArrayDeque<Entry>>()
    private val active = mutableSetOf<String>()
    private val space = Channel<Unit>(Channel.CONFLATED)
    private val overflow = ImOverflowStore(cacheDir)
    private var resident = 0
    private var spilled = 0

    init {
        scope.coroutineContext[Job]?.invokeOnCompletion { runCatching { overflow.close() } }
    }

    suspend fun add(chat: String, update: ImUpdate) {
        // 轮询是唯一生产者。空间不足时保留手中这条，等已有消息出队，而非跳过并推进游标。
        while (true) {
            synchronized(this) {
                if (resident < RESIDENT_LIMIT) {
                    resident++
                    enqueue(chat, Entry.Resident(update))
                    return
                }
            }
            val slot = try {
                withContext(Dispatchers.IO) { overflow.put(update) }
            } catch (_: IOException) {
                space.receive()
                continue
            }
            synchronized(this) {
                spilled++
                enqueue(chat, Entry.Spilled(slot))
            }
            return
        }
    }

    private fun enqueue(chat: String, entry: Entry) {
        waiting.getOrPut(chat) { ArrayDeque() }.addLast(entry)
        dispatch()
    }

    private fun dispatch() {
        while (scope.isActive && active.size < parallelism) {
            val chat = waiting.keys.firstOrNull { it !in active } ?: return
            val queue = checkNotNull(waiting.remove(chat))
            val entry = queue.removeFirst()
            if (queue.isNotEmpty()) waiting[chat] = queue
            if (entry is Entry.Resident) resident--
            active.add(chat)
            space.trySend(Unit)
            scope.launch {
                try {
                    when (entry) {
                        is Entry.Resident -> process(entry.update)
                        is Entry.Spilled -> {
                            val update = withContext(Dispatchers.IO) { overflow.read(entry.slot) }
                            process(update)
                            withContext(Dispatchers.IO) { overflow.release(entry.slot) }
                        }
                    }
                } finally {
                    finished(chat, entry)
                }
            }
        }
    }

    @Synchronized
    private fun finished(chat: String, entry: Entry) {
        if (entry is Entry.Spilled) spilled--
        active.remove(chat)
        dispatch()
        space.trySend(Unit)
    }

    suspend fun beforePoll() {
        // 下一页也可能包含审批或 /stop，不在这里等待整个积压清空。
        if (synchronized(this) { spilled > 0 }) delay(1_000L)
    }

    private companion object {
        const val RESIDENT_LIMIT = 128
    }
}
