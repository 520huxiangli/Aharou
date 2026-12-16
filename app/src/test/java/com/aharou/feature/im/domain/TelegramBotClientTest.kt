package com.aharou.feature.im.domain

import com.aharou.feature.im.data.repository.TelegramConfig
import com.aharou.feature.im.domain.model.ImAttachment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TelegramBotClientTest {
    private val config = TelegramConfig(baseUrl = "https://telegram.invalid/")
    private val attachment = ImAttachment(ImAttachment.Kind.FILE, fileId = "document")

    private fun client(reply: (Request) -> String): TelegramBotClient {
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(reply(request).toResponseBody())
                .build()
        }.build()
        return TelegramBotClient(http)
    }

    @Test
    fun downloadsUsingFilePathFromGetFileResult() = runBlocking {
        val requests = mutableListOf<String>()
        val client = client { request ->
            requests += "${request.method} ${request.url.encodedPath}"
            if (request.method == "POST") {
                """{"ok":true,"result":{"file_id":"document","file_path":"documents/a.txt"}}"""
            } else {
                "attachment bytes"
            }
        }
        val file = checkNotNull(client.downloadAttachment(config, attachment))
        try {
            assertEquals(listOf("POST /bot/getFile", "GET /file/bot/documents/a.txt"), requests)
            assertEquals("attachment bytes", file.readText())
        } finally {
            file.delete()
        }
    }

    @Test
    fun absentFilePathStopsBeforeDownload() = runBlocking {
        var calls = 0
        val client = client {
            calls++
            """{"ok":true,"result":{"file_id":"document"}}"""
        }
        assertNull(client.downloadAttachment(config, attachment))
        assertEquals(1, calls)
    }

    @Test(expected = CancellationException::class)
    fun getFileCancellationPropagates() {
        val client = client { throw CancellationException("cancelled") }
        runBlocking { client.downloadAttachment(config, attachment) }
    }
}
