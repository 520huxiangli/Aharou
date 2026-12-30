package com.aharou.feature.settings.presentation

import com.aharou.feature.agent.data.local.dao.DayCallStats
import com.aharou.feature.agent.data.local.dao.LlmCallRecordDao
import com.aharou.feature.settings.domain.model.AIProviderConfig
import com.aharou.feature.settings.domain.model.ProviderType
import com.aharou.feature.settings.domain.repository.AIProviderRepository
import com.aharou.feature.settings.domain.service.ModelCostCalculator
import java.time.Instant
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Token 统计（用量 / 费用 / 渠道 / 模型 / 明细）的状态与聚合。
 *
 * 从 `SettingsViewModel` 里整块搬出来：这部分自己订阅 Room 的调用记录，和设置页其余开关
 * 没有耦合，搬走后主 ViewModel 少 30 个符号。
 *
 * 统计页持有 [ensureStarted] 返回的任务，离开时取消；单例只保留筛选条件和上次的结果。
 */
@Singleton
class TokenStatsController @Inject constructor(
    private val llmCallRecordDao: LlmCallRecordDao,
    private val modelCostCalculator: ModelCostCalculator,
    private val providerRepository: AIProviderRepository,
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var statsJob: Job? = null

    private val _period = MutableStateFlow(TokenStatsPeriod.LAST_7_DAYS)
    private val _state = MutableStateFlow(TokenStatsUiState())
    val state: StateFlow<TokenStatsUiState> = _state.asStateFlow()

    private val _callsPage = MutableStateFlow(0)
    private val _providerPage = MutableStateFlow(0)
    private val _modelPage = MutableStateFlow(0)
    private val _filterProviderId = MutableStateFlow<String?>(null)
    val filterProviderId: StateFlow<String?> = _filterProviderId.asStateFlow()
    private val _filterModel = MutableStateFlow<String?>(null)
    val filterModel: StateFlow<String?> = _filterModel.asStateFlow()

    /** 供应商配置快照：费用计算要按渠道取自定义单价，而它只随合并流更新，单独缓存一份避免再开订阅。 */
    @Volatile
    private var providerCache: List<AIProviderConfig> = emptyList()

    @Synchronized
    fun ensureStarted(): Job {
        val previous = statsJob
        if (previous != null && previous.isActive) return previous
        return scope.launch {
            previous?.join()
            combine(
                _period,
                _filterProviderId,
                _filterModel
            ) { period, filterProviderId, filterModel ->
                Triple(period, filterProviderId, filterModel)
            }.flatMapLatest { (period, provider, model) ->
                tokenStatsWindows(period).map { Triple(it, provider, model) }
            }.flatMapLatest { (window, filterProviderId, filterModel) ->
                val period = window.period
                val start = window.start
                val tz = window.offsetMillis
                combine(
                    combine(
                        if (period == TokenStatsPeriod.TODAY) {
                            llmCallRecordDao.getHourStats(start, tz, filterProviderId, filterModel)
                        } else {
                            llmCallRecordDao.getDayStats(start, tz, filterProviderId, filterModel)
                        },
                        llmCallRecordDao.getSummary(start, filterProviderId, filterModel)
                    ) { rawTrend, summary -> rawTrend to summary },
                    combine(
                        llmCallRecordDao.getProviderStats(start, filterProviderId, filterModel),
                        _providerPage
                    ) { list, page ->
                        val total = list.size
                        val lastPage = if (total == 0) 0 else (total - 1) / STATS_PAGE_SIZE
                        val safePage = page.coerceIn(0, lastPage)
                        val paged = list.drop(safePage * STATS_PAGE_SIZE).take(STATS_PAGE_SIZE)
                        Triple(paged, safePage, total)
                    },
                    combine(
                        combine(
                            llmCallRecordDao.getModelStats(start, filterProviderId, filterModel),
                            _modelPage
                        ) { list, page ->
                            val total = list.size
                            val lastPage = if (total == 0) 0 else (total - 1) / STATS_PAGE_SIZE
                            val safePage = page.coerceIn(0, lastPage)
                            val paged = list.drop(safePage * STATS_PAGE_SIZE).take(STATS_PAGE_SIZE)
                            ModelStatsPaging(paged, safePage, total)
                        },
                        // 总费用必须带渠道聚合：自定义单价按渠道存储，丢渠道就会取错价。
                        llmCallRecordDao.getModelProviderCostStats(start, filterProviderId, filterModel)
                    ) { modelPaging, costStats -> modelPaging to costStats },
                    // 明细分页：页号或总数变化时重查当前页，其余聚合不重复计算
                    combine(_callsPage, llmCallRecordDao.getCallsCount(start, filterProviderId, filterModel)) { page, total -> page to total }
                        .flatMapLatest { (page, total) ->
                            val safePage = page.coerceAtMost((total - 1).coerceAtLeast(0) / CALLS_PAGE_SIZE)
                            llmCallRecordDao.getRecentCalls(start, CALLS_PAGE_SIZE, safePage * CALLS_PAGE_SIZE, filterProviderId, filterModel)
                                .map { calls -> Triple(calls, total, safePage) }
                        },
                    // 可选筛选选项列表（全局不限过滤条件时的渠道与模型列表）
                    combine(
                        llmCallRecordDao.getProviderStats(start),
                        llmCallRecordDao.getModelStats(start),
                        providerRepository.getAllProviders()
                    ) { allProviders, allModels, configuredProviders ->
                        providerCache = configuredProviders
                        val providerList = (allProviders.mapNotNull { p ->
                            val id = p.providerId ?: return@mapNotNull null
                            id to (p.providerName ?: id)
                        } + configuredProviders.map { it.id to it.name }).distinctBy { it.first }
                        val modelList = allModels.mapNotNull { it.model }.distinct()
                        val keyCounts = configuredProviders.associate { it.id to it.apiKeys.size }
                        Triple(providerList, modelList, keyCounts)
                    }
                ) { (rawTrend, summary), (pProviders, pPage, pTotal), (modelPaging, costStats), (calls, total, page), (availableProviders, availableModels, keyCounts) ->
                    val trend = window.padTrend(rawTrend)
                    val costs = withContext(Dispatchers.Default) {
                        val perCall = calls.associate {
                            it.record.id to callCostUsd(
                                it.record.providerId,
                                it.record.model,
                                it.record.inputTokens.toLong(),
                                it.record.cachedInputTokens.toLong(),
                                it.record.outputTokens.toLong(),
                                it.record.cacheCreationTokens.toLong()
                            )
                        }
                        val periodTotal = costStats.sumOf { s ->
                            callCostUsd(
                                s.providerId,
                                s.model,
                                s.inputTokens,
                                s.cachedInputTokens,
                                s.outputTokens,
                                s.cacheCreationTokens
                            ) ?: 0.0
                        }
                        perCall to periodTotal
                    }
                    TokenStatsUiState(
                        period = period,
                        summary = summary,
                        trend = trend,
                        providers = pProviders,
                        models = modelPaging.paged,
                        recentCalls = calls,
                        callsPage = page,
                        callsTotal = total,
                        providersPage = pPage,
                        providersTotal = pTotal,
                        modelsPage = modelPaging.page,
                        modelsTotal = modelPaging.total,
                        totalCostUsd = costs.second,
                        recentCallCosts = costs.first,
                        filterProviderId = filterProviderId,
                        filterModel = filterModel,
                        availableProviders = availableProviders,
                        availableModels = availableModels,
                        providerKeyCounts = keyCounts
                    )
                }
            }.collectLatest { _state.value = it }
        }.also { statsJob = it }
    }

    fun setPeriod(period: TokenStatsPeriod) {
        _period.value = period
        resetPages()
    }

    /** 设置供应商筛选（null 为全部）。 */
    fun setFilterProviderId(providerId: String?) {
        if (_filterProviderId.value == providerId) return
        _filterProviderId.value = providerId
        resetPages()
    }

    /** 设置模型筛选（null 为全部）。 */
    fun setFilterModel(model: String?) {
        if (_filterModel.value == model) return
        _filterModel.value = model
        resetPages()
    }

    /** 清除所有筛选条件。 */
    fun clearFilters() {
        if (_filterProviderId.value == null && _filterModel.value == null) return
        _filterProviderId.value = null
        _filterModel.value = null
        resetPages()
    }

    /** 调用明细翻页；越界时钳制到合法范围。 */
    fun setCallPage(page: Int) {
        val total = _state.value.callsTotal
        val lastPage = if (total == 0) 0 else (total - 1) / CALLS_PAGE_SIZE
        _callsPage.value = page.coerceIn(0, lastPage)
    }

    /** 渠道统计翻页；越界时钳制到合法范围。 */
    fun setProviderPage(page: Int) {
        val total = _state.value.providersTotal
        val lastPage = if (total == 0) 0 else (total - 1) / STATS_PAGE_SIZE
        _providerPage.value = page.coerceIn(0, lastPage)
    }

    /** 模型统计翻页；越界时钳制到合法范围。 */
    fun setModelPage(page: Int) {
        val total = _state.value.modelsTotal
        val lastPage = if (total == 0) 0 else (total - 1) / STATS_PAGE_SIZE
        _modelPage.value = page.coerceIn(0, lastPage)
    }

    /** 清空全部调用记录；Room Flow 自动把各聚合刷新为空。 */
    fun reset() {
        scope.launch {
            llmCallRecordDao.deleteAll()
            _filterProviderId.value = null
            _filterModel.value = null
            resetPages()
        }
    }

    private fun resetPages() {
        _callsPage.value = 0
        _providerPage.value = 0
        _modelPage.value = 0
    }

    /**
     * 单次调用的预估费用（USD）；模型无单价返回 null。
     * 单价解析与缓存价回退统一在 [ModelCostCalculator]。
     */
    private suspend fun callCostUsd(
        providerId: String?,
        model: String?,
        inputTokens: Long,
        cachedInputTokens: Long,
        outputTokens: Long,
        cacheCreationTokens: Long = 0
    ): Double? {
        val modelId = model ?: return null
        val provider = providerCache.firstOrNull { it.id == providerId }
        return modelCostCalculator.costUsd(
            providerId = providerId.orEmpty(),
            providerType = provider?.type ?: ProviderType.OPENAI,
            model = modelId,
            inputTokens = inputTokens,
            cachedInputTokens = cachedInputTokens,
            outputTokens = outputTokens,
            cacheCreationTokens = cacheCreationTokens
        )
    }

    private companion object {
        const val CALLS_PAGE_SIZE = 10
        const val STATS_PAGE_SIZE = 5
    }
}

internal data class TokenStatsWindow(
    val period: TokenStatsPeriod,
    val start: Long,
    val now: Long,
    val offsetMillis: Long
)

internal fun tokenStatsWindows(
    period: TokenStatsPeriod,
    nowMillis: () -> Long = System::currentTimeMillis
): Flow<TokenStatsWindow> = flow {
    while (true) {
        val now = nowMillis()
        val local = Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault())
        // 本地下一天不一定正好相隔 24 小时；「今天」还要在整点补齐没有调用的小时。
        val next = if (period == TokenStatsPeriod.TODAY) {
            local.truncatedTo(ChronoUnit.HOURS).plusHours(1)
        } else {
            local.toLocalDate().plusDays(1).atStartOfDay(local.zone)
        }
        emit(TokenStatsWindow(period, period.startMillis(now), now, local.offset.totalSeconds * 1000L))
        delay((next.toInstant().toEpochMilli() - nowMillis()).coerceAtLeast(1L))
    }
}

/**
 * 把趋势聚合补全为周期内的完整时间轴：无记录的天/小时补 0，避免周期内调用集中在同一天时
 * 趋势只有单个点而无法绘制折线图。「全部」周期从最早有记录的那天起补到当天。
 */
internal fun TokenStatsWindow.padTrend(trend: List<DayCallStats>): List<DayCallStats> {
    if (trend.isEmpty()) return emptyList()
    val byDay = trend.associateBy { it.day }
    val isHourly = period == TokenStatsPeriod.TODAY
    val bucketMillis = if (isHourly) 3_600_000L else 86_400_000L
    val endIndex = (now + offsetMillis) / bucketMillis
    val startIndex = if (period == TokenStatsPeriod.ALL) trend.first().day else (start + offsetMillis) / bucketMillis
    if (startIndex > endIndex) return trend
    return (startIndex..endIndex).map { index ->
        byDay[index] ?: DayCallStats(index, 0, 0, 0, 0, 0, null, null)
    }
}
