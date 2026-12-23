package com.aharou.feature.im.domain

import com.aharou.feature.im.domain.model.ImUpdate
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

/** 只保留打开的文件描述符，进程异常退出时也不会留下可被下一次连接重放的文件。 */
internal class ImOverflowStore(private val cacheDir: File) : Closeable {
    private var file: RandomAccessFile? = null
    private val free = java.util.TreeMap<Int, ArrayDeque<Long>>()
    private var count = 0

    private fun open(): RandomAccessFile {
        val path = File.createTempFile("im-pending-", ".tmp", cacheDir)
        try {
            val handle = RandomAccessFile(path, "rw")
            if (!path.delete()) {
                handle.close()
                throw IOException("Cannot unlink temporary inbox")
            }
            file = handle
            return handle
        } finally {
            if (path.exists()) path.delete()
        }
    }

    @Synchronized
    fun put(update: ImUpdate): Slot {
        val bytes = ImUpdateCodec.encode(update, temporary = true).toString().toByteArray()
        val io = file ?: open()
        val reusable = free.ceilingEntry(bytes.size)
        val size = reusable?.key ?: bytes.size
        val offset = reusable?.value?.removeFirst() ?: io.length()
        if (reusable != null && reusable.value.isEmpty()) free.remove(size)
        try {
            io.seek(offset)
            io.write(bytes)
        } catch (e: IOException) {
            if (reusable == null) io.setLength(offset) else free.getOrPut(size) { ArrayDeque() }.addLast(offset)
            throw e
        }
        count++
        return Slot(offset, bytes.size, size)
    }

    @Synchronized
    fun read(slot: Slot): ImUpdate {
        val io = checkNotNull(file)
        val bytes = ByteArray(slot.length)
        io.seek(slot.offset)
        io.readFully(bytes)
        return ImUpdateCodec.decode(Json.parseToJsonElement(bytes.decodeToString()).jsonObject)
    }

    @Synchronized
    fun release(slot: Slot) {
        if (--count == 0) close()
        else free.getOrPut(slot.capacity) { ArrayDeque() }.addLast(slot.offset)
    }

    @Synchronized
    override fun close() {
        val io = file
        file = null
        count = 0
        free.clear()
        io?.close()
    }

    class Slot(val offset: Long, val length: Int, val capacity: Int)
}
