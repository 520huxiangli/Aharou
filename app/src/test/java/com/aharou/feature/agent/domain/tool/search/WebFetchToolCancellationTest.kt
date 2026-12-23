package com.aharou.feature.agent.domain.tool.search

import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.buffer
import okio.source
import org.junit.Assert.assertTrue
import org.junit.Test

class WebFetchToolCancellationTest {
    @Test fun cancellationBeforeHeadersCancelsCall() = verifyCancellation(duringRead = false)

    @Test fun cancellationDuringRedirectedBodyReadCancelsActiveCallAndClosesBody() =
        verifyCancellation(duringRead = true)

    private fun verifyCancellation(duringRead: Boolean) = runBlocking {
        val entered = CompletableDeferred<Call>()
        val release = CountDownLatch(1)
        val closed = CountDownLatch(1)
        fun block(call: Call): Nothing {
            entered.complete(call)
            release.await(10, TimeUnit.SECONDS)
            throw IOException("fixture stopped")
        }
        val client = OkHttpClient.Builder().followRedirects(false).addInterceptor { chain ->
            val call = chain.call()
            if (!duringRead) block(call)
            val response = Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).message("fixture")
            if (chain.request().url.encodedPath == "/start") {
                response.code(302).header("Location", "/body").body("".toResponseBody()).build()
            } else {
                val stream = object : InputStream() {
                    override fun read(): Int = block(call)
                    override fun close() { closed.countDown() }
                }
                response.code(200).body(stream.source().buffer().asResponseBody()).build()
            }
        }.build()
        val job = launch {
            WebFetchTool(client).execute(mapOf("url" to JsonPrimitive("https://fixture.invalid/start")))
        }
        try {
            val active = withTimeout(5_000) { entered.await() }
            withTimeout(2_000) { job.cancelAndJoin() }
            assertTrue(active.isCanceled())
            assertTrue(job.isCancelled)
        } finally {
            release.countDown()
            job.cancelAndJoin()
        }
        if (duringRead) assertTrue(closed.await(3, TimeUnit.SECONDS))
    }
}
