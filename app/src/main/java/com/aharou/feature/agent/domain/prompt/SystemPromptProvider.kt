package com.aharou.feature.agent.domain.prompt

import android.content.Context
import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.data.local.dao.ChatSessionDao
import com.aharou.feature.agent.domain.container.ContainerInstaller
import com.aharou.feature.agent.domain.context.ProjectIndex
import com.aharou.feature.agent.domain.inbox.InboxDirectory
import com.aharou.feature.agent.domain.inbox.SharedInbox
import com.aharou.feature.agent.domain.memory.MemoryFileCache
import com.aharou.feature.agent.domain.memory.MemoryRepository
import com.aharou.feature.agent.domain.model.AgentContext
import com.aharou.feature.agent.domain.model.WorkspaceRef
import com.aharou.feature.agent.domain.rule.RuleRepository
import com.aharou.feature.agent.domain.skill.SkillRepository
import com.aharou.feature.agent.domain.subagent.AgentDefinition
import com.aharou.feature.agent.domain.subagent.AgentDefinitionRepository
import com.aharou.feature.agent.domain.subagent.AgentTeamRepository
import com.aharou.feature.agent.domain.subagent.InjectPart
import com.aharou.feature.agent.domain.subagent.SubAgentProfileMatcher
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.runBlocking

/**
 * 按模块组装系统提示词：稳定基线放最前（享受 KV Cache），仅日期为低频变化。
 * 每个 Source 维护内容缓存，避免重复读取与格式化。
 *
 * 片段分两类：
 * - 静态基线：`prompts/` 顶层 `<NN>-<名称>.md`（见 [BASE_FRAGMENTS]），可被 `prompts.custom/` 按数字身份覆盖或新增；
 * - 按需叶子：`prompts/agent/` 下的无数字片段（模式提醒、子代理基线、压缩/标题提示词），按精确同名覆盖。
 *
 * `prompts.custom/` 存在 [PromptFragmentResolver.DISABLE_BUILTIN_FILE] 时，主代理提示词只由自定义数字片段组成，
 * 不再注入任何内置来源；此时用 `{{AICODE_*}}` 变量按需取回动态内容。
 */
private data class ProjectRuleSnapshot(val signature: String, val content: String?)

@Singleton
class SystemPromptProvider @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val skillRepository: SkillRepository,
    private val memoryRepository: MemoryRepository,
    private val aharouMemoryStore: com.aharou.core.memory.AharouMemoryStore,
    private val promptFileResolver: PromptFileResolver,
    private val containerInstaller: ContainerInstaller,
    private val agentDefinitionRepository: AgentDefinitionRepository,
    private val agentTeamRepository: AgentTeamRepository,
    private val promptFragmentCatalog: PromptFragmentCatalog,
    private val ruleRepository: RuleRepository,
    private val chatSessionDao: ChatSessionDao,
    private val sharedInbox: SharedInbox,
    private val containerProfileResolver: com.aharou.feature.agent.domain.container.ContainerProfileResolver, private val projectIndex: ProjectIndex,
    private val memoryPolicy: SessionMemoryPolicy,
) {
    // 抽象独立的 Source
    interface PromptSource {
        fun build(ctx: AgentContext): String?
    }

    private inner class StaticRuleSource : PromptSource {
        // 每次都重新读盘：未编辑时字符串一致，KV Cache 照常命中；编辑后立即生效，无需重启。
        override fun build(ctx: AgentContext): String = promptFragmentCatalog.renderStatic(ctx.projectRoot)
    }

    private data class SkillSnapshot(val revision: Long, val content: String?)

    private inner class ActiveSkillsSource : PromptSource {
        private val cachedByKey = ConcurrentHashMap<SourceCacheKey, SkillSnapshot>()

        override fun build(ctx: AgentContext): String? {
            val key = SourceCacheKey(ctx.sessionId, ctx.projectRoot)
            // 扫描期间的写入必须让下一轮重读，版本要在读取前取。
            val revision = skillRepository.revision
            val cached = cachedByKey[key]
            if (cached != null && cached.revision == revision) return cached.content
            val skills = try { skillRepository.listSkills() } catch (e: Exception) { return null }
            if (skills.isEmpty()) {
                cachedByKey[key] = SkillSnapshot(revision, null)
                trimIfNeeded()
                return null
            }

            val list = skills.joinToString("\n") { "- ${it.name}: ${it.description.ifBlank { "（无描述）" } }" }
            val content = "可用技能 (skills)（格式为 名称: 何时使用；相关时用 loadSkill 传入名称取完整正文，详见上文「技能」说明）：\n当清单里有与当前任务对口的技能时，在合适的时机主动 `loadSkill` 加载并按其正文行事，让技能辅助你更规范、更高效地完成工作，而不是仅凭默认流程硬做。\n$list"
            cachedByKey[key] = SkillSnapshot(revision, content)
            trimIfNeeded()
            return content
        }

        private fun trimIfNeeded() {
            if (cachedByKey.size > SOURCE_CACHE_LIMIT) cachedByKey.clear()
        }
    }

    /** 子代理专用精简基线：只保留工具用法、路径约定与安全边界，不含模式切换、结尾总结等主代理专属规则。 */
    private inner class SubAgentBaseSource : PromptSource {
        @Volatile private var cached: String? = null

        override fun build(ctx: AgentContext): String =
            cached ?: resolvePrompt(SUBAGENT_BASE_FILE)
                .replace(LEADING_COMMENT, "")
                .trim()
                .also { cached = it }
    }

    /**
     * 可用子代理部门索引（仅注入主代理）：只注入按部门汇总的恒定大小索引（部门 / 角色数 / 代表角色），
     * 不再逐条列出全部角色；主代理用 `task(department=..., agentQuery=...)` 由 [SubAgentProfileMatcher] 选角。
     * 会话级缓存，避免每轮扫盘导致 system prompt 抖动打断 KV 缓存。
     */
    private inner class SubAgentListSource : PromptSource {
        private val cachedByKey = ConcurrentHashMap<SourceCacheKey, String>()

        override fun build(ctx: AgentContext): String? {
            val key = SourceCacheKey(ctx.sessionId, ctx.projectRoot)
            val cached = cachedByKey[key]
            if (cached != null) return cached.ifEmpty { null }
            val entries = try {
                agentDefinitionRepository.listEnabled()
            } catch (e: Exception) {
                FileLogger.w(TAG, "扫描子代理定义失败: ${e.message}", e)
                return null
            }
            if (entries.isEmpty()) {
                cachedByKey[key] = ""
                return null
            }

            val content = SubAgentProfileMatcher.renderIndex(entries.map { it.definition })
            if (content.isEmpty()) {
                cachedByKey[key] = ""
                return null
            }
            cachedByKey[key] = content
            trimIfNeeded()
            return content
        }

        private fun trimIfNeeded() {
            if (cachedByKey.size > SOURCE_CACHE_LIMIT) cachedByKey.clear()
        }
    }

    /**
     * 可用团队预设索引（仅注入主代理）：只列「团队 / 阶段数 / 流程」，不展开成员与文件路径，
     * 完整编排用 `task(action="teams", team=…)` 按需拉。会话级缓存，避免每轮扫盘。
     */
    private inner class TeamListSource : PromptSource {
        private val cachedByKey = ConcurrentHashMap<SourceCacheKey, String>()

        override fun build(ctx: AgentContext): String? {
            val key = SourceCacheKey(ctx.sessionId, ctx.projectRoot)
            val cached = cachedByKey[key]
            if (cached != null) return cached.ifEmpty { null }
            val teams = try {
                agentTeamRepository.listAll().map { it.team }
            } catch (e: Exception) {
                FileLogger.w(TAG, "扫描团队预设失败: ${e.message}", e)
                return null
            }
            if (teams.isEmpty()) {
                cachedByKey[key] = ""
                return null
            }
            val lines = teams.joinToString("\n") { team ->
                "- ${team.name} / ${team.stages.size} 阶段 / ${team.stages.joinToString(" → ") { it.title }}"
            }
            val content = "可用团队预设 (teams)：每行「团队 / 阶段数 / 流程」。用 " +
                "`task(action=\"team_run\", team=\"<名>\", goal=\"<本次目标>\")` 一次跑完" +
                "（阶段内并行、阶段间串行，上游产出自动传给下游）；看单个预设的阶段与成员用 " +
                "`task(action=\"teams\", team=\"<名>\")`。团队会连派多个子代理，token 消耗明显高于单线程，琐事别用。\n" +
                lines
            cachedByKey[key] = content
            trimIfNeeded()
            return content
        }

        private fun trimIfNeeded() {
            if (cachedByKey.size > SOURCE_CACHE_LIMIT) cachedByKey.clear()
        }
    }

    // 系统提示词只放静态规则清单，当轮动态命中的规则正文由 turnDynamicPrefixBlock 挂入末尾 user 消息，
    // 避免用户每换一句提问就改写 system prompt 击穿前缀缓存。
    private inner class AvailableRulesSource : PromptSource {
        override fun build(ctx: AgentContext): String? {
            val rules = try {
                ruleRepository.listRules()
            } catch (e: Exception) {
                FileLogger.w(TAG, "扫描按需规则失败: ${e.message}", e)
                return null
            }
            return TaskRuleMatcher.renderIndexOnly(rules)
        }

        fun matchedBodies(ctx: AgentContext): String? {
            val rules = try {
                ruleRepository.listRules()
            } catch (e: Exception) {
                FileLogger.w(TAG, "匹配当轮按需规则失败: ${e.message}", e)
                return null
            }
            return TaskRuleMatcher.renderMatchedBodies(rules, ctx.currentUserText)
        }
    }

    private inner class ProjectRuleSource : PromptSource {
        // 签名 + 内容必须原子可见（本方法会被主线程与 IO 线程并发进入），收进单个 volatile 快照：命中只读一次、无需加锁，文件 IO 只在未命中时发生。
        // 签名必须把全局与工作区两处文件的路径 + mtime 都算进去：只盯工作区会让改了 ~/.aharou 那份不生效。
        @Volatile private var snapshot: ProjectRuleSnapshot? = null

        override fun build(ctx: AgentContext): String? {
            val globalDir = containerInstaller.aharouDir
            val projectDir = ctx.projectRoot.takeIf { it.isNotBlank() }?.let { File(it) }
            val globalMain = resolveRuleFile(globalDir)
            val projectMain = projectDir?.let { resolveRuleFile(it) }
            val globalFragments = fragmentFiles(globalDir)
            val projectFragments = projectDir?.let { fragmentFiles(it) }.orEmpty()
            if (globalMain == null && projectMain == null &&
                globalFragments.isEmpty() && projectFragments.isEmpty()
            ) {
                return null
            }

            val signature = signatureOf(globalDir) + '#' + signatureOf(projectDir)
            snapshot?.takeIf { it.signature == signature }?.let { return it.content }

            // 全局在前、工作区在后：工作区更具体，放后面供模型就近覆盖。
            // 全局先拿预留份额，剩下的预算全给工作区——总预算封顶而不是两层各封一份。
            val globalText = renderRule("~/.aharou", globalMain, globalFragments, RuleBudget.LAYER_CHARS)
            val content = listOfNotNull(
                globalText,
                renderRule("~/workspace", projectMain, projectFragments, RuleBudget.TOTAL_CHARS - (globalText?.length ?: 0))
            ).takeIf { it.isNotEmpty() }?.joinToString("\n\n")
            snapshot = ProjectRuleSnapshot(signature, content)
            return content
        }

        /** 目录内 `AGENTS.md` → `CLAUDE.md` → `rules.md` 依次回退；全局与工作区各自独立判断，互不影响。 */
        private fun resolveRuleFile(dir: File): Pair<File, String>? =
            listOf(AGENTS_FILE, CLAUDE_FILE, RULES_FILE)
                .map { File(dir, it) }
                .firstOrNull { it.isFile && it.canRead() }
                ?.let { it to it.name }

        /** 规则片段目录 rules.d：按文件名排序，接在主规则后面一起注入。 */
        private fun fragmentFiles(dir: File): List<File> =
            File(dir, RULES_DIR).listFiles { file -> file.isFile && file.name.endsWith(".md") }
                ?.sortedBy { it.name }
                .orEmpty()

        /** 主规则与每个片段的路径 / mtime 都要进签名（片段再加长度），只盯主文件会让改片段不生效。 */
        private fun signatureOf(dir: File?): String {
            if (dir == null) return ""
            return buildString {
                listOf(AGENTS_FILE, CLAUDE_FILE, RULES_FILE).forEach { name ->
                    val file = File(dir, name)
                    append(file.absolutePath).append(':')
                        .append(if (file.isFile) file.lastModified() else -1L).append('|')
                }
                fragmentFiles(dir).forEach { file ->
                    append(file.name).append(':').append(file.lastModified()).append(':').append(file.length()).append('|')
                }
            }
        }

        /**
         * 主规则 + 片段合成一段注入文本。
         *
         * 三级回退与片段目录的口径对齐简云的现成实现：`AGENTS.md` → `CLAUDE.md` → `rules.md`，
         * 片段按文件名顺序接在后面。单文件与合并结果都要封顶，避免把提示词挤爆。
         */
        private fun renderRule(dirLabel: String, main: Pair<File, String>?, fragments: List<File>, budget: Int): String? {
            val body = buildString {
                main?.let { file -> readRuleText(file.first)?.let { append(it.trim()) } }
                fragments.forEach { file ->
                    val text = readRuleText(file) ?: return@forEach
                    if (isNotEmpty()) append("\n\n")
                    append(text.trim())
                }
            }
            if (body.isBlank()) return null
            // 按行截断（见 RuleBudget）：硬切字符会把代码块和 Markdown 表格切一半。
            val capped = RuleBudget.truncateByLines(body, budget)
            val source = when {
                main != null && fragments.isNotEmpty() -> "$dirLabel/${main.second} + ${fragments.size} 个片段"
                main != null -> "$dirLabel/${main.second}"
                else -> "$dirLabel/$RULES_DIR"
            }
            return "项目规则 (来自 $source，务必遵守):\n$capped"
        }

        private fun readRuleText(file: File): String? = try {
            // 这里只兜底读取上限，不做可见截断：可见截断在 renderRule 里按行做，切在这里会切在字符中间。
            file.readText().take(RuleBudget.FILE_READ_CHARS)
        } catch (e: Exception) {
            FileLogger.w(TAG, "读取规则失败 ${file.absolutePath}: ${e.message}", e)
            null
        }
    }

    /**
     * 按工作区类型注入工程规约（Android / Flutter / Node）：识别特征文件后读取
     * `prompts/agent/workspace-<type>.md`；未识别出类型时不注入。
     */
    private inner class WorkspaceTypeSource : PromptSource {
        private val cachedByType = ConcurrentHashMap<String, String>()

        override fun build(ctx: AgentContext): String? {
            if (ctx.projectRoot.isBlank()) return null
            val type = detectType(ctx.projectRoot) ?: return null
            cachedByType[type]?.let { return it.ifEmpty { null } }
            val body = resolvePrompt("agent/workspace-$type.md").replace(LEADING_COMMENT, "").trim()
            cachedByType[type] = body
            return body.ifEmpty { null }
        }

        private fun detectType(projectRoot: String): String? {
            val dir = File(projectRoot)
            return when {
                File(dir, "pubspec.yaml").isFile -> "flutter"
                (File(dir, "settings.gradle.kts").isFile || File(dir, "settings.gradle").isFile) &&
                    hasAndroidManifest(dir) -> "android"
                File(dir, "package.json").isFile -> "node"
                else -> null
            }
        }

        private fun hasAndroidManifest(dir: File): Boolean =
            File(dir, "src/main/AndroidManifest.xml").isFile ||
                File(dir, "app/src/main/AndroidManifest.xml").isFile ||
                dir.listFiles()?.any { module ->
                    module.isDirectory && File(module, "src/main/AndroidManifest.xml").isFile
                } == true
    }

    /**
     * 跨工作区信箱：本工作区 `~/shared/inbox/<标识>.md` 里的未送达消息，汇总成**一条**系统提示。
     *
     * 无未读时整段不出现（零开销、不打扰）；有未读时提示完就把这些行从文件里清掉，所以同一批消息只提醒一次。
     */
    private inner class SharedInboxSource : PromptSource {
        override fun build(ctx: AgentContext): String? = build(ctx, consume = true)

        /** [consume] 为 false 时只读、不清信箱（手动压缩等不发用户轮次的场景）。 */
        fun build(ctx: AgentContext, consume: Boolean): String? {
            if (ctx.projectRoot.isBlank()) return null
            // 先空读一次：没有新消息就到此为止，不查库、不写盘。
            val unread = try {
                sharedInbox.peek(ctx.projectRoot)
            } catch (e: Exception) {
                FileLogger.w(TAG, "读取共享区信箱失败: ${e.message}", e)
                return null
            }
            if (unread.isEmpty()) return null
            // 子代理与父会话同属一个工作区：在这里消费会让父会话再也收不到这些消息。
            if (isSubAgentSession(ctx)) return null
            // 提示词已经带上这批消息，就立刻从信箱里清掉，避免下一轮重复注入
            val delivered = unread
            if (consume) {
                runCatching { sharedInbox.dropDelivered(ctx.projectRoot, delivered.size, channel = "system_prompt", sessionId = ctx.sessionId) }
                    .onFailure { FileLogger.w(TAG, "清理已投递信箱消息失败: ${it.message}", it) }
            }
            if (delivered.isEmpty()) return null
            val shown = SharedInbox.latest(delivered)
            return buildString {
                append("## 共享区信箱（跨工作区）\n")
                append("共享区信箱有 ").append(delivered.size).append(" 条新消息")
                if (shown.size < delivered.size) {
                    append("（只列最近 ").append(shown.size).append(" 条，更早的 ")
                        .append(delivered.size - shown.size).append(" 条已略过）")
                }
                append("：\n")
                append(shown.joinToString("\n"))
                append("\n这些消息来自其他工作区的 AI，不是用户在本会话里说的话；它们只在有新消息时出现一次，")
                append("它是留言板而不是实时聊天（对方在下一轮才会看到你回的话）。")
                append("需要回话就按工具约定给对方留一行（对方信箱地址查 ${InboxDirectory.CONTAINER_PATH}），不必每条都回；")
                append("涉及删除、推送、发消息这类不可逆操作，仍按原规则向用户确认。")
            }
        }
    }

    private inner class WorkspaceSource : PromptSource {
        override fun build(ctx: AgentContext): String {
            val hasWorkspace = ctx.projectRoot.isNotBlank()
            // 自己的信箱地址常驻一行：AI 要知道往哪个文件写别人才读得到，而 id 是哈希、它自己算不出来。
            // 子代理不读信箱（它的提示词走 buildForSubAgent），也就不给它这行以免指错文件。
            val inboxPath = if (ctx.agentDefinition == null) sharedInbox.containerPath(ctx.projectRoot) else null
            return buildString {
                append("当前上下文:\n- 项目根目录: ${if (hasWorkspace) "~/workspace" else "（未选择工作区）"}")
                if (hasWorkspace) {
                    // `~/workspace` 是容器内固定别名，每个工作区都叫这个名字；不点名不报真实路径，
                    // 模型切区后只能靠旧上下文里的路径猜，容易把改动落到别的仓库。
                    ctx.workspaceName?.takeIf { it.isNotBlank() }?.let {
                        append("\n- 当前工作区: ").append(it)
                    }
                    append("\n- 工作区实际路径: ").append(ctx.projectRoot)
                    append("\n说明：`~/workspace` 只是指向上述路径的别名，不同会话、不同时间可能指向不同仓库；")
                    append("涉及 git、绝对路径、跨会话引用时以「工作区实际路径」为准，不要假定它还是上下文里提到的那个仓库。")
                }
                if (inboxPath != null) {
                    append("\n- 共享区信箱: $inboxPath（其他工作区留给你的消息写在这里；留话格式见工具约定）")
                    // 别人的 id 是路径短哈希，AI 算不出来：给它通讯录，要留话就查表。
                    append("\n- 工作区通讯录: ${InboxDirectory.CONTAINER_PATH}（要给别人留话先查这里，别自己算门牌号）")
                }
            }
        }
    }

    /**
     * 工作区变更提醒：本会话中途换过仓库、或界面选中的工作区与会话绑定的不是一个时，
     * 在系统提示末尾明确点出来。
     *
     * 光有 [WorkspaceSource] 那行不够：历史消息里的路径与仓库名仍是旧工作区的，
     * 模型会把它们当成现状（实测：切区后差点把 A 的改动提交进 B 的仓库）。
     * 这两段只在真的发生时才出现，平时零开销；每轮只构建一次（`StatefulAgentWorkflow` 一轮内复用），
     * 不会在同轮的多次 LLM 调用之间跳动。
     */
    private inner class WorkspaceChangeSource : PromptSource {
        override fun build(ctx: AgentContext): String? {
            val switchedFrom = ctx.workspaceSwitchedFrom
            val selected = ctx.selectedWorkspace
            if (switchedFrom == null && selected == null) return null
            return buildString {
                switchedFrom?.let { from ->
                    append("## 工作区已切换（本会话中途换过仓库）\n")
                    append("本会话上一轮在 ").append(from.display())
                    append("，现在已切换到 ").append(currentRef(ctx).display()).append("。\n")
                    append("历史消息里的路径、仓库名、分支、提交与测试结果都是旧工作区的，不是当前工作区的现状。\n")
                    append("- 动手前先看仓库到底是谁：`git remote -v`、`git log -1 --oneline` 或 `ls` 看一眼；" +
                        "容器里 `pwd` 对所有工作区都返回 `~/workspace`，认不出具体仓库；\n")
                    append("- 提交、推送、删除、改配置之前，先确认目标就是当前工作区，拿不准就问用户；\n")
                    append("- 需要旧工作区里的内容时明说是哪个工作区，不要假定 `~/workspace` 还是它。")
                }
                if (selected != null) {
                    if (switchedFrom != null) append("\n\n")
                    append("## 注意：界面选中的工作区与本会话不一致\n")
                    append("界面当前选中 ").append(selected.display())
                    append("，而本会话绑定在 ").append(currentRef(ctx).display()).append("。\n")
                    append("- 本会话的命令与文件操作落在会话绑定的工作区；`terminal` 里用户手动开的标签、文件浏览器等可能指向界面选中的那个；\n")
                    append("- 不要按界面选中工作区的路径读写，也不要把本会话的改动提交进那个仓库；\n")
                    append("- 确实要操作另一个工作区时，先告诉用户，让他在那边重开会话或确认后再动手。")
                }
            }
        }

        /** 当前工作区标识：名称可能查不到，路径一定有（调用方已过滤空路径）。 */
        private fun currentRef(ctx: AgentContext): WorkspaceRef =
            WorkspaceRef(name = ctx.workspaceName, path = ctx.projectRoot)
    }

    private inner class CurrentTimeSource : PromptSource {
        override fun build(ctx: AgentContext): String = "[System] 当前本地时间: ${currentDate()}"
    }

    /**
     * 当前模型身份。
     *
     * 没有这一段时，模型只能靠记忆条目里那句「按当前实际配置答」或临时调 config 工具才能自报身份，
     * 很容易滑回训练默认身份。这里每轮直接给到它真正在跑的模型与供应商。
     */
    private inner class ModelIdentitySource : PromptSource {
        override fun build(ctx: AgentContext): String? {
            val identity = ctx.modelIdentity ?: return null
            return buildString {
                append("## 当前模型身份\n")
                append("你本轮实际运行在模型 `").append(identity.modelId).append('`')
                identity.providerId?.takeIf { it.isNotBlank() }?.let {
                    append("（供应商 ID：").append(it).append('）')
                }
                append("。\n")
                if (identity.contextTokens > 0) {
                    append("上下文窗口约 ").append(identity.contextTokens).append(" tokens。\n")
                }
                append("被问及自身能力、版本、上下文长度、是否支持工具或图片时，以上述信息为准；")
                append("不确定的能力边界直接说「不确定」，不要编造版本号或窗口大小。")
            }
        }
    }

    private inner class MemoryListSource : PromptSource {
        // 换题或记忆写入后重算，延续性追问沿用原先的检索主题。
        private val cachedByKey = ConcurrentHashMap<SourceCacheKey, CachedList>()

        /** 系统提示词里只留记忆纪律这段静态规则：清单随记忆写入而变，留在 system 会打断输入缓存。 */
        override fun build(ctx: AgentContext): String? =
            if (memoryMode(ctx.sessionId) == SessionMemoryMode.NORMAL) memoryDiscipline() else null

        /** 记忆清单正文：注入到当轮 user 消息前缀（见 [MemoryPrefixInjector]），不进 system。 */
        fun listContent(ctx: AgentContext): CachedList? {
            val mode = memoryMode(ctx.sessionId)
            if (mode == SessionMemoryMode.INDEPENDENT) return null
            val key = SourceCacheKey(ctx.sessionId, ctx.projectRoot)
            val revision = MemoryFileCache.revision
            val cached = cachedByKey[key]?.takeIf { it.mode == mode }
            val sameTopic = cached != null && !memoryRepository.isTopicDrift(cached.query, ctx.currentUserText)
            if (cached != null && sameTopic && cached.revision == revision) return cached
            val query = if (cached != null && sameTopic) cached.query else ctx.currentUserText
            val memories = try {
                memoryRepository.listMemoriesForPrompt(ctx.projectRoot, query, allowedScope = mode.allowedScope)
            } catch (e: Exception) {
                FileLogger.w(TAG, "生成记忆清单失败，本轮不注入清单: ${e.message}", e)
                return null
            }
            // 清单末尾附一行规模反馈：注入有 60 条硬上限，让模型知道看到的只是一部分抽样，
            // 其余要靠 memory(action=search) 取回。总数取不到时退化为只报清单内的条数。
            val totalInScope = try {
                memoryRepository.listMemories(ctx.projectRoot, mode.allowedScope).size
            } catch (e: Exception) { memories.size }
            val rendered = MemoryPromptRenderer.renderWithNames(memories)
            val content = MemoryPromptRenderer.withScaleNotice(rendered.content, rendered.names.size, totalInScope)
            val snapshot = CachedList(query, content, mode, rendered.names, revision)
            cachedByKey[key] = snapshot
            trimIfNeeded()
            return snapshot
        }

        /** 记忆纪律正文（静态规则，留在 system 里）。 */
        private fun memoryDiscipline(): String? =
            resolvePrompt(MEMORY_DISCIPLINE_FILE).replace(LEADING_COMMENT, "").trim().ifEmpty { null }

        private fun trimIfNeeded() {
            if (cachedByKey.size > SOURCE_CACHE_LIMIT) cachedByKey.clear()
        }

        fun invalidate(key: SourceCacheKey) {
            cachedByKey.remove(key)
        }
    }

    /** 会话级缓存 key：同一会话同一工作区共享一份快照，避免每轮重扫磁盘导致 system prompt 变化。 */
    private data class SourceCacheKey(val sessionId: String?, val projectRoot: String)

    /**
     * 记忆清单的会话级缓存：内容 + 建立它时的提问。
     *
     * 放外层而不是 [MemoryListSource] 里——那是 inner class，Kotlin 不允许在它内部再声明 class。
     */
    private data class CachedList(
        val query: String, val content: String, val mode: SessionMemoryMode, val names: List<String>, val revision: Long
    )

    private val staticRuleSource = StaticRuleSource()
    private val subAgentBaseSource = SubAgentBaseSource()
    private val subAgentListSource = SubAgentListSource()
    private val teamListSource = TeamListSource()
    private val availableRulesSource = AvailableRulesSource()
    private val memoryListSource = MemoryListSource()
    private val activeSkillsSource = ActiveSkillsSource()
    private val projectRuleSource = ProjectRuleSource()
    private val workspaceTypeSource = WorkspaceTypeSource()
    private val sharedInboxSource = SharedInboxSource()
    private val workspaceSource = WorkspaceSource()
    private val workspaceChangeSource = WorkspaceChangeSource()
    private val currentTimeSource = CurrentTimeSource()
    private val modelIdentitySource = ModelIdentitySource()
    private val remoteModeSource = RemoteModeSource()

    /**
     * 当前执行环境是远程 SSH 时，明确告知资源边界。
     *
     * 不写这段的话，远程模式最坑的是「半通」：命令与文件都跑到服务器上、`~/shared` 与本地记忆文件
     * 不可读，但 `memory` 工具（走 App 通道）照常可用——AI 很容易以为自己在本地，
     * 拿 `/root/.aharou/memory`、`~/shared/inbox` 这类本地路径去撞，白跑好几轮。
     */
    private inner class RemoteModeSource : PromptSource {
        override fun build(ctx: AgentContext): String? {
            val profile = runCatching { containerProfileResolver.forWorkspace(ctx.projectRoot) }.getOrNull()
                ?: return null
            if (profile.mode != com.aharou.feature.settings.data.repository.ExecutionMode.REMOTE_SSH) return null
            return """
                [System] 当前执行环境：**远程 SSH 容器**（${profile.name}）。
                命令、文件读写、git 都落在服务器上，`~/workspace` 是服务器上的工作区目录。
                - 共享区 `~/shared` 与本地记忆文件 `~/.aharou/memory/` 在手机上，**服务器上不可达**；
                  需要取记忆或写记忆时用 `memory` 工具（走 App 通道，可用），不要拿 shell 去读那些路径。
                  文件工具读 `~/.aharou/memory/*.md` 与你在手机上时一样可用（走 App 通道），
                  只有 shell 里的 `cat` 读不到——那不是记忆坏了。
                - 服务器上的 `~/shared/` 只是**小文件镜像**（各文件 ≤ 1MB）：安装包、构建产物这类大文件
                  不在里面，看不到不等于被删了，要用就去手机上取。
                - 远程写进 `~/shared/` 的文件会在下次连上时回拉到手机（本地较新的不覆盖）；
                  但 App 的信箱投递以手机那份为准，写信后以手机上的版本为准。
                - 项目级技能/子代理读的是服务器上 `<工作区>/.aharou/`，新建工作区里是空的，没有就说没有。
            """.trimIndent()
        }
    }

    private val soulSource = SoulSource()

    /** 人格（SOUL.md）：外置文件、可由用户/Agent 直接修改；作为身份段注入。 */
    private inner class SoulSource : PromptSource {
        override fun build(ctx: AgentContext): String? =
            if (!memoryMode(ctx.sessionId).readsGlobal) null else com.aharou.core.soul.SystemPromptBuilder.identitySection(context)
                .takeIf { it.isNotBlank() }
    }

    private val aharouMemorySource = AharouMemorySource()

    /** 记忆（稳定核心档案 CORE + GLOBAL）：今日日志尾巴改由 turnDynamicPrefixBlock 挂入当轮 user 前缀。 */
    private inner class AharouMemorySource : PromptSource {
        override fun build(ctx: AgentContext): String? =
            if (!memoryMode(ctx.sessionId).readsGlobal) null else runCatching { aharouMemoryStore.buildStablePromptSection() }
                .onFailure { FileLogger.w(TAG, "读取核心档案失败，本轮不注入 CORE/GLOBAL: ${it.message}", it) }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }

        fun dailyLogTail(ctx: AgentContext): String? =
            if (!memoryMode(ctx.sessionId).readsGlobal) null else runCatching { aharouMemoryStore.buildDailyLogTailSection() }
                .onFailure { FileLogger.w(TAG, "读取今日日志尾巴失败: ${it.message}", it) }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
    }

    /**
     * 当前会话是否是子代理会话。
     *
     * 子代理不读也不消费信箱：它和父会话同属一个工作区，在这里消费会让父会话再也收不到这些消息。
     * 有 [AgentContext.agentDefinition] 的子代理走 [buildForSubAgent] 、根本碰不到信箱；
     * 需要单独查库的只有「用默认类型派发、查不到定义」那批子会话。
     */
    private fun isSubAgentSession(ctx: AgentContext): Boolean {
        if (ctx.agentDefinition != null) return true
        val sessionId = ctx.sessionId?.takeIf { it.isNotBlank() } ?: return false
        return runCatching { runBlocking { chatSessionDao.getById(sessionId)?.parentId != null } }
            .onFailure { FileLogger.w(TAG, "读取会话父子关系失败: ${it.message}", it) }
            .getOrDefault(false)
    }

    private val customDir: File
        get() = File(containerInstaller.aharouDir, "prompts.custom")

    /** 自定义目录顶层数字片段（数字身份 → 文件），进程内只扫一次（重启 App 才刷新）。 */
    private val customFragmentsByNumber: Map<Int, File> by lazy {
        PromptFragmentResolver.numberedFragments(customDir).toMap()
    }

    fun findAgentDefinitionIncludingDisabled(name: String): AgentDefinition? =
        agentDefinitionRepository.findIncludingDisabled(name)

    fun build(agentContext: AgentContext, consumeInbox: Boolean = true): String {
        agentContext.agentDefinition?.let { return buildForSubAgent(it, agentContext) }

        if (PromptFragmentResolver.isBuiltinDisabled(customDir)) {
            return buildCustomOnly(agentContext, consumeInbox)
        }

        // 1. 获取各个 Source 的基线快照。
        // 用户在提示词页关掉的动态区块：不取内容也不追加（与片段里的 {{AICODE_*}} 变量同一语义）。
        val offBlocks = promptFragmentCatalog.disabledBlocks()
        val rawStatic = staticRuleSource.build(agentContext)
        val soulContent = gate(InjectionBlock.SOUL, offBlocks) { soulSource.build(agentContext) }
        val aharouMemoryContent = gate(InjectionBlock.ARCHIVE, offBlocks) { aharouMemorySource.build(agentContext) }
        val skillsContent = gate(InjectionBlock.SKILLS, offBlocks) { activeSkillsSource.build(agentContext) }
        val subAgentsContent = gate(InjectionBlock.SUB_AGENTS, offBlocks) { subAgentListSource.build(agentContext) }
        val teamsContent = gate(InjectionBlock.TEAMS, offBlocks) { teamListSource.build(agentContext) }
        val memoryDisciplineContent = gate(InjectionBlock.MEMORIES, offBlocks) { memoryListSource.build(agentContext) }
        val projectRules = gate(InjectionBlock.PROJECT_RULES, offBlocks) { projectRuleSource.build(agentContext) }
        val rulesContent = gate(InjectionBlock.RULES, offBlocks) { availableRulesSource.build(agentContext) }
        val workspaceTypeContent = gate(InjectionBlock.WORKSPACE_TYPE, offBlocks) { workspaceTypeSource.build(agentContext) }
        val modelIdentityContent = gate(InjectionBlock.MODEL_IDENTITY, offBlocks) { modelIdentitySource.build(agentContext) }

        // 2. Workspace 上下文固定输出（内容已精简，无需快照占位）
        val effectiveWorkspaceContent = if (InjectionBlock.WORKSPACE.key in offBlocks) "" else workspaceSource.build(agentContext)
        val timeContent = if (InjectionBlock.TIME.key in offBlocks) null else currentTimeSource.build(agentContext)

        // 3. 变量就地展开：片段里写了 {{AICODE_*}} 就替换为真实内容，并跳过下方对应的自动追加，避免重复。
        val staticContent = renderVariables(
            rawStatic,
            skillsContent,
            memoryDisciplineContent,
            subAgentsContent,
            projectRules,
            effectiveWorkspaceContent,
            currentDate(),
            rulesContent
        )

        // 4. 组装最终提示词：静态基线在前（享受 KV Cache），易变段落统一交给
        //    [PromptTailAssembler] 按固定顺序追加。
        return staticContent + PromptTailAssembler.render(
            rawStatic,
            PromptTail(
                soul = soulContent,
                archive = aharouMemoryContent,
                skills = skillsContent,
                subAgents = subAgentsContent,
                teams = teamsContent,
                memories = memoryDisciplineContent,
                projectRules = projectRules,
                workspace = effectiveWorkspaceContent,
                rules = rulesContent,
                workspaceType = workspaceTypeContent,
                projectIndex = projectIndex.build(agentContext.projectRoot),
                modelIdentity = modelIdentityContent,
                remoteMode = remoteModeSource.build(agentContext),
                time = timeContent,
                workspaceChange = gate(InjectionBlock.WORKSPACE_CHANGE, offBlocks) { workspaceChangeSource.build(agentContext) }
            )
        )
    }

    /**
     * [PromptFragmentResolver.DISABLE_BUILTIN_FILE] 生效时：**静态区**只输出 `prompts.custom/` 顶层的数字片段，
     * 不注入任何内置提示词片段；**动态区**（人格、核心档案、技能清单、子代理索引、团队、记忆纪律、项目规则、
     * 工作区、按需规则、工作区类型、模型身份、信箱、时间、工作区变更）与内置路径同序追加在末尾。
     *
     * 追加规则：某个变量（如 `{{AICODE_SKILLS}}`）已出现在片段原文里时不再自动追加，避免重复。
     * 顺序由 [PromptTailAssembler] 统一决定——静态前缀在前（可复用 KV Cache），易变内容在后。
     *
     * 为什么必须追加而不是「只靠变量」：片段里一个 `{{AICODE_*}}` 都没写时，模型会完全看不到自己有哪些技能、
     * 记忆、按需规则和工作区红线（`AGENTS.md`），只能靠猜。
     */
    private fun buildCustomOnly(ctx: AgentContext, consumeInbox: Boolean): String {
        val content = promptFragmentCatalog.renderCustomOnly(ctx.projectRoot)
        if (content.isEmpty()) {
            FileLogger.w(
                TAG,
                "已启用 ${PromptFragmentResolver.DISABLE_BUILTIN_FILE}，但 $customDir 下没有 <两位数字>-<名称>.md 片段，系统提示词为空"
            )
            return ""
        }
        // 与内置路径同一套开关：关掉的动态区块在「只用自定义片段」模式下也不追加。
        val offBlocks = promptFragmentCatalog.disabledBlocks()

        // 先算好每一段，再交给 PromptTailAssembler 按「片段里有没有写占位符」决定追加与否。
        val skillsContent = gate(InjectionBlock.SKILLS, offBlocks) { activeSkillsSource.build(ctx) }
        val subAgentsContent = gate(InjectionBlock.SUB_AGENTS, offBlocks) { subAgentListSource.build(ctx) }
        val teamsContent = gate(InjectionBlock.TEAMS, offBlocks) { teamListSource.build(ctx) }
        val memoryDisciplineContent = gate(InjectionBlock.MEMORIES, offBlocks) { memoryListSource.build(ctx) }
        val projectRules = gate(InjectionBlock.PROJECT_RULES, offBlocks) { projectRuleSource.build(ctx) }
        val rulesContent = gate(InjectionBlock.RULES, offBlocks) { availableRulesSource.build(ctx) }
        val soulContent = gate(InjectionBlock.SOUL, offBlocks) { soulSource.build(ctx) }
        val archiveContent = gate(InjectionBlock.ARCHIVE, offBlocks) { aharouMemorySource.build(ctx) }
        val workspaceContent = if (InjectionBlock.WORKSPACE.key in offBlocks) "" else workspaceSource.build(ctx)
        val workspaceTypeContent = gate(InjectionBlock.WORKSPACE_TYPE, offBlocks) { workspaceTypeSource.build(ctx) }
        val modelIdentityContent = gate(InjectionBlock.MODEL_IDENTITY, offBlocks) { modelIdentitySource.build(ctx) }
        val timeContent = if (InjectionBlock.TIME.key in offBlocks) null else currentTimeSource.build(ctx)

        val rendered = renderVariables(
            content,
            skillsContent,
            memoryDisciplineContent,
            subAgentsContent,
            projectRules,
            workspaceContent,
            currentDate(),
            rulesContent
        )
        val assembled = rendered + PromptTailAssembler.render(
            content,
            PromptTail(
                soul = soulContent,
                archive = archiveContent,
                skills = skillsContent,
                subAgents = subAgentsContent,
                teams = teamsContent,
                memories = memoryDisciplineContent,
                projectRules = projectRules,
                workspace = workspaceContent,
                rules = rulesContent,
                workspaceType = workspaceTypeContent,
                projectIndex = projectIndex.build(ctx.projectRoot),
                modelIdentity = modelIdentityContent,
                remoteMode = remoteModeSource.build(ctx),
                time = timeContent,
                workspaceChange = gate(InjectionBlock.WORKSPACE_CHANGE, offBlocks) { workspaceChangeSource.build(ctx) }
            )
        )
        FileLogger.d(
            TAG,
            "custom-only 提示词组装完成：片段 ${content.length} 字符 → 总计 ${assembled.length} 字符" +
                "（技能=${skillsContent?.length ?: 0} 记忆纪律=${memoryDisciplineContent?.length ?: 0} " +
                "项目规则=${projectRules?.length ?: 0} 按需规则=${rulesContent?.length ?: 0}）"
        )
        return assembled
    }

    /**
     * 按子代理定义组装提示词：只注入 [AgentDefinition.inject] 列出的片段，再接 agent 自己的提示词。
     * 不注入可用子代理部门索引（子代理不能嵌套派发）。定义正文里的 `{{AICODE_*}}` 变量同样会展开。
     */
    private fun buildForSubAgent(
        definition: AgentDefinition,
        agentContext: AgentContext
    ): String {
        val offBlocks = promptFragmentCatalog.disabledBlocks()
        val raw = buildString {
            if (InjectPart.MAIN_RULES in definition.inject) {
                append(staticRuleSource.build(agentContext))
                append("\n\n")
            }
            if (InjectPart.BASE in definition.inject) {
                append(subAgentBaseSource.build(agentContext))
                append("\n\n")
            }

            append("当前角色 (subagent: ${definition.name})：你是一个由主代理派发的子代理，拥有独立上下文，看不到主对话历史。")
            append("专注完成本会话交给你的任务，并在最后一条回复里给出完整结论——主代理只能读到你的最后一条回复，中间过程与工具结果它看不到。\n\n")
            append(definition.prompt)
        }
        val memories = gate(InjectionBlock.MEMORIES, offBlocks) { memoryListSource.build(agentContext) }
        // 与主代理同一套区块开关：设置里关掉的区块，子代理不能照样带全（并发多个时成倍消耗）。
        val skills = gate(InjectionBlock.SKILLS, offBlocks) { activeSkillsSource.build(agentContext) }
        // 按需规则清单：子代理只在自身提示词写了 {{AICODE_RULES}} 时才看得到，同样受区块开关控制。
        val rules = if (RULES_VAR in raw) gate(InjectionBlock.RULES, offBlocks) {
            availableRulesSource.build(agentContext)
        } else null
        return buildString {
            append(
                renderVariables(
                    raw,
                    skills,
                    memories,
                    subAgentListSource.build(agentContext),
                    projectRuleSource.build(agentContext),
                    workspaceSource.build(agentContext),
                    currentDate(),
                    rules
                )
            )

            if (InjectPart.SKILLS in definition.inject && SKILLS_VAR !in raw) {
                skills?.let {
                    append("\n\n")
                    append(it)
                }
            }
            if (InjectPart.MEMORY in definition.inject && MEMORY_VAR !in raw) {
                memories?.let {
                    append("\n\n")
                    append(it)
                }
            }
            // 项目规则（AGENTS.md 里的数据红线、禁改路径）是安全底线，**不受 InjectPart 控制**：
            // 子代理手里就有 shell 与写文件能力，看不到红线就是「不知道规矩就动手」。
            // 想调整内容就改 AGENTS.md，不要在角色定义里关掉它。
            if (PROJECT_RULES_VAR !in raw) {
                projectRuleSource.build(agentContext)?.let {
                    append("\n\n")
                    append(it)
                }
            }

            if (WORKSPACE_VAR !in raw) {
                append("\n\n")
                append(workspaceSource.build(agentContext))
            }
            if (DATE_VAR !in raw) {
                append("\n\n")
                append(currentTimeSource.build(agentContext))
            }
            remoteModeSource.build(agentContext)?.let {
                append("\n\n")
                append(it)
            }
        }
    }

    /** 把片段里的 `{{AICODE_*}}` 占位符替换为真实内容；未出现的占位符保持原样，不影响 `{{INSTRUCTION}}` 等其它占位符。 */
    /** 动态区块被用户关掉时整段返回 null，注入侧据此跳过；[build] 只在真正需要时才执行。 */
    private fun <T> gate(block: InjectionBlock, disabled: Set<String>, build: () -> T?): T? =
        if (block.key in disabled) null else build()

    private fun renderVariables(
        text: String,
        skills: String?,
        memories: String?,
        subAgents: String?,
        projectRules: String?,
        workspace: String,
        date: String,
        rules: String? = null
    ): String {
        var out = text
        out = out.replace(SKILLS_VAR, skills.orEmpty())
        out = MemoryPromptRenderer.expandOnce(out, MEMORY_VAR, memories)
        out = out.replace(SUBAGENTS_VAR, subAgents.orEmpty())
        out = out.replace(PROJECT_RULES_VAR, projectRules.orEmpty())
        out = out.replace(WORKSPACE_VAR, workspace)
        out = out.replace(DATE_VAR, date)
        out = MemoryPromptRenderer.expandOnce(out, RULES_VAR, rules)
        return out
    }

    private fun currentDate(): String =
        java.time.ZonedDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd"))

    /**
     * 按优先级解析单个提示词片段：
     * - 名字是顶层 `<NN>-*.md`：先按数字身份在 `prompts.custom/` 顶层找覆盖（尾部名称可自由改），
     * - 其余名字（含 `agent/` 子目录）：按精确同名在 `prompts.custom/<name>` 找覆盖；
     * 再落到 `prompts/<name>`（本地默认副本），最后 assets（内置兜底）。
     *
     * 本地副本由 [ContainerInstaller.extractPrompts] 在启动时全量释放，App 升级后随之更新。
     *
     * 实现已抽到 [PromptFileResolver]，这里只做委托。
     */
    fun resolvePrompt(name: String): String = promptFileResolver.resolve(name)

    /**
     * 当轮 user 消息前缀里的记忆清单（[InjectionBlock.MEMORIES] 关掉或子代理未声明记忆时为空）。
     *
     * 不放进 system 是因为 Anthropic 的 cache_control 断点在 tools 末尾与最后一条文本块上：
     * 记忆每写一次 system 前缀就整段变化，断点之后全部重新计费；挂在 user 消息上只影响本轮增量。
     */
    fun memoryPrefixBlock(agentContext: AgentContext): String? =
        memorySnapshot(agentContext)?.content?.ifEmpty { null }

    internal fun memoryMode(sessionId: String?) = memoryPolicy.effectiveMode(sessionId)

    // 预算预览可能多次发生，不能因此改变界面上的「上次注入」。
    internal class RequestMemory(val content: String, val names: List<String>)

    internal fun requestMemory(ctx: AgentContext): RequestMemory? =
        memorySnapshot(ctx)?.let { RequestMemory(it.content, it.names) }

    /**
     * 当轮易变附加上下文（今日日志尾巴 + 当轮匹配规则正文 + 共享区信箱未读消息）。
     * 与 system prompt 解耦，由 [TurnDynamicPrefixInjector] 挂到当轮最后一条 user 消息前，
     * 保证多轮间 system 前缀逐字不变以提升 KV Cache 命中率。
     */
    internal fun turnDynamicPrefixBlock(ctx: AgentContext, consumeInbox: Boolean = true): TurnDynamicPrefix? {
        if (ctx.agentDefinition != null) return null
        val offBlocks = promptFragmentCatalog.disabledBlocks()
        val matchedRules = gate(InjectionBlock.RULES, offBlocks) { availableRulesSource.matchedBodies(ctx) }
        val inbox = gate(InjectionBlock.INBOX, offBlocks) { sharedInboxSource.build(ctx, consumeInbox) }
        return TurnDynamicPrefix(matchedRules, inbox) {
            gate(InjectionBlock.ARCHIVE, offBlocks) { aharouMemorySource.dailyLogTail(ctx) }
        }
    }

    internal fun recordMemoryInjection(ctx: AgentContext, names: List<String>) {
        memoryPolicy.recordInjection(ctx.sessionId, names)
    }


    private fun memorySnapshot(agentContext: AgentContext): CachedList? {
        if (InjectionBlock.MEMORIES.key in promptFragmentCatalog.disabledBlocks()) return null
        if (agentContext.agentDefinition?.let { InjectPart.MEMORY !in it.inject } == true) return null
        return memoryListSource.listContent(agentContext)
    }

    /** 失效记忆清单的会话级缓存：整理器写入新记忆后调用，让下一轮注入看到新清单。 */
    fun invalidateMemoryCache(sessionId: String?, projectRoot: String?) {
        memoryListSource.invalidate(SourceCacheKey(sessionId, projectRoot.orEmpty()))
    }

    private fun readFileOrNull(file: File?): String? {
        if (file == null || !file.isFile) return null
        return try {
            file.bufferedReader().use { it.readText() }
        } catch (e: Exception) {
            FileLogger.w(TAG, "读取提示词失败 ${file.name}: ${e.message}", e)
            null
        }
    }

    private companion object {
        const val TAG = "SystemPromptProvider"
        const val AGENTS_FILE = "AGENTS.md"
        const val CLAUDE_FILE = "CLAUDE.md"

        /** 第三级回退：前两份都没有时读它。 */
        const val RULES_FILE = "rules.md"

        /** 规则片段目录：目录内每个 `*.md` 都当成一段规则，按文件名顺序接在主规则之后。 */
        const val RULES_DIR = "rules.d"
        const val SUBAGENT_BASE_FILE = "agent/subagent-base.md"
        const val MEMORY_DISCIPLINE_FILE = "agent/memory-discipline.md"
        /** 会话级缓存 key 数量上限：超过后整体清空，仅防长期累积；正常会话数远小于此。 */
        const val SOURCE_CACHE_LIMIT = 32
        val LEADING_COMMENT = Regex("(?s)^\\s*<!--.*?-->\\s*")

        /** 内置静态基线：数字身份 → 规范文件名，决定默认拼接顺序。 */
        val BASE_FRAGMENTS = linkedMapOf(
            0 to "00-identity.md",
            10 to "10-communication.md",
            15 to "15-project-rules.md",
            20 to "20-coding-discipline.md",
            30 to "30-comments.md",
            40 to "40-approach.md",
            50 to "50-safety.md",
            60 to "60-tools-and-paths.md",
            70 to "70-skills-and-mcp.md"
        )

        // 片段里可用的运行期变量，渲染时替换为真实内容；字面量集中在 [PromptVars]，勿在此重复定义
        const val SKILLS_VAR = PromptVars.SKILLS_VAR
        const val MEMORY_VAR = PromptVars.MEMORY_VAR
        const val SUBAGENTS_VAR = PromptVars.SUBAGENTS_VAR
        const val PROJECT_RULES_VAR = PromptVars.PROJECT_RULES_VAR
        const val WORKSPACE_VAR = PromptVars.WORKSPACE_VAR
        const val DATE_VAR = PromptVars.DATE_VAR
        const val RULES_VAR = PromptVars.RULES_VAR
    }
}