package com.aharou.feature.settings.presentation

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.widget.Toast
import com.aharou.R
import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.domain.skill.SkillConfigRepository
import com.aharou.feature.agent.domain.skill.SkillForm
import com.aharou.feature.agent.domain.skill.SkillImportError
import com.aharou.feature.agent.domain.skill.SkillImportReport
import com.aharou.feature.agent.domain.skill.SkillMoveResult
import com.aharou.feature.agent.domain.skill.SkillRepository
import com.aharou.feature.agent.domain.skill.SkillScope
import com.aharou.feature.agent.domain.skill.market.MarketSkill
import com.aharou.feature.agent.domain.skill.market.SkillCategoryTagger
import com.aharou.feature.agent.domain.skill.market.SkillInstallLocation
import com.aharou.feature.agent.domain.skill.market.SkillInstallSnapshot
import com.aharou.feature.agent.domain.skill.market.SkillMarketRepository
import com.aharou.feature.agent.domain.skill.market.SkillMarketTranslator
import com.aharou.feature.agent.domain.skill.market.SkillRepoAccess
import com.aharou.feature.agent.domain.skill.market.SkillTranslation
import com.aharou.feature.agent.domain.skill.market.hasUpdate
import com.aharou.feature.agent.domain.skill.market.needsTranslation
import com.aharou.feature.agent.domain.skill.market.translationKey
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 技能与技能市场：本地技能的增删改导入导出，以及市场源的列表、检索、翻译、分类、详情与安装。
 *
 * 从 `SettingsViewModel` 整块搬出——这块自带两个后台任务（译文回流、分类打标），
 * 与设置页其余开关没有耦合。搬走后主 ViewModel 少 30 多个符号。
 *
 * 生命周期：单例常驻，[ensureStarted] 后才开始拉列表（设置页首次进技能页时调用）。
 */
@Singleton
class SkillSettingsController @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val skillRepository: SkillRepository,
    private val skillConfigRepository: SkillConfigRepository,
    private val skillMarketRepository: SkillMarketRepository,
    private val skillMarketTranslator: SkillMarketTranslator,
    private val skillCategoryTagger: SkillCategoryTagger,
    private val publisher: com.aharou.feature.im.domain.maibot.SkillPublisher,
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var started = false

    private val _skills = MutableStateFlow<List<SkillUiEntry>>(emptyList())
    val skills: StateFlow<List<SkillUiEntry>> = _skills.asStateFlow()

    /** 技能配置变更信号（含外部改动）：主 ViewModel 据此刷新列表。 */
    val changes: Flow<Unit> = skillConfigRepository.changes

    private val _saveState = MutableStateFlow<SkillSaveState>(SkillSaveState.Idle)
    val saveState: StateFlow<SkillSaveState> = _saveState.asStateFlow()

    private val _importState = MutableStateFlow<SkillImportState>(SkillImportState.Idle)
    val importState: StateFlow<SkillImportState> = _importState.asStateFlow()

    /** 正在删除的技能名（非 null 表示删除进行中，用于弹窗转圈与禁用按钮）。 */
    private val _deleting = MutableStateFlow<String?>(null)
    val deleting: StateFlow<String?> = _deleting.asStateFlow()

    /** 已归档技能：删除只是移入归档区，在列表里不再出现，但能单向搬回。 */
    private val _archived = MutableStateFlow<List<SkillRepository.ArchivedSkill>>(emptyList())
    val archived: StateFlow<List<SkillRepository.ArchivedSkill>> = _archived.asStateFlow()

    /** 正搬动的技能名（防重复点）；结果经 [moveResult] 交给界面提示一次。 */
    private val _moving = MutableStateFlow<String?>(null)
    val moving: StateFlow<String?> = _moving.asStateFlow()

    private val _moveResult = MutableStateFlow<SkillMoveResult?>(null)
    val moveResult: StateFlow<SkillMoveResult?> = _moveResult.asStateFlow()

    private val _exportState = MutableStateFlow<SkillExportState>(SkillExportState.Idle)
    val exportState: StateFlow<SkillExportState> = _exportState.asStateFlow()

    // ── 市场 ──

    private val _marketSources = MutableStateFlow<List<Pair<String, String>>>(emptyList())
    val marketSources: StateFlow<List<Pair<String, String>>> = _marketSources.asStateFlow()

    private val _marketSourceId = MutableStateFlow("")
    val marketSourceId: StateFlow<String> = _marketSourceId.asStateFlow()

    private val _marketSkills = MutableStateFlow<List<MarketSkillUi>>(emptyList())
    val marketSkills: StateFlow<List<MarketSkillUi>> = _marketSkills.asStateFlow()

    /** 市场条目的中文译文（按分支、目录与技能名区分）：仓库没给中文的由模型后台翻，翻好一批刷新一批。 */
    private val _marketTranslations = MutableStateFlow<Map<String, SkillTranslation>>(emptyMap())
    val marketTranslations: StateFlow<Map<String, SkillTranslation>> = _marketTranslations.asStateFlow()

    /** 当前源的后台翻译任务：换源时取消上一轮，免得旧源的译文回来刷到新列表上。 */
    private var marketTranslateJob: Job? = null

    /** 最近一次搜索的关键词；译文逐批回流时用它重筛，中文关键词才搜得出来。 */
    private var lastMarketQuery: String = ""

    /** 市场条目的分类（按分支、目录与技能名区分）：技能元数据里没有，交给模型按描述打标。 */
    private val _marketCategories = MutableStateFlow<Map<String, List<String>>>(emptyMap())
    val marketCategories: StateFlow<Map<String, List<String>>> = _marketCategories.asStateFlow()

    /** 当前是否正在后台进行分类打标，供列表空分类提示准确判断（避免拿全局缓存大小对比当前源大小）。 */
    private val _marketCategorizing = MutableStateFlow(false)
    val marketCategorizing: StateFlow<Boolean> = _marketCategorizing.asStateFlow()

    /** 当前源的分类打标任务：换源时取消上一轮。 */
    private var marketCategoryJob: Job? = null

    /** 当前正在安装/更新的市场技能 key（[MarketSkill.translationKey]），用于按钮 loading 与防连点。 */
    private val _installingSkillKey = MutableStateFlow<String?>(null)
    val installingSkillKey: StateFlow<String?> = _installingSkillKey.asStateFlow()

    private val _marketLoading = MutableStateFlow(false)
    val marketLoading: StateFlow<Boolean> = _marketLoading.asStateFlow()

    private val _marketAlert = MutableStateFlow<MarketAlert?>(null)
    val marketAlert: StateFlow<MarketAlert?> = _marketAlert.asStateFlow()

    private val _marketDetail = MutableStateFlow<MarketDetailUi?>(null)
    val marketDetail: StateFlow<MarketDetailUi?> = _marketDetail.asStateFlow()

    /** 列表当前显示的是关键词检索结果（不是某个源/仓库的完整列表）。 */
    private val _marketSearching = MutableStateFlow(false)
    val marketSearching: StateFlow<Boolean> = _marketSearching.asStateFlow()

    /** 上次按地址列出的仓库与它的完整技能列表：同一地址再搜就在这份缓存里筛，不重复拉。 */
    private var marketAdhocInput = ""
    private var marketAdhocSkills: List<MarketSkill> = emptyList()

    /** 「粘贴仓库地址」加载出来的仓库（owner/name），作为临时源挂在源列表末尾。 */
    private var marketAdhocRepo: String? = null

    /** 当前源拉到的完整列表（不随搜索变）：关键词搜索在它上面筛，不是筛上一次的结果。 */
    private var marketSourceSkills: List<MarketSkill> = emptyList()
    private class MarketRequest(val adhoc: Boolean)
    private var marketRequest: MarketRequest? = null
    private var marketLoadJob: Job? = null
    private var marketDetailJob: Job? = null
    private var marketLocation: SkillInstallLocation? = null
    private var marketInstalls = SkillInstallSnapshot()
    private var marketScope = SkillScope.GLOBAL
    private var installRevision = 0L

    fun ensureStarted() {
        if (started) return
        started = true
        refreshSkills()
        refreshArchived()
    }

    // ── 本地技能 ──

    /** 重新扫描技能（进入设置页 / 启停切换后调用，反映磁盘上增删改）。 */
    fun refreshSkills() {
        scope.launch {
            _skills.value = withContext(Dispatchers.IO) {
                val disabled = skillConfigRepository.disabledNames()
                skillRepository.listAllSkills().map { entry ->
                    SkillUiEntry(
                        name = entry.skill.name,
                        description = entry.skill.description,
                        scope = entry.scope,
                        disabled = entry.skill.name.lowercase() in disabled,
                        instructions = entry.skill.instructions,
                        requiredTools = entry.skill.requiredTools,
                        builtin = entry.scope == SkillScope.BUILTIN
                    )
                }
            }
        }
    }

    /** 切换技能的启用/禁用状态（写入对应作用域的 skills.json）。 */
    fun setSkillEnabled(name: String, enabled: Boolean, scope: SkillScope) {
        setSkillsEnabled(listOf(name), enabled, scope)
    }

    /** 批量切换技能启用状态：逐条写回各自的 skills.json，全部写完只刷一次列表。 */
    fun setSkillsEnabled(names: Collection<String>, enabled: Boolean, scope: SkillScope) {
        val targets = names.filter { it.isNotBlank() }.distinct()
        if (targets.isEmpty()) return
        this.scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    targets.forEach { skillRepository.setSkillDisabled(it, !enabled, scope) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                FileLogger.w(TAG, "更新技能启停状态失败", e)
                withContext(Dispatchers.Main) {
                    Toast.makeText(context, R.string.skills_editor_error_io, Toast.LENGTH_LONG).show()
                }
            } finally {
                refreshSkills()
            }
        }
    }

    /**
     * 删除指定作用域的技能（删除其目录，不可恢复），完成后刷新列表。
     * 删除本体在 IO 线程跑（远程模式经 SFTP 递归删，不能在主线程）；期间 [deleting] 置名供 UI 转圈。
     */
    fun deleteSkill(name: String, scope: SkillScope) {
        if (_deleting.value != null) return
        _deleting.value = name
        this.scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val root = skillMarketRepository.installLocation()?.root(scope)
                    if (skillRepository.deleteSkill(name, scope) && root != null &&
                        root == skillMarketRepository.installLocation()?.root(scope)
                    ) {
                        skillMarketRepository.forgetInstalls(root, listOf(name))
                    }
                }
                refreshSkills()
                refreshArchived()
            } finally {
                _deleting.value = null
            }
        }
    }

    /** 刷新已归档列表（全局 + 项目合并，按归档时间倒序）。 */
    fun refreshArchived() {
        scope.launch {
            _archived.value = withContext(Dispatchers.IO) {
                SkillScope.entries.filter { it != SkillScope.BUILTIN }
                    .flatMap { skillRepository.listArchivedSkills(it) }
                    .sortedByDescending { it.archivedAt }
            }
        }
    }

    /** 把归档的技能搬回原作用域；同名已存在或目录不存在时失败，通过 [onResult] 在主线程回调。 */
    fun restoreArchived(
        skill: SkillRepository.ArchivedSkill,
        onResult: (Boolean, Int?) -> Unit = { _, _ -> }
    ) {
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                val restored = skillRepository.restoreArchivedSkill(skill)
                if (restored) {
                    true to null
                } else {
                    val reason = if (skillRepository.hasSkillDirConflict(skill)) {
                        R.string.skills_import_error_name_conflict
                    } else {
                        R.string.skills_editor_error_io
                    }
                    false to reason
                }
            }
            if (result.first) {
                refreshSkills()
                refreshArchived()
            }
            withContext(Dispatchers.Main) { onResult(result.first, result.second) }
        }
    }

    /**
     * 批量删除同一作用域下的技能：逐条删目录，全部删完只刷一次列表。
     * 删除中途 [_deleting] 逐个置为当前处理的技能名，界面转圈与重复点击拦截沿用单条那套。
     */
    fun deleteSkills(names: Collection<String>, scope: SkillScope) {
        val targets = names.filter { it.isNotBlank() }.distinct()
        if (targets.isEmpty() || _deleting.value != null) return
        this.scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val root = skillMarketRepository.installLocation()?.root(scope)
                    val done = mutableListOf<String>()
                    for (name in targets) {
                        if (root != skillMarketRepository.installLocation()?.root(scope)) break
                        _deleting.value = name
                        if (skillRepository.deleteSkill(name, scope) &&
                            root == skillMarketRepository.installLocation()?.root(scope)
                        ) done += name
                    }
                    if (done.isNotEmpty() && root != null) skillMarketRepository.forgetInstalls(root, done)
                }
                refreshSkills()
                refreshArchived()
            } finally {
                _deleting.value = null
            }
        }
    }

    /**
     * 把技能在全局与当前项目之间搬（整包导出 → 导入 → 删源，见 [SkillRepository.moveSkill]）。
     * 本体在 IO 线程跑，期间 [moving] 置名供 UI 转圈；结果写进 [moveResult]。
     */
    fun moveSkill(name: String, fromScope: SkillScope, toScope: SkillScope) {
        if (_moving.value != null || fromScope == toScope) return
        _moving.value = name
        scope.launch {
            try {
                _moveResult.value = withContext(Dispatchers.IO) {
                    val location = skillMarketRepository.installLocation()
                    val result = skillRepository.moveSkill(name, fromScope, toScope)
                    if (result == SkillMoveResult.OK && location != null &&
                        location.root(SkillScope.PROJECT) == skillMarketRepository.installLocation()?.root(SkillScope.PROJECT)
                    ) {
                        skillMarketRepository.moveInstall(location.root(fromScope), location.root(toScope), name)
                    }
                    result
                }
                refreshSkills()
            } finally {
                _moving.value = null
            }
        }
    }

    /** 界面提示过之后清掉，避免重组时又弹一次。 */
    fun clearMoveResult() {
        _moveResult.value = null
    }

    /**
     * 保存技能。[originalName] 为编辑前的名称，新建时为 null；
     * 结果转成 [saveState]，编辑页据此退回列表或就地报错。
     */
    fun saveSkill(form: SkillForm, skillScope: SkillScope, originalName: String? = null) {
        if (_saveState.value is SkillSaveState.Saving) return
        _saveState.value = SkillSaveState.Saving
        scope.launch {
            val error = withContext(Dispatchers.IO) {
                skillRepository.save(form, skillScope, originalName)
            }
            _saveState.value = if (error == null) {
                SkillSaveState.Saved
            } else {
                SkillSaveState.Failed(error)
            }
            if (error == null) refreshSkills()
        }
    }

    fun clearSaveState() {
        _saveState.value = SkillSaveState.Idle
    }

    /**
     * 从所选 Markdown 文件导入技能：读取文本并写入指定作用域。
     * 扩展名不在白名单内直接报「类型不支持」，不落盘。
     */
    fun importSkillFromMarkdown(uri: Uri, skillScope: SkillScope) {
        if (_importState.value is SkillImportState.Running) return
        _importState.value = SkillImportState.Running
        scope.launch {
            val report = withContext(Dispatchers.IO) {
                val name = queryDisplayName(uri)
                if (!name.hasExtension(MARKDOWN_EXTENSIONS)) {
                    SkillImportReport(emptyList(), fatal = SkillImportError.UNSUPPORTED_FILE)
                } else {
                    runCatching {
                        val text = context.contentResolver.openInputStream(uri)
                            ?.bufferedReader()?.use { it.readText() }
                            ?: throw java.io.IOException("openInputStream returned null")
                        skillRepository.importMarkdown(text, name.substringBeforeLast('.'), skillScope)
                    }.getOrElse { SkillImportReport(emptyList(), fatal = SkillImportError.IO_FAILED) }
                }
            }
            finishSkillImport(report)
        }
    }

    /** 从所选 zip 压缩包导入技能（可含多个技能），写入指定作用域。 */
    fun importSkillsFromZip(uri: Uri, skillScope: SkillScope) {
        if (_importState.value is SkillImportState.Running) return
        _importState.value = SkillImportState.Running
        scope.launch {
            val report = withContext(Dispatchers.IO) {
                val name = queryDisplayName(uri)
                if (!name.hasExtension(ZIP_EXTENSIONS)) {
                    SkillImportReport(emptyList(), fatal = SkillImportError.UNSUPPORTED_FILE)
                } else {
                    runCatching {
                        context.contentResolver.openInputStream(uri)?.use { input ->
                            skillRepository.importZip(input, name.substringBeforeLast('.'), skillScope)
                        } ?: throw java.io.IOException("openInputStream returned null")
                    }.getOrElse { SkillImportReport(emptyList(), fatal = SkillImportError.INVALID_ARCHIVE) }
                }
            }
            finishSkillImport(report)
        }
    }

    private suspend fun finishSkillImport(report: SkillImportReport) {
        _importState.value = SkillImportState.Done(report)
        if (report.imported.isNotEmpty()) refreshSkills()
    }

    fun clearImportState() {
        _importState.value = SkillImportState.Idle
    }

    /**
     * 导出技能：在缓存目录打一个 zip，成功后由 UI 弹系统分享。
     * 内置技能也能导——正文从 assets 现攒一份 SKILL.md 打进包里，导出的东西同样能导回来。
     */
    fun publishSkill(entry: SkillUiEntry) {
        scope.launch {
            val result = publisher.publish(entry.name, entry.scope)
            withContext(Dispatchers.Main) {
                android.widget.Toast.makeText(context, result.message, android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }

    fun exportSkill(entry: SkillUiEntry) {
        if (_exportState.value is SkillExportState.Running) return
        _exportState.value = SkillExportState.Running
        scope.launch {
            val file = withContext(Dispatchers.IO) {
                val bytes = runCatching { skillRepository.exportZip(entry.name, entry.scope) }.getOrNull()
                if (bytes == null) return@withContext null
                runCatching {
                    // 缓存目录已在 FileProvider 的授权范围里（见 res/xml/file_paths.xml 的 cache-path）
                    val dir = File(context.cacheDir, EXPORT_DIR).apply { mkdirs() }
                    File(dir, "${entry.name}.zip").apply { writeBytes(bytes) }
                }.getOrNull()
            }
            _exportState.value = if (file == null) {
                SkillExportState.Failed
            } else {
                SkillExportState.Ready(file, entry.name)
            }
        }
    }

    /** UI 弹过分享面板后调，避免重组时重复弹。 */
    fun clearExportState() {
        _exportState.value = SkillExportState.Idle
    }

    /** 查询所选文件的显示名（含扩展名）；取不到时回退到 URI 末段。 */
    private fun queryDisplayName(uri: Uri): String {
        val queried = runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull()
        return queried ?: uri.lastPathSegment?.substringAfterLast('/').orEmpty()
    }

    // ── 市场 ──

    /** 市场源列表（id → 显示名），并在当前选中源失效时重置为第一个。 */
    @Synchronized
    fun refreshMarketSources() {
        // 用 App 内语言（per-app 语言下进程 Locale 未必跟着 App 走，详见 SkillMarketRepository.appLanguage）
        val lang = context.resources.configuration.locales[0].language
        val sources = skillMarketRepository.sources()
            // 检索型源不进源列表：它没有自己的技能清单，只是给关键词搜索提供接口
            .filterValues { !it.isSearch }
            .map { (id, def) -> id to def.displayName(lang) }
        // 自己贴的仓库排第一个：刚加载完就在最显眼处，不会被挤到滑动条的末尾看不见
        _marketSources.value = adhocSourceEntry() + sources
        if (_marketSources.value.none { it.first == _marketSourceId.value }) {
            closeSkillMarket()
            _marketSourceId.value = _marketSources.value.firstOrNull()?.first.orEmpty()
        }
    }

    private fun isSearchSource(sourceId: String) =
        skillMarketRepository.sources()[sourceId]?.isSearch == true

    /** 切换市场源并重新拉取其技能列表。 */
    @Synchronized
    fun selectMarketSource(sourceId: String) {
        if (_marketSourceId.value == sourceId) {
            when {
                // 搜过之后点回当前源＝把完整列表拿回来（否则停在筛过的结果上出不去）
                _marketSearching.value -> loadMarketSkills()
                // 没搜过就是手动刷新：列表可能来自 12 小时缓存，用户要的是现在重拉
                !isSearchSource(sourceId) -> loadMarketSkills(force = true)
            }
            return
        }
        _marketSourceId.value = sourceId
        _marketSearching.value = false
        loadMarketSkills()
    }

    /** 重新拉取当前源（进入市场页时调用）。 */
    @Synchronized
    fun refreshMarket() {
        val sourceId = _marketSourceId.value
        when {
            sourceId.isBlank() || sourceId == ADHOC_MARKET_ID ->
                marketAdhocInput.takeIf { it.isNotBlank() }?.let { loadMarketFromRepo(it) }
            !isSearchSource(sourceId) -> loadMarketSkills(force = true)
        }
    }

    /**
     * 关键词搜索：地址框填了仓库地址就在那个仓库里筛，没填就在当前选中的源里筛。
     * 传空关键词时自动退回当前源完整列表。
     */
    @Synchronized
    fun searchMarket(query: String, address: String) {
        val q = query.trim()
        val addr = address.trim()
        if (q.isBlank()) {
            if (_marketSearching.value) {
                lastMarketQuery = ""
                _marketSearching.value = false
                _marketAlert.value = null
                val source = if (_marketSourceId.value == ADHOC_MARKET_ID) marketAdhocSkills else marketSourceSkills
                publishMarket(source)
            }
            return
        }
        when {
            addr.isNotEmpty() -> searchMarketInRepo(addr, q)
            _marketSourceId.value == ADHOC_MARKET_ID ->
                marketAdhocInput.takeIf { it.isNotBlank() }?.let { searchMarketInRepo(it, q) }
            else -> searchMarketInSource(q)
        }
    }

    /** 在线检索：调用已配置的检索型源（如 skills.sh）做全网关键词搜索。 */
    @Synchronized
    fun searchMarketOnline(query: String) {
        val q = query.trim()
        if (q.length < 2) return
        val searchSourceId = skillMarketRepository.defaultSearchSourceId() ?: return
        startMarketLoad(clear = true, adhoc = false) { request ->
            val listing = skillMarketRepository.searchSkills(searchSourceId, q)
            publishIfCurrent(request) {
                marketSourceSkills = listing.skills
                lastMarketQuery = ""
                _marketSearching.value = true
                publishMarket(listing.skills)
                translateMarket(listing.skills)
                if (listing.failed) _marketAlert.value = MarketAlert.LoadFailed
                else if (listing.skills.isEmpty()) _marketAlert.value = MarketAlert.NoMatchInRepo
            }
        }
    }

    /**
     * 在当前源的完整列表里就地筛，不发网络请求（进市场页时已经拉过）。
     * 结果是列表的视图，点回当前源名就能回到完整列表。
     */
    private fun searchMarketInSource(query: String) {
        if (marketRequest?.adhoc == true) {
            cancelMarketRequests()
            marketRequest = MarketRequest(adhoc = false)
        }
        if (marketSourceSkills.isEmpty() && !_marketLoading.value) {
            _marketAlert.value = MarketAlert.MarketNotLoaded
            return
        }
        lastMarketQuery = query
        _marketSearching.value = true
        refilterMarket()
        if (!_marketLoading.value) translateMarket(marketSourceSkills)
    }

    /** 在指定地址的仓库里筛技能：同一地址已经列过就直接在缓存里筛，不重复拉。 */
    private fun searchMarketInRepo(address: String, query: String) {
        loadRepo(address, query, useCache = true)
    }

    /**
     * 技能名、显示名、描述，以及模型翻好的中文译文，任一命中即算匹配。
     *
     * 译文必须算进来：仓库元数据基本都是英文，用户输入中文时只有译文里才有可匹配的文字。
     */
    private fun MarketSkill.matchesQuery(query: String, translation: SkillTranslation?): Boolean {
        val q = query.lowercase()
        return name.lowercase().contains(q) ||
            displayName.lowercase().contains(q) ||
            description.lowercase().contains(q) ||
            translation?.name?.lowercase()?.contains(q) == true ||
            translation?.description?.lowercase()?.contains(q) == true
    }

    /**
     * 按用户粘贴的仓库地址列出技能：地址认不出来或仓库里没技能时给一句提示，不清空现有列表。
     * 支持 GitHub / Gitee / GitLab / Gitea 系（带 `tree/分支/子目录` 的链接也能直接贴）。
     */
    @Synchronized
    fun loadMarketFromRepo(input: String) {
        val address = input.trim()
        if (address.isNotBlank()) loadRepo(address, query = "", useCache = false)
    }

    private fun loadRepo(address: String, query: String, useCache: Boolean) {
        val cached = if (useCache && address == marketAdhocInput && marketAdhocSkills.isNotEmpty()) {
            SkillMarketRepository.RepoListing(marketAdhocRepo.orEmpty(), "", marketAdhocSkills)
        } else null
        startMarketLoad(clear = false, adhoc = true) { request ->
            val listing = cached ?: skillMarketRepository.listFromRepo(address)
            publishIfCurrent(request) {
                if (listing == null) {
                    _marketAlert.value = if (SkillRepoAccess.isSkillSite(address)) {
                        MarketAlert.SkillSiteNeedsDetail
                    } else MarketAlert.InvalidAddress
                    return@publishIfCurrent
                }
                marketAdhocInput = address
                marketAdhocSkills = listing.skills
                marketAdhocRepo = listing.repo
                _marketSourceId.value = ADHOC_MARKET_ID
                refreshAdhocSourceEntry()
                lastMarketQuery = query
                _marketSearching.value = query.isNotBlank()
                if (query.isBlank()) publishMarket(listing.skills) else refilterMarket()
                translateMarket(listing.skills)
                if (listing.failed) _marketAlert.value = MarketAlert.LoadFailed
                else if (listing.skills.isEmpty()) _marketAlert.value = MarketAlert.NoSkills
            }
        }
    }

    private fun adhocSourceEntry(): List<Pair<String, String>> =
        marketAdhocRepo?.let { listOf(ADHOC_MARKET_ID to it) }.orEmpty()

    /** 把「粘贴地址」那个源插到源列表最前面（没加载过仓库时就相当于没这一项）。 */
    private fun refreshAdhocSourceEntry() {
        _marketSources.value =
            adhocSourceEntry() + _marketSources.value.filterNot { it.first == ADHOC_MARKET_ID }
    }

    /**
     * 拉取当前源的技能列表。列表先铺出来、描述随后流式补上，所以不等全部读完就能看到内容；
     * 真取不到时给「加载失败」提示，而不是当作「这个源没技能」（那是两回事）。
     */
    @Synchronized
    fun loadMarketSkills(force: Boolean = false) {
        val sourceId = _marketSourceId.value
        if (sourceId.isBlank()) {
            closeSkillMarket()
            return
        }
        if (sourceId == ADHOC_MARKET_ID) {
            loadRepo(marketAdhocInput, query = "", useCache = !force)
            return
        }
        startMarketLoad(clear = true, adhoc = false) { request ->
            val listing = skillMarketRepository.listSkills(
                sourceId = sourceId,
                onUpdate = { partial ->
                    publishIfCurrent(request) { if (_marketLoading.value) publishSource(partial) }
                },
                useCache = !force
            )
            publishIfCurrent(request) {
                publishSource(listing.skills)
                translateMarket(listing.skills)
                if (listing.failed) _marketAlert.value = MarketAlert.LoadFailed
            }
        }
    }

    private fun publishSource(skills: List<MarketSkill>) {
        marketSourceSkills = skills
        if (_marketSearching.value) refilterMarket() else publishMarket(skills)
    }

    private fun startMarketLoad(clear: Boolean, adhoc: Boolean, load: suspend (MarketRequest) -> Unit) {
        cancelMarketRequests()
        val request = MarketRequest(adhoc)
        marketRequest = request
        val location = skillMarketRepository.installLocation()
        val revision = installRevision
        marketLocation = location
        if (clear) {
            marketSourceSkills = emptyList()
            _marketSkills.value = emptyList()
        }
        _marketLoading.value = true
        _marketAlert.value = null
        _marketSearching.value = false
        lastMarketQuery = ""
        marketLoadJob = scope.launch(Dispatchers.IO) {
            try {
                val installs = skillMarketRepository.installSnapshot(location)
                publishIfCurrent(request) {
                    if (revision == installRevision) marketInstalls = installs
                }
                load(request)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                FileLogger.w(TAG, "加载技能市场失败", e)
                publishIfCurrent(request) { _marketAlert.value = MarketAlert.LoadFailed }
            } finally {
                publishIfCurrent(request) { _marketLoading.value = false }
            }
        }
    }

    // 不能只核对源 id：A→B→A、同一仓库两次检索都可能有旧回调晚到。
    @Synchronized
    private fun publishIfCurrent(request: MarketRequest, publish: () -> Unit) {
        if (marketRequest === request) publish()
    }

    private fun cancelMarketRequests() {
        marketRequest = null
        marketLoadJob?.cancel()
        marketTranslateJob?.cancel()
        marketCategoryJob?.cancel()
        _marketCategorizing.value = false
        closeMarketDetail()
        _marketLoading.value = false
    }

    @Synchronized
    fun closeSkillMarket() {
        cancelMarketRequests()
        _marketSearching.value = false
        _marketSkills.value = emptyList()
        _marketAlert.value = null
        marketLocation = null
        marketInstalls = SkillInstallSnapshot()
        marketSourceSkills = emptyList()
    }

    @Synchronized
    fun closeMarketDetail() {
        marketDetailJob?.cancel()
        marketDetailJob = null
        _marketDetail.value = null
    }

    @Synchronized
    fun setMarketScope(scope: SkillScope) {
        if (scope == SkillScope.BUILTIN || scope == marketScope) return
        marketScope = scope
        refreshInstallFlags()
    }

    /**
     * 把列表里没有中文的条目丢给模型翻（后台、逐批回流）。
     * 换源/换仓库会取消上一轮：译文按仓库、分支、目录与技能名归属，回来也不会串到别的源上。
     */
    private fun translateMarket(skills: List<MarketSkill>) {
        val request = marketRequest ?: return
        marketTranslateJob?.cancel()
        if (skills.isEmpty()) return
        marketTranslateJob = scope.launch {
            val job = coroutineContext[Job]
            val cached = skillMarketTranslator.cached()
            publishIfCurrent(request) {
                if (marketTranslateJob !== job) return@publishIfCurrent
                _marketTranslations.value = cached
                if (_marketSearching.value) refilterMarket()
            }
            if (skills.none { it.needsTranslation() && it.translationKey() !in cached }) return@launch
            var translated = 0
            skillMarketTranslator.translate(skills) { batch ->
                publishIfCurrent(request) {
                    if (marketTranslateJob !== job) return@publishIfCurrent
                    translated += batch.size
                    _marketTranslations.value = _marketTranslations.value + batch
                    if (_marketSearching.value) refilterMarket()
                }
            }
            publishIfCurrent(request) {
                if (marketTranslateJob === job && translated == 0) _marketAlert.value = MarketAlert.TranslateUnavailable
            }
        }
    }

    /** 用 [lastMarketQuery] 重新筛一遍当前列表（译文回流后调用）；不在搜索态就直接返回。 */
    private fun refilterMarket() {
        val q = lastMarketQuery
        if (q.isBlank()) return
        val source = if (_marketSourceId.value == ADHOC_MARKET_ID) marketAdhocSkills else marketSourceSkills
        val hits = source.filter { it.matchesQuery(q, _marketTranslations.value[it.translationKey()]) }
        publishMarket(hits)
        _marketAlert.value = if (hits.isEmpty()) MarketAlert.NoMatchInRepo else null
    }

    /**
     * 给列表里的技能打分类（后台、逐批回流）。换源/换仓库会取消上一轮：
     * 分类按仓库、分支、目录与技能名归属，回来也不会串到别的源上。
     */
    private fun categorizeMarket(skills: List<MarketSkill>) {
        val request = marketRequest ?: return
        marketCategoryJob?.cancel()
        if (skills.isEmpty()) {
            _marketCategorizing.value = false
            return
        }
        _marketCategorizing.value = true
        marketCategoryJob = scope.launch {
            val job = coroutineContext[Job]
            try {
                val cached = skillCategoryTagger.cached()
                publishIfCurrent(request) { _marketCategories.value = cached }
                if (skills.all { it.translationKey() in cached }) return@launch
                skillCategoryTagger.categorize(skills) { batch ->
                    publishIfCurrent(request) { _marketCategories.value = _marketCategories.value + batch }
                }
            } finally {
                publishIfCurrent(request) {
                    if (marketCategoryJob === job) _marketCategorizing.value = false
                }
            }
        }
    }

    /**
     * 用户主动按分类筛时才去算分类（默认不跑）。
     *
     * 分类是要花 token 的打标，而它只是个筛选项——进市场就自作主张跑一遍，
     * 对不关心分类的人就是白花钱。已经有任务在跑时直接返回，不打断已有的进度。
     */
    @Synchronized
    fun ensureMarketCategories() {
        if (marketCategoryJob?.isActive == true) return
        val skills = if (_marketSourceId.value == ADHOC_MARKET_ID) marketAdhocSkills else marketSourceSkills
        if (skills.isEmpty()) return
        if (skills.all { it.translationKey() in _marketCategories.value }) return
        categorizeMarket(skills)
    }

    private fun toMarketUi(skill: MarketSkill): MarketSkillUi {
        val record = marketInstalls.record(skill, marketScope)
        return MarketSkillUi(skill, installed = record != null, hasUpdate = record?.hasUpdate(skill.version) == true)
    }

    private fun refreshInstallFlags() {
        _marketSkills.value = _marketSkills.value.map { toMarketUi(it.skill) }
        _marketDetail.value?.let { _marketDetail.value = it.copy(ui = toMarketUi(it.ui.skill)) }
    }

    /** 列表的统一出口：把领域模型映射成 UI 模型（已安装 / 有无更新）。 */
    private fun publishMarket(skills: List<MarketSkill>) {
        _marketSkills.value = skills.map { toMarketUi(it) }
    }

    // 补读 SKILL.md 后名称、版本可能变化，点击时用同一仓库路径的最新条目。
    private fun currentListingSkill(skill: MarketSkill): MarketSkill? = _marketSkills.value.firstOrNull {
        val item = it.skill
        item.sourceId == skill.sourceId && item.host == skill.host && item.repo == skill.repo &&
            item.branch == skill.branch && item.dir == skill.dir && item.isDirectory == skill.isDirectory &&
            item.archivePath == skill.archivePath && (item.name == skill.name ||
                (skill.isDirectory && !skill.needsLocate && skill.name == skill.dir.substringAfterLast('/')))
    }?.skill

    /** 打开市场详情页并拉取详情（文件清单 + SKILL.md）。拉不到也进页面，只是内容为空。 */
    @Synchronized
    fun openMarketDetail(skill: MarketSkill) {
        val request = marketRequest ?: return
        val selected = currentListingSkill(skill) ?: return
        marketDetailJob?.cancel()
        _marketDetail.value = MarketDetailUi(toMarketUi(selected), loading = true, detail = null)
        marketDetailJob = scope.launch(Dispatchers.IO) {
            val job = coroutineContext[Job]
            val detail = runCatching { skillMarketRepository.loadDetail(selected) }.getOrNull()
            publishIfCurrent(request) {
                if (marketDetailJob === job) {
                    val enriched = detail?.enrichedSkill
                    if (enriched != null && enriched != selected) {
                        applyEnrichedSkill(selected, enriched)
                    }
                    val currentUi = toMarketUi(enriched ?: selected)
                    _marketDetail.value = _marketDetail.value?.copy(ui = currentUi, loading = false, detail = detail)
                }
            }
        }
    }

    /** 详情读到 SKILL.md 后同步回填内存里的列表条目，缓解 MAX_ENRICH 之后缺描述/缺版本更新检测。 */
    private fun applyEnrichedSkill(original: MarketSkill, enriched: MarketSkill) {
        fun replace(list: List<MarketSkill>): List<MarketSkill> = list.map { item ->
            if (item.sourceId == original.sourceId && item.host == original.host &&
                item.repo == original.repo && item.branch == original.branch &&
                item.dir == original.dir && item.isDirectory == original.isDirectory &&
                item.archivePath == original.archivePath
            ) enriched else item
        }
        marketSourceSkills = replace(marketSourceSkills)
        if (_marketSourceId.value == ADHOC_MARKET_ID) {
            marketAdhocSkills = replace(marketAdhocSkills)
        }
        _marketSkills.value = _marketSkills.value.map { ui ->
            val item = ui.skill
            if (item.sourceId == original.sourceId && item.host == original.host &&
                item.repo == original.repo && item.branch == original.branch &&
                item.dir == original.dir && item.isDirectory == original.isDirectory &&
                item.archivePath == original.archivePath
            ) toMarketUi(enriched) else ui
        }
    }

    /** 从市场安装（已存在则覆盖更新）一个技能到指定作用域，完成后刷新市场与本地列表。 */
    @Synchronized
    fun installFromMarket(skill: MarketSkill, skillScope: SkillScope) {
        if (_importState.value is SkillImportState.Running || _installingSkillKey.value != null || marketRequest == null) return
        val selected = currentListingSkill(skill) ?: _marketDetail.value?.ui?.skill?.takeIf { it == skill } ?: return
        val location = marketLocation ?: skillMarketRepository.installLocation()?.also { marketLocation = it }
        if (location == null) {
            _importState.value = SkillImportState.Done(SkillImportReport(emptyList(), fatal = SkillImportError.IO_FAILED))
            return
        }
        if (skillScope == SkillScope.PROJECT && !location.hasProjectAccess) {
            _importState.value = SkillImportState.Done(SkillImportReport(emptyList(), fatal = SkillImportError.NO_WORKSPACE))
            return
        }
        if (location.root(skillScope) != skillMarketRepository.installLocation()?.root(skillScope)) {
            _importState.value = SkillImportState.Done(SkillImportReport(emptyList(), fatal = SkillImportError.IO_FAILED))
            return
        }
        _installingSkillKey.value = selected.translationKey()
        _importState.value = SkillImportState.Running
        scope.launch(Dispatchers.IO) {
            try {
                val report = try {
                    skillMarketRepository.install(selected, skillScope, location)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    FileLogger.w(TAG, "市场技能安装失败", e)
                    SkillImportReport(emptyList(), fatal = SkillImportError.IO_FAILED)
                }
                finishSkillImport(report)
                if (report.imported.isNotEmpty()) refreshMarketInstalls(location, skillScope)
            } finally {
                _installingSkillKey.value = null
            }
        }
    }

    private fun refreshMarketInstalls(location: SkillInstallLocation, skillScope: SkillScope) {
        val current: SkillInstallLocation
        val revision: Long
        synchronized(this) {
            current = marketLocation ?: return
            if (current.root(skillScope) != location.root(skillScope)) return
            revision = ++installRevision
        }
        val installs = skillMarketRepository.installSnapshot(current)
        synchronized(this) {
            if (marketLocation !== current || revision != installRevision) return
            marketInstalls = installs
            refreshInstallFlags()
        }
    }

    private companion object {
        const val TAG = "SkillSettingsController"
    }
}
