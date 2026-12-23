package com.aharou.feature.im.domain

import android.util.AtomicFile
import com.google.gson.JsonParser
import com.google.gson.stream.JsonReader
import com.aharou.feature.im.domain.model.ImAttachment
import com.aharou.feature.im.domain.model.ImCallbackQuery
import com.aharou.feature.im.domain.model.ImInboundMessage
import com.aharou.feature.im.domain.model.ImUpdate
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put

internal class TelegramInbox(directory: File, accountId: Long) {
    private val file = AtomicFile(File(directory.apply { mkdirs() }, "$accountId.json"))
    private val ids = linkedSetOf<Long>()
    val hasPending: Boolean get() = ids.isNotEmpty()
    var nextOffset: Long = 0L
        private set

    init {
        if (file.baseFile.exists() || File(file.baseFile.path + ".bak").exists()) {
            file.openRead().use { input ->
                nextOffset = scan(input) { ids.add(it.get("id").asLong) }
            }
        }
    }

    // 读旧快照的文件描述符必须先于 startWrite 打开，兼容 AtomicFile 的 .bak 与 .new 两种实现。
    private inline fun scan(input: java.io.InputStream, visit: (com.google.gson.JsonObject) -> Unit): Long {
        var next: Long? = null
        var found = false
        JsonReader(input.bufferedReader()).use { reader ->
            reader.beginObject()
            while (reader.hasNext()) {
                when (reader.nextName()) {
                    "next" -> next = reader.nextLong()
                    "updates" -> {
                        reader.beginArray()
                        while (reader.hasNext()) visit(JsonParser.parseReader(reader).asJsonObject)
                        reader.endArray()
                        found = true
                    }
                    else -> reader.skipValue()
                }
            }
            reader.endObject()
        }
        check(found)
        return checkNotNull(next)
    }

    suspend fun replay(visit: suspend (ImUpdate) -> Unit) {
        if (hasPending) file.openRead().use { input ->
            scan(input) { visit(ImUpdateCodec.decode(Json.parseToJsonElement(it.toString()).jsonObject)) }
        }
    }

    fun pending(): List<ImUpdate> = buildList {
        if (hasPending) file.openRead().use { input ->
            scan(input) { add(ImUpdateCodec.decode(Json.parseToJsonElement(it.toString()).jsonObject)) }
        }
    }

    fun append(batch: List<ImUpdate>) {
        val added = batch.filter { it.updateId >= nextOffset && it.updateId !in ids }.distinctBy { it.updateId }
        if (added.isEmpty()) return
        val next = maxOf(nextOffset, added.maxOf { it.updateId } + 1)
        write(added, emptySet(), next)
        added.forEach { ids.add(it.updateId) }
        nextOffset = next
    }

    fun remove(ids: List<Long>) {
        if (ids.none { it in this.ids }) return
        val removed = ids.toSet()
        write(emptyList(), removed, nextOffset)
        this.ids.removeAll(removed)
    }

    private fun write(added: List<ImUpdate>, removed: Set<Long>, next: Long) {
        val old = if (hasPending) file.openRead() else null
        old.use { input ->
            val stream = file.startWrite()
            try {
                val out = stream.bufferedWriter()
                out.write("{\"next\":$next,\"updates\":[")
                var first = true
                fun emit(value: String) {
                    if (!first) out.write(",")
                    out.write(value)
                    first = false
                }
                if (input != null) scan(input) { if (it.get("id").asLong !in removed) emit(it.toString()) }
                added.forEach { emit(ImUpdateCodec.encode(it).toString()) }
                out.write("]}")
                out.flush()
                file.finishWrite(stream)
            } catch (e: Throwable) {
                file.failWrite(stream)
                throw e
            }
        }
    }

}

internal object ImUpdateCodec {
    fun encode(update: ImUpdate, temporary: Boolean = false): JsonObject = buildJsonObject {
        put("id", update.updateId)
        when (update) {
            is ImUpdate.Callback -> {
                val cb = update.callback
                put("type", "callback")
                put("chat", cb.chatId)
                put("sender", cb.senderId)
                put("message", cb.messageId)
                put("callback", cb.id)
                put("data", cb.data)
            }
            is ImUpdate.Message -> {
                val msg = update.msg
                put("type", "message")
                put("chat", msg.chatId)
                put("sender", msg.senderId)
                put("message", msg.messageId)
                put("senderName", msg.senderName)
                put("title", msg.chatTitle)
                put("text", msg.text)
                put("group", msg.isGroup)
                put("reply", msg.replyToSenderId?.let(::JsonPrimitive) ?: JsonNull)
                put("mentions", msg.mentionsBot)
                if (temporary) {
                    msg.replyToText?.let { put("quoted", it) }
                    msg.contextToken?.let { put("context", it) }
                }
                put("attachments", JsonArray(msg.attachments.map { att -> buildJsonObject {
                    put("kind", att.kind.name)
                    put("fileId", att.fileId)
                    if (temporary) att.url?.let { put("url", it) }
                    put("name", att.fileName)
                    put("mime", att.mimeType)
                    put("size", att.sizeBytes)
                } }))
            }
        }
    }

    fun decode(obj: JsonObject): ImUpdate {
        fun text(key: String) = obj.getValue(key).jsonPrimitive.content
        val id = obj.getValue("id").jsonPrimitive.long
        if (text("type") == "callback") return ImUpdate.Callback(ImCallbackQuery(
            id, text("callback"), text("chat"), text("sender"), text("message"), text("data")
        ))
        return ImUpdate.Message(ImInboundMessage(
            updateId = id,
            chatId = text("chat"),
            senderId = text("sender"),
            senderName = text("senderName"),
            chatTitle = text("title"),
            text = text("text"),
            isGroup = obj.getValue("group").jsonPrimitive.boolean,
            messageId = text("message"),
            replyToSenderId = obj["reply"]?.jsonPrimitive?.contentOrNull,
            mentionsBot = obj.getValue("mentions").jsonPrimitive.boolean,
            contextToken = obj["context"]?.jsonPrimitive?.contentOrNull,
            replyToText = obj["quoted"]?.jsonPrimitive?.contentOrNull,
            attachments = obj.getValue("attachments").jsonArray.map { value ->
                val att = value.jsonObject
                ImAttachment(
                    kind = ImAttachment.Kind.valueOf(att.getValue("kind").jsonPrimitive.content),
                    fileId = att.getValue("fileId").jsonPrimitive.content,
                    url = att["url"]?.jsonPrimitive?.contentOrNull,
                    fileName = att.getValue("name").jsonPrimitive.content,
                    mimeType = att.getValue("mime").jsonPrimitive.content,
                    sizeBytes = att.getValue("size").jsonPrimitive.long
                )
            }
        ))
    }
}
