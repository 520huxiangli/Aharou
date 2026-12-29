package com.aharou.feature.agent.domain.suggestion

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CalendarContract.Instances
import com.aharou.R
import com.aharou.core.net.UrlSafetyPolicy
import com.aharou.core.privacy.OutboundMasker
import com.aharou.core.util.MediaRedactor
import com.aharou.core.util.TextSanitizer
import com.aharou.feature.agent.data.local.dao.ChatSessionDao
import com.aharou.feature.agent.data.local.dao.ScheduledTaskDao
import com.aharou.feature.agent.data.local.dao.TodoItemDao
import com.aharou.feature.vault.VaultRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.IOException
import java.net.Proxy
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup
import org.jsoup.parser.Parser

internal fun feedUrls(text: String): List<String> = text.lineSequence().map { it.trim() }
    .filter { it.isNotEmpty() }.map { line ->
        val url = requireNotNull(line.toHttpUrlOrNull())
        require(url.isHttps && url.username.isEmpty() && url.password.isEmpty() && url.query == null &&
            url.fragment == null && url.host != "localhost" && !url.host.endsWith(".local"))
        url.toString()
    }.distinct().toList()

internal fun parsePublicFeed(xml: String, address: String): List<Suggestion> {
    val base = requireNotNull(address.toHttpUrlOrNull())
    val doc = Jsoup.parse(xml, address, Parser.xmlParser())
    require(doc.selectFirst("rss, feed, rdf|RDF") != null)
    return doc.select("item, entry").mapNotNull { item ->
        val link = item.selectFirst("link[rel=alternate], link:not([rel])") ?: return@mapNotNull null
        val href = link.attr("href").ifBlank { link.text() }.trim()
        val url = base.resolve(href)?.takeIf { href.isNotBlank() && it.isHttps && it.username.isEmpty() && it.password.isEmpty() }
            ?: return@mapNotNull null
        fun plain(selector: String) = Jsoup.parseBodyFragment(item.selectFirst(selector)?.text().orEmpty()).text().trim()
        val title = plain("title").take(180).ifBlank { return@mapNotNull null }
        val time = plain("pubDate, published, updated")
        val date = runCatching { Instant.parse(time).toEpochMilli() }.getOrNull()
            ?: runCatching { ZonedDateTime.parse(time, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() }.getOrNull()
        Suggestion(id = stableSuggestionId("article:$url"), title = title, body = plain("description, summary, content").take(480),
            prompt = "", source = base.host, sourceUrl = url.toString(), createdAt = date ?: 0L,
            origin = "rss:$address", isNew = true)
    }.distinctBy { it.id }.sortedByDescending { it.createdAt }
}

internal fun AboutYouSnapshot.visibleSuggestions(work: List<Suggestion>, calendar: List<Suggestion>): List<Suggestion> {
    if (!enabled) return emptyList()
    val pending = work.mapNotNull { it.todoId }.toSet()
    val stored = suggestions.filter { it.todoId == null || (it.todoId in pending && it.plan != null) }
    val live = work + if (calendarEnabled) calendar else emptyList()
    return (stored + live).distinctBy { it.id }.filterNot { it.id in dismissedIds || it.topicKey in hiddenTopics }
        .map { card -> card.copy(isNew = card.isNew && card.id !in localSeen,
            feedback = if (card.id in localLikes) 1 else card.feedback) }
        .sortedWith(compareBy<Suggestion> { it.eventTime ?: Long.MAX_VALUE }.thenByDescending { it.createdAt })
}

class IndependentSuggestions @Inject constructor(
    @ApplicationContext private val context: Context,
    private val sessions: ChatSessionDao,
    private val todos: TodoItemDao,
    private val scheduled: ScheduledTaskDao,
    private val vault: VaultRepository,
    private val repository: SuggestionRepository,
) {
    private val http by lazy {
        OkHttpClient.Builder().proxy(Proxy.NO_PROXY).dns(UrlSafetyPolicy.safeDns())
            .followRedirects(false).followSslRedirects(false).callTimeout(15, TimeUnit.SECONDS).build()
    }

    suspend fun owns(session: String, root: String) = session.isNotBlank() && root.isNotBlank() &&
        sessions.getById(session)?.workspacePath == root

    fun work(session: String, root: String): Flow<List<Suggestion>> {
        val pending = todos.getBySession(session).map { rows ->
            val masker = OutboundMasker.create()
            rows.filter { it.status == "PENDING" || it.status == "IN_PROGRESS" }.mapNotNull { row ->
                if (row.subject.length > 16384 || row.subject.contains("PRIVATE KEY-----")) return@mapNotNull null
                val text = TextSanitizer.sanitize(masker.mask(vault.redact(MediaRedactor.redact(row.subject)))).trim().take(160)
                if (text.isBlank()) return@mapNotNull null
                repository.fallback(SuggestionRepository.Material(reminderLines = listOf(text), todoIds = mapOf(text to row.id)))
                    .firstOrNull()?.copy(id = stableSuggestionId("todo:${row.id}"), createdAt = row.updatedAt, isNew = true)
            }
        }
        val failures = scheduled.observeAll().map { rows ->
            rows.filter { it.lastOutcome == "failed" && it.lastRunAt != null &&
                (it.workspacePath == root || (it.workspacePath.isNullOrBlank() && it.targetSessionId == session)) &&
                (it.targetSessionId.isNullOrBlank() || it.targetSessionId == session) }.map { row ->
                Suggestion(id = stableSuggestionId("run:${row.id}:${row.lastRunAt}"),
                    title = vault.redact(row.name).take(160), body = context.getString(R.string.scheduled_tasks_failed),
                    source = context.getString(R.string.scheduled_task_service_title), prompt = "",
                    createdAt = row.lastRunAt ?: 0L, origin = "automation", isNew = true)
            }
        }
        return combine(pending, failures) { tasks, runs -> tasks + runs }.distinctUntilChanged().flowOn(Dispatchers.IO)
    }

    // 日历内容只在前台保留，标题不参与模型请求和落盘去重键。
    suspend fun calendar(timesOnly: Boolean = false): List<Suggestion> = withContext(Dispatchers.IO) {
        if (context.checkSelfPermission(Manifest.permission.READ_CALENDAR) != PackageManager.PERMISSION_GRANTED) return@withContext emptyList()
        val now = System.currentTimeMillis()
        val uri = Instances.CONTENT_URI.buildUpon().apply {
            ContentUris.appendId(this, now)
            ContentUris.appendId(this, now + TimeUnit.DAYS.toMillis(1))
        }.build()
        val label = context.getString(R.string.permissions_calendar)
        val fields = if (timesOnly) arrayOf(Instances.EVENT_ID, Instances.BEGIN)
            else arrayOf(Instances.EVENT_ID, Instances.BEGIN, Instances.TITLE)
        val cards = mutableListOf<Suggestion>()
        context.contentResolver.query(uri, fields,
            "${Instances.VISIBLE}=1 AND ${Instances.ALL_DAY}=0 AND ${Instances.BEGIN}>=? AND (${Instances.STATUS} IS NULL OR ${Instances.STATUS}!=?)",
            arrayOf(now.toString(), Instances.STATUS_CANCELED.toString()), "${Instances.BEGIN} ASC")?.use { cursor ->
            while (cursor.moveToNext()) {
                val begin = cursor.getLong(1)
                cards.add(Suggestion(id = stableSuggestionId("calendar:${cursor.getLong(0)}:$begin"),
                    title = if (timesOnly) label else cursor.getString(2).orEmpty().take(160).ifBlank { label }, body = "", prompt = "",
                    eventTime = begin, origin = "calendar", source = label, isNew = true))
            }
        }
        cards
    }

    suspend fun articles(address: String): List<Suggestion>? = withContext(Dispatchers.IO) {
        try {
            val url = feedUrls(address).single()
            val request = Request.Builder().url(url).build()
            require(!UrlSafetyPolicy.isBlockedHost(request.url.host))
            currentCoroutineContext().ensureActive()
            val xml = suspendCancellableCoroutine<String?> { continuation ->
                val call = http.newCall(request)
                continuation.invokeOnCancellation { call.cancel() }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) = continuation.resume(null)
                    override fun onResponse(call: Call, response: Response) {
                        val text = try {
                            response.use {
                                val source = it.body?.source() ?: return@use null
                                if (!it.isSuccessful || source.request(2L * 1024 * 1024 + 1)) return@use null
                                source.readUtf8()
                            }
                        } catch (_: IOException) { null }
                        continuation.resume(text)
                    }
                })
            } ?: return@withContext null
            currentCoroutineContext().ensureActive()
            parsePublicFeed(xml, url)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }
}
