package com.aharou.feature.agent.domain.suggestion

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.room.withTransaction
import com.aharou.MainActivity
import com.aharou.R
import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.data.local.database.AgentDatabase
import com.aharou.feature.agent.domain.session.MessagePersistenceUseCase
import com.aharou.feature.agent.presentation.AgentUIState
import com.aharou.feature.agent.presentation.MessageRole
import com.aharou.feature.agent.presentation.SessionRunRegistry
import com.aharou.feature.widget.WidgetActions
import com.aharou.feature.workspace.data.repository.WorkspaceRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import java.time.ZonedDateTime
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

class CareDelivery @Inject constructor(
    @ApplicationContext private val context: Context,
    private val db: AgentDatabase,
    private val persistence: MessagePersistenceUseCase,
    private val runs: SessionRunRegistry,
    private val workspaces: WorkspaceRepository,
    private val settings: CareSettings,
    private val store: SuggestionFeedStore,
    private val events: CareEvents,
    private val interests: CareInterests,
    private val github: GitHubStars,
) {
    private val ledger get() = CareWorker.ledger(context)
    private fun current(sid: String, root: String): Boolean {
        val selected = runs.currentSessionId.value
        return ledger.getString("session", null) == sid && ledger.getString("root", null) == root &&
            (selected == null || selected == sid) && workspaces.current.value?.path?.let { it == root } != false &&
            sid !in runs.activeSessions.value && sid !in runs.runningCommandSessions.value &&
            runs.agentStates.value[sid] != AgentUIState.Loading && runs.agentStates.value[sid] != AgentUIState.Streaming
    }

    private suspend fun valid(sid: String, root: String): Boolean {
        val session = db.chatSessionDao().getById(sid) ?: return false
        return session.parentId == null && session.subagentType == null && !sid.startsWith("im-") &&
            session.workspacePath == root && db.pendingUserQuestionDao().latestPending()?.sessionId != sid && current(sid, root)
    }

    private suspend fun collectSource(block: suspend () -> List<CareEvent>): List<CareEvent> = try {
        withTimeoutOrNull(120_000L) { block() }.orEmpty()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        FileLogger.w("Care", "提醒来源不可用：${e.javaClass.simpleName}")
        emptyList()
    }

    suspend fun check() = withContext(Dispatchers.IO) {
        val sid = ledger.getString("session", null) ?: return@withContext
        val root = ledger.getString("root", null) ?: return@withContext
        val prefs = settings.flow.first()
        val time = ZonedDateTime.now()
        if (!prefs.allows(CareOption.ENABLED) || prefs.quiet(time.hour) || !valid(sid, root)) return@withContext
        val key = SuggestionFeedKey(sid, root)
        val feed = store.read(key)
        if (!feed.enabled) return@withContext
        val cursor = db.agentMessageDao().latestRowCursor(sid)
        val now = time.toInstant().toEpochMilli()
        val all = collectSource { events.local(sid, root, prefs, feed, time) }.toMutableList()
        val remoteKey = "remote:${key.fileName}"
        if (now - ledger.getLong(remoteKey, 0) >= HOUR_MS) {
            if (prefs.allows(CareOption.PROJECTS)) all += collectSource { events.projects(key, prefs, now) }
            if (prefs.allows(CareOption.NEWS) && feed.subscriptions.isNotEmpty()) {
                all += collectSource { events.news(sid, root, feed, prefs, now) }
            }
            if (prefs.allows(CareOption.INTERESTS) && all.none { it.topics.isNotEmpty() }) {
                all += collectSource { events.appInterest(sid, root, feed, prefs, now) }
            }
            if (all.none { it.topics.isNotEmpty() }) ledger.edit().putLong(remoteKey, now).apply()
        }
        if (all.isEmpty() || !current(sid, root) || settings.flow.first() != prefs) return@withContext
        val latest = store.read(key)
        if (!latest.enabled || latest.enableRevision != feed.enableRevision || latest.subscriptions != feed.subscriptions) return@withContext
        val timestamp = System.currentTimeMillis()
        val currentCards = latest.suggestions.associateBy { it.id }
        val selected = all.distinctBy { it.key }.filter { event ->
            event.until > timestamp && !ledger.contains("sent:${stableSuggestionId(event.key)}") &&
                event.cards.none { it in latest.dismissedIds || it in latest.localSeen || currentCards[it]?.topicKey?.let(latest.hiddenTopics::contains) == true } &&
                (event.topics.isEmpty() || event.cards.all { it in currentCards }) &&
                (!event.agenda || latest.calendarEnabled && context.checkSelfPermission(Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED) &&
                (event.account == null || event.account.accountId == latest.releaseAccountId && github.isCurrent(root, event.account))
        }
        if (selected.isEmpty() || prefs.quiet(ZonedDateTime.now().hour)) return@withContext
        val messageId = "care:" + stableSuggestionId(selected.map { it.key }.sorted().joinToString("\n"))
        val topics = selected.flatMap { it.topics }.toSet()
        // 相同类型的项目变动只说一次引导语，保留编号方便用户直接追问第二项。
        val content = selected.groupBy { if (it.account == null) null else it.text.substringBefore('\n') }
            .map { (heading, items) ->
                if (heading == null) items.map { it.text }.distinct().joinToString("\n\n")
                else heading + "\n" + items.mapIndexed { index, item ->
                    "${index + 1}. ${item.text.substringAfter('\n')}"
                }.joinToString("\n")
            }.joinToString("\n\n")
        interests.remember(messageId, topics)
        val inserted = db.withTransaction {
            val messages = db.agentMessageDao()
            if (!valid(sid, root) || messages.latestRowCursor(sid) != cursor) return@withTransaction false
            if (messages.getMessageById(messageId) != null || !current(sid, root)) return@withTransaction false
            persistence.persist(sid, MessageRole.ASSISTANT, content, id = messageId)
            db.chatSessionDao().touch(sid, timestamp)
            true
        }
        if (!inserted && db.agentMessageDao().getMessageById(messageId) == null) return@withContext
        val edit = ledger.edit()
        selected.forEach { event ->
            edit.putLong("sent:${stableSuggestionId(event.key)}", timestamp)
            if (event.key.startsWith("forecast:")) edit.putLong(event.key, event.until)
            if (event.key.startsWith("news:")) event.cards.forEach { edit.putLong("article:$it", timestamp) }
        }
        if (all.any { it.topics.isNotEmpty() }) edit.putLong(remoteKey, timestamp)
        edit.commit()
        if (inserted && prefs.allows(CareOption.NOTIFY) && CareWorker.foregroundSince == 0L) notifyChat(sid)
    }

    private fun notifyChat(sid: String) {
        if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (!manager.areNotificationsEnabled()) return
        val title = context.getString(R.string.care_title)
        manager.createNotificationChannel(NotificationChannel("care", title, NotificationManager.IMPORTANCE_DEFAULT))
        val intent = Intent(context, MainActivity::class.java).apply {
            action = WidgetActions.ACTION_OPEN_CHAT
            putExtra(WidgetActions.EXTRA_SESSION_ID, sid)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val open = PendingIntent.getActivity(context, sid.hashCode(), intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        manager.notify("care:$sid", 1, NotificationCompat.Builder(context, "care")
            .setSmallIcon(android.R.drawable.ic_menu_info_details).setAutoCancel(true).setContentIntent(open)
            .setContentTitle(title).setContentText(context.getString(R.string.care_new))
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).build())
    }
}
