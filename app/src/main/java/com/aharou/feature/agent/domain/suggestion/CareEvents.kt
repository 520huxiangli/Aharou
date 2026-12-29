package com.aharou.feature.agent.domain.suggestion

import android.content.Context
import android.os.SystemClock
import com.aharou.R
import com.aharou.feature.agent.data.local.dao.TodoItemDao
import com.aharou.feature.agent.domain.tool.device.WeatherHandler
import com.aharou.feature.agent.domain.mcp.McpConfigRepository
import com.aharou.feature.connectors.domain.ConnectorLibrary
import dagger.hilt.android.qualifiers.ApplicationContext
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import javax.inject.Inject
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first

internal const val HOUR_MS = 3_600_000L
internal data class CareEvent(
    val key: String, val text: String, val until: Long,
    val topics: Set<String> = emptySet(), val cards: Set<String> = emptySet(),
    val account: StarredAccount? = null, val agenda: Boolean = false,
)

internal fun weatherReasons(f: WeatherHandler.Forecast): List<Int> = buildList {
    when (f.code) {
        95, 96, 99 -> add(R.string.care_storm)
        71, 73, 75, 77, 85, 86 -> add(R.string.care_snow)
        51, 53, 55, 56, 57, 61, 63, 65, 66, 67, 80, 81, 82 -> add(R.string.care_rain)
        else -> if ((f.rain ?: 0) >= 60) add(R.string.care_rain_chance)
    }
    if (f.high != null && f.previousHigh != null && f.previousHigh - f.high >= 6) add(R.string.care_drop)
    if (f.high != null && f.high >= 35) add(R.string.care_heat)
    if (f.wind != null && f.wind >= 50) add(R.string.care_wind)
    if (f.uv != null && f.uv >= 8) add(R.string.care_uv)
}

internal fun careLabel(raw: String) = raw.replace(Regex("[\\p{Cntrl}\\p{Cf}`<>\\[\\]()*_!#|]"), " ")
    .replace(Regex("\\s+"), " ").trim().take(120)

internal fun AboutYouSnapshot.canRemind(card: Suggestion, prefs: CarePreferences) =
    enabled && card.isNew && card.feedback == 0 && card.id !in localSeen && card.id !in dismissedIds &&
        card.topicKey !in hiddenTopics && !card.mutedBy(prefs.muted)

class CareEvents @Inject constructor(
    @ApplicationContext private val context: Context,
    private val weather: WeatherHandler,
    private val independent: IndependentSuggestions,
    private val repository: SuggestionRepository,
    private val useCase: SuggestionUseCase,
    private val todos: TodoItemDao,
    private val config: McpConfigRepository,
) {
    private val ledger get() = CareWorker.ledger(context)
    private fun text(id: Int, vararg args: Any) = context.getString(id, *args)

    internal suspend fun local(session: String, root: String, prefs: CarePreferences, feed: AboutYouSnapshot,
        time: ZonedDateTime): List<CareEvent> {
        val now = time.toInstant().toEpochMilli()
        val date = time.toLocalDate()
        val tomorrow = date.plusDays(1)
        val midnight = tomorrow.atStartOfDay(time.zone).toInstant().toEpochMilli()
        val events = mutableListOf<CareEvent>()
        if (prefs.birthday.isNotBlank()) {
            if (date.toString().endsWith(prefs.birthday)) events += CareEvent("birthday:$date", text(R.string.care_wish), midnight)
            if (time.hour >= 18 && tomorrow.toString().endsWith(prefs.birthday))
                events += CareEvent("prepare:$date", text(R.string.care_prepare), midnight)
        }
        val calendar = if (prefs.allows(CareOption.AGENDA) && feed.calendarEnabled && "local:calendar" !in feed.hiddenTopics)
            independent.calendar(timesOnly = true).filter { feed.canRemind(it, prefs) } else emptyList()
        var hasPlans = false
        for (card in calendar) {
            val begin = card.eventTime ?: continue
            val at = Instant.ofEpochMilli(begin).atZone(time.zone)
            val early = time.hour >= 18 && at.toLocalDate() == tomorrow
            hasPlans = hasPlans || early
            val soon = begin - now in 1L..HOUR_MS
            if (!soon && !early) continue
            val whenText = at.format(DateTimeFormatter.ofPattern("HH:mm"))
            events += CareEvent("${card.id}:$soon", text(if (soon) R.string.care_upcoming else R.string.care_tomorrow, whenText),
                if (soon) begin else midnight, cards = setOf(card.id), agenda = true)
        }
        if (prefs.allows(CareOption.WORK)) {
            val priority = todos.getBySessionOnce(session).filter { it.priority > 0 }.map { it.id }.toSet()
            for (card in independent.work(session, root).first().filter { feed.canRemind(it, prefs) }) {
                if (card.origin == "automation" && now - card.createdAt in 0L..24 * HOUR_MS) {
                    events += CareEvent(card.id, text(R.string.care_failed, careLabel(card.title)), card.createdAt + 24 * HOUR_MS, cards = setOf(card.id))
                } else if (card.todoId != null && card.todoId in priority && now - card.createdAt >= 24 * HOUR_MS) {
                    events += CareEvent(card.id, text(R.string.care_todo), midnight, cards = setOf(card.id))
                }
            }
        }
        val started = CareWorker.foregroundSince
        if (prefs.allows(CareOption.BREAKS) && started > 0 && SystemClock.elapsedRealtime() - started >= 90 * 60_000L)
            events += CareEvent("break:$date", text(R.string.care_break), midnight)
        if (prefs.allows(CareOption.WEATHER) && prefs.city.isNotBlank() && time.hour >= 17) {
            val key = "forecast:${stableSuggestionId(prefs.city)}:$tomorrow"
            if ("source:Open-Meteo" !in feed.hiddenTopics && stableSuggestionId(key) !in feed.dismissedIds &&
                ledger.getLong(key, 0) + HOUR_MS <= now) {
                val f = try { weather.tomorrow(prefs.city) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
                if (f != null && f.date == tomorrow.toString()) {
                    val reasons = weatherReasons(f)
                    if (reasons.isEmpty()) ledger.edit().putLong(key, now).apply() else {
                        val tips = reasons.map { id -> when (id) {
                            R.string.care_drop -> text(id, (f.previousHigh!! - f.high!!).roundToInt())
                            R.string.care_heat -> text(id, f.high!!.roundToInt())
                            R.string.care_rain_chance -> text(id, f.rain!!)
                            else -> text(id)
                        } }.toMutableList()
                        if (hasPlans) tips += text(R.string.care_travel)
                        val message = text(R.string.care_forecast, careLabel(f.place), f.date, tips.joinToString(" "))
                        events += CareEvent(key, message, midnight, cards = setOf(stableSuggestionId(key)), agenda = hasPlans)
                        useCase.weatherCard(session, root, key, message, now, midnight, feed.enableRevision)
                    }
                }
            }
        }
        return events
    }

    internal suspend fun appInterest(session: String, root: String, feed: AboutYouSnapshot,
        prefs: CarePreferences, now: Long): List<CareEvent> {
        val catalog = ConnectorLibrary.load(context).connectors.associateBy { it.id }
        val candidates = feed.suggestions.filter { card ->
            card.source == "连接器" && card.connectorId != null && card.connectorId in catalog &&
                now - card.createdAt in 0L..24 * HOUR_MS && feed.canRemind(card, prefs) &&
                !ledger.contains("sent:${stableSuggestionId("app:${card.connectorId}")}")
        }
        if (candidates.isEmpty()) return emptyList()
        val configured = config.getEffectiveServersFor(root).mapTo(hashSetOf()) { it.name }
        val evidence = repository.interests(session, root, candidates.map { it.body })
        for (card in candidates) {
            val app = catalog[card.connectorId ?: continue] ?: continue
            if (app.id in configured || interestMatch(app.name, evidence) == null) continue
            val about = app.about.resolve(context.resources.configuration.locales[0].toLanguageTag())
            return listOf(CareEvent("app:${app.id}", text(R.string.care_app_match, app.name, about),
                card.createdAt + 24 * HOUR_MS, setOf(app.id), setOf(card.id)))
        }
        return emptyList()
    }

    internal suspend fun projects(key: SuggestionFeedKey, prefs: CarePreferences, now: Long): List<CareEvent> {
        val account = useCase.checkCareProjects(key) ?: return emptyList()
        val feed = useCase.observe(key.sessionId, key.projectRoot).first()
        if (account.accountId != feed.releaseAccountId) return emptyList()
        val cards = feed.suggestions.filter { (it.origin == "push" || it.source == "GitHub Releases" && it.sourceUrl != null) &&
            !ledger.contains("sent:${stableSuggestionId("${account.accountId}:${it.id}")}") &&
            it.title.substringBefore(" · ") in account.repos && feed.canRemind(it, prefs) && now - it.createdAt in 0L..24 * HOUR_MS }
        val released = feed.suggestions.filter { it.source == "GitHub Releases" && it.sourceUrl != null && now - it.createdAt in 0L..24 * HOUR_MS }
            .groupBy { it.title.substringBefore(" · ") }.mapValues { (_, rows) -> rows.maxOf { it.createdAt } }
        return cards.filterNot { it.origin == "push" && it.createdAt <= (released[it.title] ?: 0L) }.map { card ->
            val repo = card.title.substringBefore(" · ")
            val action = if (card.origin == "push") R.string.care_push else R.string.care_release
            val url = card.sourceUrl.orEmpty().replace(")", "%29").replace("(", "%28")
            CareEvent("${account.accountId}:${card.id}", text(action) + "\n[${careLabel(card.title)}]($url)",
                card.createdAt + 24 * HOUR_MS, setOf(repo), setOf(card.id), account)
        }
    }

    internal suspend fun news(session: String, root: String, feed: AboutYouSnapshot, prefs: CarePreferences,
        now: Long): List<CareEvent> {
        val batch = mutableListOf<CareEvent>()
        for (url in feed.subscriptions) {
            val fetched = independent.articles(url) ?: continue
            useCase.updateArticles(session, root, url, fetched, feed.enableRevision)
            val baselineKey = "subscription:${stableSuggestionId("$session:$url")}"
            val since = ledger.getLong(baselineKey, 0)
            if (since == 0L) {
                ledger.edit().putLong(baselineKey, now).apply()
                continue
            }
            val current = useCase.observe(session, root).first()
            val articles = current.suggestions.filter { it.origin == "rss:$url" && current.canRemind(it, prefs) &&
                !ledger.contains("article:${it.id}") && it.createdAt > since && now - it.createdAt in 0L..24 * HOUR_MS }
            if (articles.isEmpty()) continue
            val evidence = if (prefs.allows(CareOption.INTERESTS)) repository.interests(session, root, articles.map { it.title }) else emptyList()
            val match = articles.firstNotNullOfOrNull { article -> interestMatch(article.title, evidence)?.let { article to it } }
            val source = articles.first().source
            val message = if (match == null) text(R.string.care_articles, source, articles.size) else
                text(R.string.care_match, careLabel(match.second)) + "\n> ${careLabel(match.first.title)}\n\n" +
                    "[${text(R.string.tool_action_open_browser)}](${match.first.sourceUrl.orEmpty().replace(")", "%29").replace("(", "%28")})"
            val ids = if (match == null) articles.map { it.id }.toSet() else setOf(match.first.id)
            batch += CareEvent("news:${stableSuggestionId(ids.sorted().joinToString())}", message, now + HOUR_MS,
                setOf(match?.second ?: source), ids)
        }
        return batch
    }
}
