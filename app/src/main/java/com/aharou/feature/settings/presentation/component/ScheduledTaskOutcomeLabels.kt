package com.aharou.feature.settings.presentation.component

import androidx.annotation.StringRes
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.aharou.R
import com.aharou.core.theme.Spacing
import com.aharou.core.theme.semanticColors
import com.aharou.deeplink.AharouDeepLink
import com.aharou.deeplink.AharouDeepLinks
import com.aharou.feature.agent.data.local.entity.ScheduledTaskRunEntity
import com.aharou.feature.agent.domain.schedule.ScheduledTaskRunRecorder
import compose.icons.FeatherIcons
import compose.icons.feathericons.Clock
import dagger.hilt.android.lifecycle.HiltViewModel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * 任务上次结果的取值与文案。
 *
 * 取值必须与 `ScheduledTaskWorker` / `ScheduledTaskDispatcher` 写库时的字面量一致，
 * 改这里等于改数据格式，改前先搜那两处。
 *
 * 从 ScheduledTasksSection 拆出来：那个文件贴着行数门禁，新增触发类型后没地方放了。
 */
internal const val OUTCOME_SKIPPED = "skipped"
internal const val OUTCOME_SKIPPED_MISSED = "skipped_missed"
internal const val OUTCOME_SKIPPED_CONDITION = "skipped_condition"
internal const val OUTCOME_SKIPPED_DEBOUNCE = "skipped_debounce"
internal const val OUTCOME_SKIPPED_RUNNING = "skipped_running"
internal const val OUTCOME_SKIPPED_DUPLICATE = "skipped_duplicate"
internal const val OUTCOME_SKIPPED_DEDUP_FULL = "skipped_dedup_full"
internal const val OUTCOME_FAILED = "failed"

/** 上次结果里值得说一句的那几种；没说头的结果返回 null。 */
@StringRes
internal fun outcomeLabel(outcome: String?): Int? {
    if (outcome == null) return null
    return when {
        // 带原因后缀的取值见 ScheduledTaskWorker.outcomeOf；旧数据没有后缀，回落到通用文案
        outcome.startsWith("$OUTCOME_SKIPPED_CONDITION:") ->
            conditionReasonLabel(outcome.substringAfter(':'))
        outcome == OUTCOME_SKIPPED_CONDITION -> R.string.scheduled_tasks_skipped_condition
        outcome == OUTCOME_SKIPPED || outcome == OUTCOME_SKIPPED_MISSED -> R.string.scheduled_tasks_missed
        outcome == OUTCOME_SKIPPED_DEBOUNCE -> R.string.scheduled_tasks_skipped_debounce
        outcome == OUTCOME_SKIPPED_RUNNING -> R.string.scheduled_tasks_skipped_running
        outcome == OUTCOME_SKIPPED_DUPLICATE -> R.string.scheduled_tasks_skipped_duplicate
        outcome == OUTCOME_SKIPPED_DEDUP_FULL -> R.string.scheduled_tasks_skipped_dedup_full
        outcome == OUTCOME_FAILED -> R.string.scheduled_tasks_failed
        else -> null
    }
}

/** 具体是哪条条件没过；认不出的后缀回落到通用「条件不满足」。 */
@StringRes
internal fun conditionReasonLabel(reason: String): Int = when (reason) {
    "out_of_window" -> R.string.scheduled_tasks_skip_reason_window
    "not_charging" -> R.string.scheduled_tasks_skip_reason_charging
    "battery_too_low" -> R.string.scheduled_tasks_skip_reason_battery
    "state_unknown" -> R.string.scheduled_tasks_skip_reason_unknown
    else -> R.string.scheduled_tasks_skipped_condition
}

/** 一条记录的展示状态；历史表只有 ok 一个布尔结果，跳过要从摘要里辨认。 */
private enum class RunStatus(@param:StringRes val label: Int) {
    SUCCESS(R.string.scheduled_run_success),
    FAILED(R.string.scheduled_run_failed),
    SKIPPED(R.string.scheduled_run_skipped)
}

/** 运行记录列表的分页状态。 */
internal data class ScheduledTaskRunsUiState(
    val items: List<ScheduledTaskRunEntity> = emptyList(),
    val loading: Boolean = false,
    val endReached: Boolean = false
)

/**
 * 定时任务运行记录：打开时只取第一页，滚到底部再取下一页，最多取到记录器的保留上限。
 *
 * 记录器把读取失败吞成空列表，所以失败会直接退化成空态，不会把异常抛到页面上。
 */
@HiltViewModel
internal class ScheduledTaskRunsViewModel @Inject constructor(
    private val recorder: ScheduledTaskRunRecorder
) : ViewModel() {

    private val _state = MutableStateFlow(ScheduledTaskRunsUiState())
    val state: StateFlow<ScheduledTaskRunsUiState> = _state.asStateFlow()

    private var taskId: String? = null
    private var loadJob: Job? = null

    // 打开新任务时递增：在途请求回来发现代数变了就丢掉，避免把上一个任务的行拼进新列表。
    private var generation = 0

    /** 打开某个任务的运行记录：重置列表并取第一页；重开同一任务也会刷新。 */
    fun open(taskId: String) {
        this.taskId = taskId
        generation++
        loadJob?.cancel()
        _state.value = ScheduledTaskRunsUiState(loading = true)
        load(offset = 0)
    }

    /** 滚到底部时取下一页；正在加载或已经取完时直接返回。 */
    fun loadMore() {
        val snapshot = _state.value
        if (snapshot.loading || snapshot.endReached) return
        _state.value = snapshot.copy(loading = true)
        load(offset = snapshot.items.size)
    }

    private fun load(offset: Int) {
        val id = taskId ?: return
        val currentGeneration = generation
        loadJob = viewModelScope.launch {
            val page = recorder.list(id, PAGE_SIZE, offset)
            if (currentGeneration != generation) return@launch
            _state.value = _state.value.appendPage(page, offset)
        }
    }

    private fun ScheduledTaskRunsUiState.appendPage(
        page: List<ScheduledTaskRunEntity>,
        offset: Int
    ): ScheduledTaskRunsUiState {
        // 分页期间若有新记录插到最前面，offset 会把上一页的行又带回来一次，按 id 去重。
        val merged = if (offset == 0) {
            page
        } else {
            val seen = items.mapTo(HashSet()) { it.id }
            items + page.filterNot { it.id in seen }
        }
        return ScheduledTaskRunsUiState(
            items = merged,
            loading = false,
            endReached = page.size < PAGE_SIZE || merged.size >= MAX_RUNS
        )
    }

    private companion object {
        val PAGE_SIZE = ScheduledTaskRunRecorder.DEFAULT_PAGE_SIZE
        val MAX_RUNS = ScheduledTaskRunRecorder.MAX_PAGE_SIZE
    }
}

/**
 * 任务详情里的「运行记录」区。
 *
 * 不自己开滚动容器：这段挂在详情弹层的外层 scroll 上，靠 [scrollState] 判断滚到底部再翻页，
 * 免得在 verticalScroll 里再套一个 LazyColumn。
 */
@Composable
internal fun ScheduledTaskRunsSection(
    taskId: String,
    scrollState: ScrollState,
    onOpenSession: () -> Unit,
    viewModel: ScheduledTaskRunsViewModel = hiltViewModel()
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    LaunchedEffect(taskId) { viewModel.open(taskId) }

    val thresholdPx = with(LocalDensity.current) { LOAD_MORE_THRESHOLD.roundToPx() }
    val nearBottom by remember(scrollState, thresholdPx) {
        derivedStateOf {
            scrollState.maxValue > 0 && scrollState.value >= scrollState.maxValue - thresholdPx
        }
    }
    LaunchedEffect(nearBottom, state.loading, state.endReached, state.items.size) {
        if (nearBottom) viewModel.loadMore()
    }

    SettingsGroupHeader(text = stringResource(R.string.scheduled_runs_title))
    SettingsGroup {
        when {
            state.items.isEmpty() && state.loading -> Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = Spacing.lg),
                contentAlignment = Alignment.Center
            ) {
                LoadingIndicator()
            }

            state.items.isEmpty() -> SettingsEmptyState(
                icon = FeatherIcons.Clock,
                title = stringResource(R.string.scheduled_runs_empty)
            )

            else -> state.items.forEachIndexed { index, run ->
                if (index > 0) SettingsDivider()
                ScheduledTaskRunRow(run = run, onOpenSession = onOpenSession)
            }
        }
    }

    if (state.items.isNotEmpty() && state.loading) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = Spacing.sm),
            contentAlignment = Alignment.Center
        ) {
            LoadingIndicator()
        }
    }
}

@Composable
private fun LoadingIndicator() {
    CircularProgressIndicator(
        modifier = Modifier.size(22.dp),
        strokeWidth = 2.dp,
        color = MaterialTheme.semanticColors.subtleText
    )
}

@Composable
private fun ScheduledTaskRunRow(
    run: ScheduledTaskRunEntity,
    onOpenSession: () -> Unit
) {
    val status = runStatus(run)
    val statusColor = when (status) {
        RunStatus.SUCCESS -> MaterialTheme.semanticColors.success
        RunStatus.FAILED -> MaterialTheme.colorScheme.error
        RunStatus.SKIPPED -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val time = remember(run.firedAt) { runTimeFormat.format(Date(run.firedAt)) }
    // 有会话才能跳过去；没有会话（如事件触发前就失败）的行只展示不可点。
    val sessionId = run.sessionId?.takeIf { it.isNotBlank() }

    SettingsRow(
        title = time,
        subtitle = summaryFirstLine(run.summary),
        onClick = sessionId?.let { id ->
            {
                // 复用应用内深链的导航链路：先选会话再切到聊天页，不另起一套跳转。
                AharouDeepLinks.pending.value = AharouDeepLink.OpenSession(id)
                onOpenSession()
            }
        },
        trailing = {
            Text(
                text = stringResource(status.label),
                style = MaterialTheme.typography.labelMedium,
                color = statusColor
            )
        }
    )
}

/**
 * 记录表没有状态列：成功看 ok，跳过与失败都记成 ok=false，只能从调度器写入的摘要里辨认。
 * 摘要出现「跳过 / 未补跑 / 条件不满足」即按跳过展示，其余按失败展示。
 */
private fun runStatus(run: ScheduledTaskRunEntity): RunStatus = when {
    run.ok -> RunStatus.SUCCESS
    run.summary.contains("跳过") ||
        run.summary.contains("未补跑") ||
        run.summary.contains("条件不满足") -> RunStatus.SKIPPED

    else -> RunStatus.FAILED
}

/** 摘要只取第一行非空文本，过长截断，避免一条记录把整个列表撑开。 */
private fun summaryFirstLine(summary: String): String? {
    val line = summary.lineSequence().firstOrNull { it.isNotBlank() }?.trim() ?: return null
    return if (line.length > SUMMARY_PREVIEW_LIMIT) {
        line.take(SUMMARY_PREVIEW_LIMIT) + "…"
    } else {
        line
    }
}

private const val SUMMARY_PREVIEW_LIMIT = 80

/** 距底部还有这么多就提前翻页，滚到底时下一页基本已经就位。 */
private val LOAD_MORE_THRESHOLD = 160.dp

private val runTimeFormat = SimpleDateFormat("M-d HH:mm", Locale.getDefault())
