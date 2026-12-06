package com.aharou.feature.agent.domain.suggestion

import java.io.IOException
import java.time.Instant
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import kotlin.coroutines.resume

private val repoName = Regex("[A-Za-z0-9-]+/[A-Za-z0-9_.-]+")

internal fun publicRepository(input: String): String? {
    return input.takeIf { repoName.matches(it) && it.substringAfter('/') !in setOf(".", "..") }?.lowercase(Locale.ROOT)
}

@Serializable
data class ReleaseBaseline(val id: Long, val publishedAt: Long)

internal data class PublicRelease(val baseline: ReleaseBaseline, val tag: String, val url: String)

/** 仓库当前发布状态：首次观测时「确认没有正式版」与「这次没读成功」必须分开，否则会永久吞掉首个版本。 */
internal sealed interface ReleaseProbe {
    data class Found(val release: PublicRelease) : ReleaseProbe
    data object Empty : ReleaseProbe
    data object Unknown : ReleaseProbe
}

@Singleton
class PublicReleases @Inject constructor() {
    // 不继承 Git 凭据、模型请求拦截器、Cookie 或重定向；唯一网络目的地是公开发布 API。
    private val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .callTimeout(8, TimeUnit.SECONDS).build()
    private val json = Json { ignoreUnknownKeys = true }

    internal suspend fun latest(slug: String, bearer: String? = null): ReleaseProbe {
        if (publicRepository(slug) != slug) return ReleaseProbe.Unknown
        val url = HttpUrl.Builder().scheme("https").host("api.github.com").addPathSegment("repos")
            .addPathSegments(slug).addPathSegments("releases/latest").build()
        val request = Request.Builder().url(url).header("Accept", "application/vnd.github+json")
            .apply { bearer?.let { header("Authorization", "Bearer $it") } }.build()
        val call = http.newCall(request)
        return suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) { continuation.resume(ReleaseProbe.Unknown) }
                override fun onResponse(call: Call, response: Response) {
                    val probe = try {
                        response.use {
                            if (it.code == 404) return@use ReleaseProbe.Empty
                            val body = it.body ?: return@use ReleaseProbe.Unknown
                            if (!it.isSuccessful || body.source().request(512 * 1024L + 1)) return@use ReleaseProbe.Unknown
                            decode(slug, body.string())?.let { ReleaseProbe.Found(it) } ?: ReleaseProbe.Unknown
                        }
                    } catch (_: IOException) { ReleaseProbe.Unknown }
                    continuation.resume(probe)
                }
            })
        }
    }

    @Serializable
    private data class Raw(val id: Long, val tag_name: String, val published_at: String, val html_url: String,
        val draft: Boolean, val prerelease: Boolean)

    internal fun decode(slug: String, input: String): PublicRelease? {
        val raw = try { json.decodeFromString<Raw>(input) } catch (_: SerializationException) { return null }
        if (raw.draft || raw.prerelease || raw.id <= 0 || raw.tag_name.isBlank() || raw.tag_name.any(Char::isISOControl)) return null
        val page = raw.html_url.toHttpUrlOrNull() ?: return null
        if (page.scheme != "https" || page.host != "github.com" || page.port != 443 || page.username.isNotEmpty() || page.password.isNotEmpty() || page.query != null || page.fragment != null) return null
        val parts = page.pathSegments
        if (parts.size < 5 || !parts.take(2).joinToString("/").equals(slug, true) || parts.subList(2, 4) != listOf("releases", "tag") || parts.drop(4).joinToString("/") != raw.tag_name) return null
        val published = runCatching { Instant.parse(raw.published_at).toEpochMilli() }.getOrNull() ?: return null
        return PublicRelease(ReleaseBaseline(raw.id, published), raw.tag_name, page.toString())
    }
}

internal fun AboutYouSnapshot.withReleases(
    stars: StarredAccount,
    observed: Map<String, PublicRelease>,
    empty: Set<String>,
    now: Long,
): AboutYouSnapshot {
    val active = stars.repos
    // 旧版未标记账号的基准也不沿用；只有完整取回星标列表才清理已取消星标的基准。
    val sameAccount = releaseAccountId == stars.accountId
    val baselines = if (sameAccount) releaseBaselines.filterKeys { it in active }.toMutableMap()
        else mutableMapOf<String, ReleaseBaseline>()
    val empties = if (sameAccount) releaseEmpty.filterTo(mutableSetOf()) { it in active }
        else mutableSetOf()
    val added = mutableListOf<Suggestion>()
    for ((slug, release) in observed) {
        if (slug !in active) continue
        val prev = baselines[slug]
        val firstObservation = prev == null && slug !in empties
        if (prev != null && (prev.id == release.baseline.id || prev.publishedAt > release.baseline.publishedAt)) {
            empties.remove(slug)
            continue
        }
        baselines[slug] = release.baseline
        empties.remove(slug)
        if (firstObservation) continue
        val id = stableSuggestionId("github-release:$slug:${release.baseline.id}")
        if (id in dismissedIds) continue
        if (suggestions.any { it.id == id }) continue
        added += Suggestion(id = id, title = "$slug · ${release.tag}", body = Instant.ofEpochMilli(release.baseline.publishedAt).toString(),
            prompt = "根据这份正式发布公告，总结 $slug ${release.tag} 的变更和升级注意事项：${release.url}", source = "GitHub Releases", sourceUrl = release.url, createdAt = now)
    }
    // 本次确认仍无正式版：记下这个状态，将来首发时才不会又被当成首次观测。
    for (slug in empty) {
        if (slug !in active) continue
        baselines.remove(slug)
        empties.add(slug)
    }
    // 换账号时不能把上一个账号的星标项目留在卡片历史里。
    val prior = if (sameAccount) suggestions else suggestions.filterNot { it.source == "GitHub Releases" }
    return copy(releaseAccountId = stars.accountId, releaseBaselines = baselines, releaseEmpty = empties,
        suggestions = (added + prior).sortedWith(compareByDescending<Suggestion> { it.feedback }.thenByDescending { it.createdAt }))
}
