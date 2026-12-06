package com.aharou.feature.agent.domain.suggestion

import com.aharou.feature.agent.domain.mcp.McpConfigRepository
import com.aharou.feature.agent.domain.mcp.McpOAuthConfig
import com.aharou.feature.agent.domain.mcp.McpScope
import com.aharou.feature.agent.domain.mcp.McpServerConfig
import com.aharou.feature.agent.domain.mcp.McpServerEntry
import com.aharou.feature.vault.VaultRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GitHubStarsTest {
    private val workspace = "/fixture/project"
    private val config = mockk<McpConfigRepository>()
    private val vault = mockk<VaultRepository>()
    private fun header(name: String) = mapOf("Authorization" to "Bearer {{vault:$name}}")
    private val official = McpServerConfig(name = "github", url = "https://api.githubcopilot.com/mcp/", headers = header("connector_github"))
    private var effective: McpServerConfig? = official
    @Volatile private var token: String? = "synthetic-authorization-A"
    private val requests = CopyOnWriteArrayList<Request>()
    private val page2 = "<https://api.github.com/user/starred?page=2&per_page=100>; rel=\"next\""
    private val me = Reply("""{"id":123,"login":"ignored"}""")
    private val first = Reply("""[{"full_name":"Example/First","private":false,"visibility":"public"}]""", link = page2)

    init {
        coEvery { config.getEffectiveEntriesFor(workspace) } answers {
            effective?.let { listOf(McpServerEntry(it, McpScope.PROJECT)) }.orEmpty()
        }
        every { vault.get("connector_github") } answers { token }
    }

    private data class Reply(val body: String, val code: Int = 200, val link: String? = null, val location: String? = null)

    private fun reader(vararg replies: Reply): GitHubStars {
        requests.clear()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            requests.add(chain.request())
            val reply = replies.getOrNull(requests.lastIndex) ?: Reply("", 500)
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(reply.code).message("fixture")
                .apply { reply.link?.let { header("Link", it) }; reply.location?.let { header("Location", it) } }
                .body(reply.body.toResponseBody()).build()
        }.build()
        return GitHubStars(config, vault, PublicReleases(), client)
    }

    @Test fun `读完整分页且只留下严格的公开仓库名`() = runTest {
        val stars = reader(me, first, Reply("""[
            {"full_name":"Example/FIRST","private":false,"visibility":"public"},
            {"full_name":"Example/Second","private":false,"visibility":"public"},
            {"full_name":"Example/Secret","private":true,"visibility":"public"},
            {"full_name":"Example/Internal","private":false,"visibility":"internal"},
            {"full_name":"Example/Unknown","private":false},
            {"full_name":"Example/Missing","visibility":"public"},
            {"full_name":"https://github.com/example/bad","private":false,"visibility":"public"},
            {"full_name":"example/bad/","private":false,"visibility":"public"},
            {"full_name":" example/space","private":false,"visibility":"public"},
            {"full_name":"example/..","private":false,"visibility":"public"}
        ]""", link = "<https://api.github.com/user/starred?per_page=100&page=1>; rel=\"prev\""))
        val snapshot = requireNotNull(stars.read(workspace))
        assertEquals(123L, snapshot.accountId)
        assertEquals(setOf("example/first", "example/second"), snapshot.repos)
        assertEquals(listOf("https://api.github.com/user", "https://api.github.com/user/starred?per_page=100&page=1",
            "https://api.github.com/user/starred?per_page=100&page=2"), requests.map { it.url.toString() })
        assertTrue(requests.all { it.header("Authorization") == "Bearer synthetic-authorization-A" })
        assertFalse(snapshot.toString().contains("synthetic-authorization"))
        assertTrue(stars.isCurrent(workspace, snapshot))
        coVerify(exactly = 0) { config.getEffectiveServers() }
    }

    @Test fun `完整空清单与部分失败是不同结果`() = runTest {
        assertEquals(emptySet<String>(), reader(me, Reply("[]")).read(workspace)?.repos)
        for (reply in listOf(Reply("[]", 403), Reply("{broken"), Reply("[]", 302, location = "https://outside.invalid/page"))) {
            assertNull(reader(me, first, reply).read(workspace))
            assertEquals(3, requests.size)
            assertTrue(requests.all { it.url.host == "api.github.com" })
        }
        assertNull(reader(Reply("{}", 401)).read(workspace))
        assertEquals(1, requests.size)
        assertNull(reader(Reply("""{"id":0}""")).read(workspace))
        assertEquals(1, requests.size)
    }

    @Test fun `无效下一页拒绝整批且不外传授权`() = runTest {
        for (link in listOf("<https://outside.invalid/user/starred?per_page=100&page=2>; rel=\"next\"",
            "<http://api.github.com/user/starred?per_page=100&page=2>; rel=\"next\"",
            "<https://api.github.com/other?per_page=100&page=2>; rel=\"next\"",
            page2.replace("page=2", "page=1"), "$page2, $page2", "malformed")) {
            assertNull(reader(me, first.copy(link = link)).read(workspace))
            assertEquals(2, requests.size)
            assertTrue(requests.all { it.url.host == "api.github.com" })
        }
    }

    @Test fun `未启用非官方及非设备码占位配置均不解密不请求`() = runTest {
        for (bad in listOf(null, official.copy(enabled = false), official.copy(name = "github-copy"),
            official.copy(url = "https://outside.invalid/mcp/"), official.copy(url = "http://api.githubcopilot.com/mcp/"),
            official.copy(command = "fixture"), official.copy(oauth = McpOAuthConfig()),
            official.copy(headers = mapOf("Authorization" to "Bearer fixture")),
            official.copy(headers = header("fixture_other_connector")),
            official.copy(headers = official.headers + ("authorization" to "Bearer fixture")))) {
            effective = bad
            assertNull(reader(me, Reply("[]")).read(workspace))
            assertTrue(requests.isEmpty())
        }
        verify(exactly = 0) { vault.get(any()) }
        effective = official
        token = null
        assertNull(reader(me, Reply("[]")).read(workspace))
        assertTrue(requests.isEmpty())
        verify(exactly = 1) { vault.get("connector_github") }
    }

    @Test fun `切换授权工作区或停用后旧快照失效`() = runTest {
        val stars = reader(me, Reply("[]"))
        val snapshot = requireNotNull(stars.read(workspace))
        coEvery { config.getEffectiveEntriesFor("/fixture/other") } returns listOf(McpServerEntry(official, McpScope.GLOBAL))
        assertFalse(stars.isCurrent("/fixture/other", snapshot))
        token = "synthetic-authorization-B"
        assertFalse(stars.isCurrent(workspace, snapshot))
        token = "synthetic-authorization-A"
        effective = official.copy(enabled = false)
        assertFalse(stars.isCurrent(workspace, snapshot))
        assertEquals(2, requests.size)
    }

    @Test fun `扫描跨越凭据更换不交付旧结果`() = runTest {
        every { vault.get("connector_github") } returnsMany listOf("synthetic-A", "synthetic-B")
        assertNull(reader(me, first, Reply("[]")).read(workspace))
        assertEquals(3, requests.size)
    }

    @Test fun `取消待返回请求会取消调用并传播取消`() = runTest {
        val started = CompletableDeferred<Unit>()
        val call = mockk<Call>(relaxed = true)
        every { call.enqueue(any()) } answers { started.complete(Unit); Unit }
        val stars = GitHubStars(config, vault, PublicReleases(), object : Call.Factory {
            override fun newCall(request: Request): Call = call
        })
        var propagated = false
        val job = launch {
            try { stars.read(workspace) } catch (e: CancellationException) { propagated = true; throw e }
        }
        started.await()
        job.cancelAndJoin()
        assertTrue(propagated)
        verify(exactly = 1) { call.cancel() }
    }
}
