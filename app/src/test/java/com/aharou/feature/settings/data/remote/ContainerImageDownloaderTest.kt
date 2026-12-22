package com.aharou.feature.settings.data.remote

import android.content.Context
import io.mockk.every
import io.mockk.mockk
import java.io.IOException
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ContainerImageDownloaderTest {
    @get:Rule val folder = TemporaryFolder()
    private val downloader = ContainerImageDownloader(mockk<Context> {
        every { getString(any()) } returns "checksum failed"
    })
    private val dest by lazy { folder.newFile("image.tar.xz").apply { writeText("old") } }
    private val part by lazy { ContainerImageDownloader.partialFileFor(folder.root, dest.name) }
    private val checksum by lazy {
        ContainerImageDownloader.sha256OfFile(folder.newFile("reference").apply { writeText("abcdef") })
    }
    private val ranges = mutableListOf<String?>()
    private val progress = mutableListOf<Triple<Long, Long, Long>>()

    private data class Reply(
        val code: Int,
        val text: String,
        val range: String? = null,
        val length: Long = text.length.toLong()
    )

    private suspend fun download(vararg replies: Reply, digest: String? = checksum) {
        ranges.clear()
        progress.clear()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val reply = replies.getOrNull(ranges.size) ?: throw IOException("Unexpected extra request")
            ranges.add(request.header("Range"))
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(reply.code).message("fixture")
                .apply { reply.range?.let { header("Content-Range", it) } }
                .body(Buffer().writeUtf8(reply.text).asResponseBody(contentLength = reply.length))
                .build()
        }.build()
        downloader.downloadTo(client, "https://example.invalid/image", dest, digest) { read, total, speed ->
            progress.add(Triple(read, total, speed))
        }
    }

    @Test fun `valid resume reports prefix and complete size`() = runTest {
        part.writeText("abc")
        download(Reply(206, "def", "bytes 3-5/6"))
        assertEquals(listOf("bytes=3-"), ranges)
        assertEquals(Triple(3L, 6L, 0L), progress.first())
        assertEquals(6L, progress.last().first)
        assertTrue(progress.last().third >= 0L)
        assertEquals("abcdef", dest.readText())
        assertFalse(part.exists())
    }

    @Test fun `malformed partial responses retry once without range`() = runTest {
        for (bad in listOf(
            Reply(206, "def"), Reply(206, "def", "bytes 2-4/5"),
            Reply(206, "def", "bytes 3-5/*"), Reply(206, "def", "bytes 3-5/7"),
            Reply(206, "def", "bytes 3-5/6", 4L),
            Reply(206, "def", "bytes 3-6/7", -1L), Reply(206, "def", "bytes 3-4/5", -1L),
            Reply(206, "XYZ", "bytes 3-5/6"), Reply(416, "", "bytes */3")
        )) {
            part.writeText("abc")
            download(bad, Reply(200, "abcdef"))
            assertEquals(bad.toString(), listOf("bytes=3-", null), ranges)
            assertEquals("abcdef", dest.readText())
        }
    }

    @Test fun `range ignored replaces prefix rather than appending`() = runTest {
        part.writeText("wrong")
        download(Reply(200, "abcdef"))
        assertEquals(listOf("bytes=5-"), ranges)
        assertEquals(0L, progress.first().first)
        assertEquals("abcdef", dest.readText())
    }

    @Test fun `416 accepts a complete verified part`() = runTest {
        part.writeText("abcdef")
        download(Reply(416, "", "bytes */6"))
        assertEquals(listOf("bytes=6-"), ranges)
        assertEquals("abcdef", dest.readText())
    }

    @Test fun `without checksum no partial response can replace a finished image`() = runTest {
        part.writeText("abc")
        for (reply in listOf(Reply(416, "", "bytes */3"), Reply(206, "def", "bytes 3-5/6"))) {
            val failure = runCatching { download(reply, digest = null) }.exceptionOrNull()
            assertTrue(failure is IOException)
            assertEquals(listOf<String?>(null), ranges)
            assertEquals("old", dest.readText())
        }
        download(Reply(200, "new"), digest = " ")
        assertEquals(listOf<String?>(null), ranges)
        assertEquals("new", dest.readText())
    }

    @Test fun `failed full retry never deletes old image`() = runTest {
        part.writeText("abc")
        val failure = runCatching {
            download(Reply(416, "", "bytes */2"), Reply(200, "corrupt"))
        }.exceptionOrNull()
        assertTrue(failure is ContainerImageChecksumException)
        assertEquals(listOf("bytes=3-", null), ranges)
        assertFalse(part.exists())
        assertEquals("old", dest.readText())
    }

    @Test fun `truncated full download cannot replace old image even without checksum`() = runTest {
        val failure = runCatching { download(Reply(200, "short", length = 9L), digest = null) }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertEquals("old", dest.readText())
    }
}
