package com.aharou.feature.agent.domain.suggestion

import com.aharou.feature.agent.domain.mcp.McpConfigRepository
import com.aharou.feature.vault.VaultRepository
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

internal data class StarredAccount(val accountId: Long, val repos: Set<String>) {
    // 不进 data class 的打印、复制或持久化字段；只用于把扫描结果绑定到当时的工作区授权。
    internal var pushedAt: Map<String, Long> = emptyMap()
    private var origin: String? = null
    private var fingerprint: ByteArray? = null

    internal fun bind(workspace: String, digest: ByteArray) = apply {
        origin = workspace
        fingerprint = digest
    }

    internal fun matches(workspace: String, digest: ByteArray): Boolean =
        origin == workspace && fingerprint?.let { MessageDigest.isEqual(it, digest) } == true
}

@Singleton
class GitHubStars internal constructor(
    private val config: McpConfigRepository,
    private val vault: VaultRepository,
    private val releases: PublicReleases,
    private val http: Call.Factory
) {
    @Inject constructor(
        config: McpConfigRepository,
        vault: VaultRepository,
        releases: PublicReleases,
    ) : this(
        config, vault, releases, OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .callTimeout(15, TimeUnit.SECONDS).build()
    )

    private companion object {
        const val MCP = "https://api.githubcopilot.com/mcp/"
        const val VAULT = "connector_github"
        val USER = "https://api.github.com/user".toHttpUrl()
        val STARS = "https://api.github.com/user/starred".toHttpUrl()
        val LINK = Regex("<([^<>]+)>\\s*;\\s*rel=\"([^\"]+)\"")
        val json = Json { ignoreUnknownKeys = true }
    }

    @Serializable private data class User(val id: Long)
    @Serializable private data class Repo(val full_name: String? = null, val `private`: Boolean? = null, val visibility: String? = null, val pushed_at: String? = null)
    private class Page(val body: String, val links: List<String>)

    private suspend fun credential(workspace: String): String? {
        if (workspace.isBlank()) return null
        val server = config.getEffectiveEntriesFor(workspace).singleOrNull { it.server.name == "github" }?.server ?: return null
        if (!server.enabled || server.isStdio || server.url != MCP || server.oauth != null) return null
        val auth = server.headers.entries.singleOrNull { it.key.equals("Authorization", ignoreCase = true) } ?: return null
        if (auth.value != "Bearer {{vault:$VAULT}}") return null
        return withContext(Dispatchers.IO) { vault.get(VAULT) }?.takeIf { value ->
            value.isNotEmpty() && value.all { it.code in 33..126 }
        }
    }

    private fun fingerprint(token: String): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(token.toByteArray(Charsets.UTF_8))

    private suspend fun <T> attempt(block: suspend () -> T?): T? = try {
        block()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        null
    }

    internal suspend fun isCurrent(workspace: String, snapshot: StarredAccount): Boolean = attempt {
        credential(workspace)?.let { snapshot.matches(workspace, fingerprint(it)) }
    } == true

    /** 只判断当前工作区有没有可用的 GitHub 连接器授权，不发起网络请求。 */
    internal suspend fun isAvailable(workspace: String): Boolean = attempt {
        credential(workspace) != null
    } == true

    /** 发布公告复用同一份连接器授权：匿名接口每小时只有 60 次，星标一多必然被限流。 */
    internal suspend fun release(workspace: String, slug: String): ReleaseProbe = try {
        credential(workspace)?.let { releases.latest(slug, it) } ?: ReleaseProbe.Unknown
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        ReleaseProbe.Unknown
    }

    internal suspend fun read(workspace: String): StarredAccount? = attempt {
        val token = credential(workspace) ?: return@attempt null
        val identity = fetch(USER, token) ?: return@attempt null
        val id = json.decodeFromString<User>(identity.body).id.takeIf { it > 0 } ?: return@attempt null
        val result = mutableSetOf<String>()
        val pushes = mutableMapOf<String, Long>()
        var pageNumber = 1
        while (true) {
            val url = STARS.newBuilder().addQueryParameter("per_page", "100").addQueryParameter("page", pageNumber.toString()).build()
            val page = fetch(url, token) ?: return@attempt null
            for (repo in json.decodeFromString<List<Repo>>(page.body)) {
                if (repo.`private` != false || repo.visibility != "public") continue
                val raw = repo.full_name ?: continue
                val slug = publicRepository(raw)?.takeIf { it == raw.lowercase(Locale.ROOT) } ?: continue
                result.add(slug)
                repo.pushed_at?.let { time ->
                    runCatching { java.time.Instant.parse(time).toEpochMilli() }.getOrNull()?.let { pushes[slug] = it }
                }
            }
            if (!hasNext(page.links, pageNumber)) break
            pageNumber++
        }
        StarredAccount(id, result.toSet()).apply { pushedAt = pushes }
            .bind(workspace, fingerprint(token)).takeIf { isCurrent(workspace, it) }
    }

    private fun hasNext(links: List<String>, pageNumber: Int): Boolean {
        var next = false
        for (entry in links.flatMap { it.split(',') }) {
            val match = LINK.matchEntire(entry.trim()) ?: throw IOException()
            if ("next" !in match.groupValues[2].split(' ')) continue
            val url = match.groupValues[1].toHttpUrlOrNull() ?: throw IOException()
            // Link 只用来确认还有下一页，不把远端给的地址交给带凭据的 HTTP 客户端。
            if (next || pageNumber == Int.MAX_VALUE || url.scheme != STARS.scheme || url.host != STARS.host ||
                url.port != STARS.port || url.encodedPath != STARS.encodedPath || url.username.isNotEmpty() ||
                url.password.isNotEmpty() || url.fragment != null || url.queryParameterNames != setOf("page", "per_page") ||
                url.queryParameterValues("page") != listOf((pageNumber + 1).toString()) ||
                url.queryParameterValues("per_page") != listOf("100")) throw IOException()
            next = true
        }
        return next
    }

    private suspend fun fetch(url: HttpUrl, token: String): Page? = suspendCancellableCoroutine { continuation ->
        val call = http.newCall(Request.Builder().url(url).header("Authorization", "Bearer $token")
            .header("Accept", "application/vnd.github+json").build())
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = continuation.resume(null)
            override fun onResponse(call: Call, response: Response) {
                val page = try {
                    response.use {
                        val body = it.body ?: return@use null
                        if (it.code != 200 || body.source().request(8L * 1024 * 1024 + 1)) return@use null
                        Page(body.string(), it.headers.values("Link"))
                    }
                } catch (_: IOException) { null }
                continuation.resume(page)
            }
        })
    }
}
