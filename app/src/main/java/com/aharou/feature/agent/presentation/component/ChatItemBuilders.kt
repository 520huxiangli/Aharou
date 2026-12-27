package com.aharou.feature.agent.presentation.component

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.aharou.R
import androidx.compose.runtime.Immutable
import com.aharou.core.theme.Brand
import com.aharou.core.theme.Spacing
import com.aharou.core.ui.ChevronRotationStyle
import com.aharou.core.ui.ExpandableChevronIcon
import com.aharou.feature.agent.presentation.AgentUIMessage
import com.aharou.feature.agent.presentation.MessageRole
import com.aharou.feature.agent.presentation.REASONING_CONTENT_TYPE
import com.aharou.feature.agent.presentation.TOOL_GROUP_CONTENT_TYPE
import com.aharou.feature.agent.presentation.TURN_HEADER_CONTENT_TYPE
import com.aharou.feature.agent.presentation.TurnHeaderState
import com.aharou.feature.agent.presentation.hasVisibleContent
import com.aharou.feature.agent.presentation.flattenTurnProcesses
import com.aharou.feature.agent.presentation.leadingHeadKey
import com.aharou.feature.agent.presentation.leadingHeadSessionKey
import com.aharou.feature.agent.presentation.turnKeyOf
import compose.icons.FeatherIcons
import compose.icons.feathericons.ArrowDown
import compose.icons.feathericons.ArrowUp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * 「消息 → 渲染项」的全部构造逻辑：分组判定、单条消息拆块（[messageRenderItems]）、整轮折叠与过程项
 * （[buildChatItems]）、以及待定位消息的查找（[findChatMessageIndex]）；文件尾是轮折叠头与回底按钮
 * 这类面板叶子组件。
 *
 * 单独成文件是因为 [AIChatPanel] 受单文件行数棘轮约束，只能缩不能涨：新增 UI 放这里、面板只留调用点。
 */

/**
 * 分组展开时成员行的左缩进：分组头与成员行行首元素原本左右完全对齐（同一格 16dp 图标 + 同一间距），
 * 看不出从属关系；给成员整行缩进一级，分组头是父、成员行是子，层级一眼可辨。
 * 固定取 16dp（不用 [Spacing.lg]：紧凑密度下它只有 14dp，缩进会随屏幕形态忽大忽小）。
 */
internal val ToolGroupMemberPadding = PaddingValues(start = 16.dp)

/**
 * 该消息是否参与「连续工具调用」分组。
 *
 * 上下文压缩失败/摘要、后台通知这些 TOOL 消息各有专用渲染分支（见 [AgentMessageItem] 的早退），
 * 混进分组会被当成普通工具行，故一并排除；普通消息（用户/助手）天然打断分组。
 *
 * **带附件的工具（`sendFile` / `generateImage`）也不分组**：它们产出的文件行就是结果本身，
 * 折进「N 次工具调用」后随分组默认收起，等于把发来的文件藏起来；留作顶层 item 才常显。
 */
internal fun AgentUIMessage.isGroupableTool(): Boolean =
    role == MessageRole.TOOL && !isCompactionFailure && !isContextSummary &&
        !isCompactionMarker && !isBackgroundNotification && !isSamplingLoopStop &&
        attachments.isEmpty() &&
        // 子代理派发卡有自己的分组渲染（组头 + 编号），折进「N 次工具调用」就只剩一排 task 行了
        !isSubAgentDispatchCard()

/** 分组标识：取组内首条消息 id，保证一批工具调用在追加过程中 item key 稳定（不会重建导致视口跳动）。 */
internal fun toolGroupKey(first: AgentUIMessage): String = "toolgroup:${first.id}"

/**
 * 工具分组的「暂缓折叠」状态。
 *
 * 分组成形（第二个工具出结果）就默认收起，但用户翻上去看历史时，这一下折叠会把他正在读的那几行
 * 从视口里抽走、下面的内容整体上移。规则因此改成：用户离底超过阈值（正在浏览）时，**刚成形且
 * 从未折叠过**的那一组先保持展开；回到底部再按原逻辑折起来。已经折过的组不受影响——它在浏览前
 * 就已经是一行，再折一次不会移动任何东西。
 *
 * 只看列表末尾那一组：分组成形总是发生在会话尾部；上翻补载的旧消息里的组如果也“暂缓”，
 * 翻历史时满屏都是展开的工具行——那是回归，不是本意。
 *
 * 手动点过的组由 groupOverrides 决定，优先级高于这里（见 buildTurnProcessItems）。
 */
internal class ToolFoldHoldBack {
    private val everFolded = HashSet<String>()

    /** 当前应保持展开的组 key（至多一个：列表末尾那一组）。 */
    var heldKeys by mutableStateOf<Set<String>>(emptySet())
        private set

    fun update(groupKeys: List<String>, browsing: Boolean) {
        if (!browsing) {
            // 回到底部：这些组按原逻辑折起来，从此算「折过」，上翻时不再为它们暂缓。
            everFolded += groupKeys
            if (heldKeys.isNotEmpty()) heldKeys = emptySet()
            return
        }
        val tail = groupKeys.lastOrNull()
        val next = if (tail != null && tail !in everFolded) setOf(tail) else emptySet()
        if (next != heldKeys) heldKeys = next
    }
}

/**
 * 该助手消息是否会渲染出「气泡下方的元信息行」——即能不能承接那排「复制 / 更多」按钮。
 *
 * 压缩标记、上下文摘要、压缩失败、后台通知条在 [AgentMessageItem] 里各有专用渲染分支并提前
 * return，不产生这一行；纯思考无正文的助手消息同理（没有正文可复制）。把「最新一条」的按钮
 * 挂到它们身上，整段会话就一个按钮都不剩。
 */
internal fun AgentUIMessage.rendersActionRow(): Boolean =
    role == MessageRole.ASSISTANT &&
        !isCompactionMarker && !isContextSummary && !isCompactionFailure && !isBackgroundNotification &&
        !isSamplingLoopStop &&
        (content.hasVisibleContent() || attachments.isNotEmpty())

/**
 * 单条消息（非工具分组）在一次渲染中占据的 item：
 * 超长助手正文拆成多条有界 chunk，其余消息 1:1。
 */
internal fun messageRenderItems(message: AgentUIMessage, showSoulHeader: Boolean = false): List<ChatRenderItem> {
    val canSplit = message.role == MessageRole.ASSISTANT &&
        !message.isCompactionMarker &&
        !message.isContextSummary &&
        !message.isCompactionFailure &&
        !message.isSamplingLoopStop &&
        !message.isBackgroundNotification &&
        message.content.length > CHUNK_SPLIT_THRESHOLD_CHARS
    if (!canSplit) {
        return listOf(
            ChatRenderItem(message = message, key = message.id, contentType = message.role.name, showSoulHeader = showSoulHeader)
        )
    }
    val slices = splitLongContent(message.content)
    if (slices.size <= 1) {
        // 只拆出一块（如无空行的超长单段）：等同普通消息。
        return listOf(
            ChatRenderItem(message = message, key = message.id, contentType = message.role.name, showSoulHeader = showSoulHeader)
        )
    }
    return slices.mapIndexed { idx, slice ->
        ChatRenderItem(
            message = message,
            key = "${message.id}#chunk$idx",
            contentType = "assistant-chunk",
            slice = slice,
            isChunkHeader = idx == 0,
            isChunkFooter = idx == slices.lastIndex,
            showSoulHeader = showSoulHeader && idx == 0,
        )
    }
}

/**
 * 该消息在整轮折叠里是否「常显」——不参与过程折叠，无论轮展开与否都显示。
 *
 * 仅限带附件的工具（`sendFile` / `generateImage` 产出的文件行）：文件就是结果本身，折进
 * 整轮折叠等于把产出物藏起来。后台通知与压缩卡片只是过程性提示，随过程一起折叠
 * （见 [isSystemCardInTurn]）。
 */
internal fun AgentUIMessage.isPersistentInTurn(): Boolean =
    role == MessageRole.TOOL && attachments.isNotEmpty()

/**
 * 系统注入的卡片型消息：后台通知条、压缩标记 / 摘要 / 压缩失败、采样熔断提示。
 *
 * 它们折进轮过程，且不得被选为轮「结果」或轮末耗时锚点——压缩摘要是 ASSISTANT 角色，
 * 不排除会顶掉真正的回复正文。
 */
internal fun AgentUIMessage.isSystemCardInTurn(): Boolean =
    isCompactionMarker || isContextSummary || isCompactionFailure || isBackgroundNotification ||
        isSamplingLoopStop

/** 能否作为一轮的「结果」：最后一条有可见正文的普通助手消息（系统卡片不算，见 [isSystemCardInTurn]）。 */
internal fun AgentUIMessage.isResultCandidate(): Boolean =
    role == MessageRole.ASSISTANT && !isSystemCardInTurn() && content.hasVisibleContent()

/**
 * LazyColumn 要求 item key 全局唯一，重复 key 会直接抛 IllegalArgumentException 把整页聊天崩掉。
 *
 * 同一条消息在分页补载 / 重试 / 过程项平铺的交界处可能被产出两次，这里做最后一道保险：
 * 保持原顺序，只在重复的后一条上加后缀。
 */
internal fun dedupeChatItemKeys(items: List<ChatRenderItem>): List<ChatRenderItem> {
    val seen = HashSet<String>(items.size)
    var suffix = 0
    return items.map { item ->
        if (seen.add(item.key)) {
            item
        } else {
            suffix++
            item.copy(key = "${item.key}#dup$suffix")
        }
    }
}

/**
 * 长消息拆块渲染：
 *
 * 超长助手正文（长文档复述）如果塞成单条 LazyColumn item，撑到几屏深时手势命中区
 * 会在列表可见区之外，深处表格的横滑/长按复制/点击全部失效（原版深处交互失效的根因）。
 * 限高+内滚的单窗口方案又会让窗口与列表世界之间出现「接不上、独立一块」的断接。
 *
 * 拆块的思路是：分裂成多条「有界高度」的列表 item，每条都是普通气泡（思考只在首块、
 * 操作行只在末块、相邻块零间距无缝衔接），列表单一滚动轴——世界上下完全接通、深处
 * 交互（表 8+ 横滑/复制/点击）因每条 item 高度有界而全部恢复。
 *
 * 若正文长度不超过阈值，不拆块，与普通消息完全一致。
 *
 * internal（而非 private）是为了让 [buildChatItems] 的用例能断言渲染项，见 ToolGroupExpansionTest。
 */
@Immutable
internal data class ChatRenderItem(
    val message: AgentUIMessage,
    val key: String,
    val contentType: String,
    val slice: String? = null,
    val isChunkHeader: Boolean = true,
    val isChunkFooter: Boolean = true,
    /** 是否在该 item 上渲染「身份行」（Soul 图标 + 名字）：每轮助手回复的首条。 */
    val showSoulHeader: Boolean = false,
    /**
     * 非空表示这是一条「连续工具调用」分组头 item。成员各自仍是独立 item（仅在该组展开时生成），
     * 因此无论展开与否，任何一条 item 的高度都有界——这是深处交互（表格横滑、长按复制）不失效的前提。
     */
    val toolGroup: List<AgentUIMessage>? = null,
    /** 分组当前是否展开（已含用户手动覆盖的结果）。 */
    val groupExpanded: Boolean = true,
    /** 非空 = 整轮折叠头 item（「执行中 / 已完成 Xs」）。 */
    val turnHeader: TurnHeaderState? = null,
    /** 轮头携带的过程项（思考 / 工具分组 / 中间正文）：由 [flattenTurnProcesses] 平铺进主列表。 */
    val turnProcess: List<ChatRenderItem> = emptyList(),
    /** 是否渲染消息自带的思考块；结果块把思考抽为过程项后传 false。 */
    val reasoningVisible: Boolean = true,
    /** 工具分组平铺后的成员行：作为主列表的独立 item 渲染，需缩进一级（[ToolGroupMemberPadding]）。 */
    val groupMember: Boolean = false,
    /** 整轮收尾态（仅轮头 item 有意义）：决定折叠头显示「已完成 / 处理失败 / 已取消」。 */
    val turnOutcome: TurnOutcome = TurnOutcome.DONE,
    /**
     * 非空表示这是一条「同轮并行派发的子代理」分组 item：下面是按顺序排好的 task 消息。
     * 只有连续且不少于两条时才合并，单条仍走原来的扁平行渲染。
     */
    val subAgentGroup: List<AgentUIMessage>? = null,
)

/**
 * 一轮任务的收尾态。取消态没有落库记录（历史里查不到），只能由调用方用实时状态指认；
 * 失败态从轮内消息上的错误标记还原。
 */
internal enum class TurnOutcome { DONE, FAILED, CANCELLED }

/**
 * 一轮的收尾态。
 *
 * 失败只认轮内**最后一条助手消息**的 `error`：中途某个工具失败常被模型自己重试修好，
 * 按「轮内出现任何错误就算失败」判定会大面积误报，折叠头上挂个「处理失败」反而误导。
 */
internal fun turnOutcomeOf(messages: List<AgentUIMessage>, cancelled: Boolean = false): TurnOutcome = when {
    cancelled -> TurnOutcome.CANCELLED
    messages.lastOrNull { it.role == MessageRole.ASSISTANT }?.error != null -> TurnOutcome.FAILED
    else -> TurnOutcome.DONE
}

/**
 * 消息列表 → LazyColumn item 列表。
 *
 * 三件事：**整轮任务折叠**、长文拆块、**连续工具调用分组**。
 *
 * 先按「用户消息 → 下一个用户消息之前」切成轮（见 [splitChatTurns]）：每轮依次产出「用户消息 →
 * 轮头（携带过程项，仅当该轮有过程或正在运行）→ 常显项与结果」。过程项挂在轮头 item 内，再由
 * [flattenTurnProcesses] 无条件平铺进主列表；只有带附件的工具常显（见 [isPersistentInTurn]），
 * 压缩卡片与后台通知随过程折叠。
 * 结果 = 轮内最后一条有可见正文的普通助手消息（其思考抽为过程项）。
 *
 * 轮首之前剩下的散消息同样按「一轮过程」处理：消息按条数截断加载，窗口边界常切在某一轮中间，
 * 这一段缺的是轮首用户消息而不是折叠头——原样常显会在历史最前面摊开一整轮过程。它们补一个不带
 * 耗时的折叠头（key 见 [leadingHeadKey]），默认收起；窗口里一个轮首都找不到时块尾会随工具输出移动，
 * 改用 [leadingHeadSessionKey] 作折叠 key。
 *
 * 轮头展开态：没手动记录时「末轮且 agent 忙」默认展开、其余默认收起（[activeTurnKey]）；
 * 一旦用户在 [turnOverrides] 里点过，就以其选择为准，任务完成自动收起不会覆盖它。
 *
 * [turnKeys] 是上层（ViewModel 的 `turnMessageKeys`）记下的「消息 id → 轮 key」：分页把轮首补进来
 * 之前，这一截过程先挂在块尾生成的 `turn:head:<块尾 id>` 下，等轮首到齐后沿用旧 key，用户已经点开的
 * 整轮折叠与 LazyColumn item key 才不随窗口移动而丢。
 *
 * 身份行只挂每轮第一条有可见正文的助手消息；「一轮」由 [splitChatTurns] 直接给出，
 * 不再需要单独追踪运行态。
 *
 * 工具调用分组仍**默认收起**（手动选择见 [groupOverrides]；用户正翻看历史时新成形的组暂不折，
 * 见 [ToolFoldHoldBack] 与 [holdBackGroupKeys]）。
 */
internal fun buildChatItems(
    messages: List<AgentUIMessage>,
    groupOverrides: Map<String, Boolean>,
    turnOverrides: Map<String, Boolean> = emptyMap(),
    activeTurnKey: String? = null,
    sessionId: String? = null,
    turnKeys: Map<String, String> = emptyMap(),
    cancelledTurnKey: String? = null,
    holdBackGroupKeys: Set<String> = emptySet(),
): List<ChatRenderItem> {
    val items = ArrayList<ChatRenderItem>(messages.size)
    val (leading, turns) = splitChatTurns(messages)
    if (leading.isNotEmpty()) {
        val headKey = turnKeys[leading.last().id] ?: if (turns.isEmpty() && sessionId != null) {
            leadingHeadSessionKey(sessionId)
        } else {
            leadingHeadKey(leading.last())
        }
        // 轮首用户消息被消息窗口挤出后，这一轮只剩 leading 尾巴；agent 忙时它仍是正在跑的那一轮，
        // 要像正常轮一样标执行中并默认展开，否则运行中的整轮会被折叠头当成已完成收起。
        val running = headKey == activeTurnKey
        // 这一截通常结尾就是上一轮的最终回复（窗口从某一轮中间切开）：它照旧常显，
        // 只有它的思考与更早的过程步骤折进折叠头，与完整轮次的呈现一致。
        val resultId = if (running) null else leading.last().takeIf { it.isResultCandidate() }?.id
        // 身份行不在这里补：这一截的轮首助手消息已被窗口切掉，给它挂身份行等于把身份行挂到轮中间。
        val process = buildTurnProcessItems(leading, resultId, groupOverrides, holdBackGroupKeys, soulHeaderId = null)
        if (process.isNotEmpty()) {
            items += ChatRenderItem(
                message = leading.last(),
                key = "$headKey#header",
                contentType = TURN_HEADER_CONTENT_TYPE,
                turnHeader = TurnHeaderState(
                    key = headKey,
                    endMessageId = null,
                    running = running,
                    expanded = turnOverrides[headKey] ?: running,
                ),
                turnProcess = process,
            )
        }
        items += buildTurnPersistentItems(leading, resultId, soulHeaderId = null)
    }
    for (turn in turns) {
        items += messageRenderItems(turn.userMessage, showSoulHeader = true)
        val endAssistant = turn.messages.lastOrNull {
            it.role == MessageRole.ASSISTANT && !it.isSystemCardInTurn()
        }
        // 「是否正在跑」按规范 key 判定：key 可能被沿用成块尾生成的旧 key，不能拿它比 activeTurnKey。
        val running = turn.key == activeTurnKey
        // 轮 key 优先沿用旧记录：轮首用户消息刚被分页补进来时，这一轮的消息早已挂在块尾的
        // `turn:head:<块尾 id>` 下，就在同一帧里直接沿用它，不等 ViewModel 回头写入映射。
        val key = turnKeys[turn.userMessage.id]
            ?: turn.messages.firstNotNullOfOrNull { turnKeys[it.id] }
            ?: turn.key
        val resultId = if (running) null else turn.messages.lastOrNull { it.isResultCandidate() }?.id
        val soulHeaderId = turn.messages.firstOrNull {
            it.role == MessageRole.ASSISTANT && !it.isSystemCardInTurn() && it.content.hasVisibleContent()
        }?.id
        // 过程项挂在轮头 item 里一起展开（保证展开动画是整体高度变化）；常显项与结果另作独立 item。
        val process = buildTurnProcessItems(turn.messages, resultId, groupOverrides, holdBackGroupKeys, soulHeaderId)
        val expanded = turnOverrides[key] ?: running
        if (process.isNotEmpty() || running) {
            items += ChatRenderItem(
                message = turn.userMessage,
                key = "$key#header",
                contentType = TURN_HEADER_CONTENT_TYPE,
                turnHeader = TurnHeaderState(
                    key = key,
                    endMessageId = endAssistant?.id,
                    running = running,
                    expanded = expanded,
                ),
                turnProcess = process,
                turnOutcome = turnOutcomeOf(turn.messages, cancelled = key == cancelledTurnKey),
            )
        }
        items += buildTurnPersistentItems(turn.messages, resultId, soulHeaderId)
    }
    return items
}

/** 一轮任务：轮首用户消息 + 其后的全部消息（助手 / 工具 / 压缩卡片等）。 */
internal class ChatTurn(
    val key: String,
    val userMessage: AgentUIMessage,
    val messages: List<AgentUIMessage>,
)

/** 该消息是否可作为轮起点（后台通知/压缩锚点虽可能是 USER 角色，但不是用户输入，见 [splitChatTurns]）。 */
internal fun AgentUIMessage.isTurnHead(): Boolean =
    role == MessageRole.USER && !isBackgroundNotification && !isCompactionMarker

/**
 * 按「用户消息」切成轮。返回 (轮首之前的散消息, 轮列表)。
 *
 * 后台通知虽可能是 USER 角色，但它是系统注入的提示条而非用户输入，不作为轮起点（归入当前轮内容）。
 * 压缩锚点同为 USER 角色（见 ContextCompactor），但它不渲染、只是个定位标记，当轮首会让那一轮
 * 失去可见的用户消息，同时把摘要卡片从轮末挑到轮头下方——也归入当前轮内容。
 */
internal fun splitChatTurns(messages: List<AgentUIMessage>): Pair<List<AgentUIMessage>, List<ChatTurn>> {
    val leading = ArrayList<AgentUIMessage>()
    val turns = ArrayList<ChatTurn>()
    var user: AgentUIMessage? = null
    var body: MutableList<AgentUIMessage>? = null
    for (message in messages) {
        if (message.isTurnHead()) {
            user?.let { turns += ChatTurn(turnKeyOf(it.id), it, body?.toList().orEmpty()) }
            user = message
            body = ArrayList()
        } else {
            if (body == null) leading += message else body.add(message)
        }
    }
    user?.let { turns += ChatTurn(turnKeyOf(it.id), it, body?.toList().orEmpty()) }
    return leading to turns
}

/**
 * 轮内「过程」项（保持原序）：思考、连续工具调用分组、中间助手正文、压缩卡片与后台通知。挂在轮头 item 内一起展开。
 *
 * 结果消息的思考归过程（抽为一个 [REASONING_CONTENT_TYPE] 项）；带附件工具常显、不进过程，
 * 由 [buildTurnPersistentItems] 单独产出。
 */
private fun buildTurnProcessItems(
    messages: List<AgentUIMessage>,
    resultId: String?,
    groupOverrides: Map<String, Boolean>,
    holdBackGroupKeys: Set<String>,
    soulHeaderId: String?,
): List<ChatRenderItem> {
    val out = ArrayList<ChatRenderItem>(messages.size)
    // 已出结果的那一段工具调用才折成组；仍在跑的工具自己当顶层项，见下方分段逻辑。
    // 入参是 subList 视图，落进 ChatRenderItem 前必须复制：渲染项会跨重组存活，
    // 留着视图等于把它绑在调用方那个列表上。
    fun emitToolRun(run: List<AgentUIMessage>) {
        if (run.isEmpty()) return
        if (run.size == 1) {
            out += messageRenderItems(run.first())
            return
        }
        // 只有一条工具时不折成「1 次工具调用」，直接当普通工具行显示。
        val members = run.toList()
        val key = toolGroupKey(members.first())
        out += ChatRenderItem(
            message = members.first(),
            key = key,
            contentType = TOOL_GROUP_CONTENT_TYPE,
            toolGroup = members,
            // 手动选择 > 暂缓折叠 > 默认收起（见 [ToolFoldHoldBack]）。
            groupExpanded = groupOverrides[key] ?: (key in holdBackGroupKeys),
        )
    }
    var i = 0
    while (i < messages.size) {
        val message = messages[i]
        if (message.isGroupableTool()) {
            var j = i
            while (j < messages.size && messages[j].isGroupableTool()) j++
            val members = messages.subList(i, j).toList()
            // 仍在跑（含等用户决策）的工具不折进组：长任务里用户得能一直看到「当前那一步
            // 在干什么」，折起来就只剩折叠行的脉冲。它自己成项，组只装已经出结果的部分。
            var runStart = 0
            members.forEachIndexed { index, member ->
                if (member.isToolRunning(null)) {
                    emitToolRun(members.subList(runStart, index))
                    out += messageRenderItems(member)
                    runStart = index + 1
                }
            }
            emitToolRun(members.subList(runStart, members.size))
            i = j
            continue
        }
        when {
            message.isPersistentInTurn() -> Unit
            message.id == resultId -> {
                if (!message.reasoning.isNullOrEmpty()) {
                    out += ChatRenderItem(
                        message = message,
                        key = "${message.id}#reasoning",
                        contentType = REASONING_CONTENT_TYPE,
                    )
                }
            }
            else -> out += messageRenderItems(message, message.id == soulHeaderId)
        }
        i++
    }
    return out
}

/** 轮内「常显」项（保持原序）：结果正文（拆块，不重复渲染思考）与带附件的工具行。 */
private fun buildTurnPersistentItems(
    messages: List<AgentUIMessage>,
    resultId: String?,
    soulHeaderId: String?,
): List<ChatRenderItem> {
    val out = ArrayList<ChatRenderItem>()
    for (message in messages) {
        if (message.id == resultId) {
            messageRenderItems(message, message.id == soulHeaderId)
                .forEach { out += it.copy(reasoningVisible = false) }
        } else if (message.isPersistentInTurn()) {
            out += messageRenderItems(message)
        }
    }
    return out
}

/**
 * 目标消息在顶层 item 列表里的下标；找不到返回 -1。
 *
 * 不能只比 `message.id == 目标`：超长正文被拆成 `${id}#chunk$idx` 多条 item，键前缀才是消息 id。
 * 过程项在 [flattenTurnProcesses] 之后也是顶层 item（`message.id` 不变），收起的整轮则不产出子项，
 * 这种情形返回 -1，由调用方先把那一轮展开再重试。
 */
internal fun findChatMessageIndex(items: List<ChatRenderItem>, messageId: String): Int =
    items.indexOfFirst { it.message.id == messageId || it.key.startsWith("$messageId#") }

/** 运行中的耗时刷新间隔（ms）：折叠头上逐秒走表，半秒一更足够看不出跳动。 */
private const val TURN_ELAPSED_TICK_MS = 500L

/** 圆悬浮按钮直径（dp）：回底 / 回上一条用户消息两个按钮共用（面板堆叠偏移也读它）。 */
internal const val SCROLL_BUTTON_SIZE_DP = 34

/**
 * 真实手指拖动聊天列表时收起输入法并释放焦点：拖的是历史，不是在打字。
 *
 * 靠 [DragInteraction] 而不是滚动位置判断——程序化滚动（贴底跟随、回底按钮、定位消息）
 * 不产生拖拽交互，不会被误判成用户操作而把键盘收掉。
 */
@Composable
internal fun HideKeyboardOnListDrag(
    listState: LazyListState,
    keyboardController: SoftwareKeyboardController?,
    focusManager: FocusManager
) {
    LaunchedEffect(listState) {
        listState.interactionSource.interactions.collect { interaction ->
            if (interaction is DragInteraction.Start) {
                keyboardController?.hide()
                focusManager.clearFocus()
            }
        }
    }
}

/**
 * 整轮任务折叠头：一行「状态 + 耗时 + 折叠箭头」，点一下展开/收起整轮过程（见 [flattenTurnProcesses]）。
 *
 * 运行中不可折叠（不显示箭头、点击无响应）：这一轮正在跑，过程项正是用户此刻该看的东西，
 * 收起只会让人以为任务卡住。此时文案跟当前动作走（[liveLabel]，如「正在读取文件」），
 * 右侧耗时由计时器逐秒累加，不必等收工。
 * 收工后按 [outcome] 分三种收尾文案，右侧显示本轮总耗时（[durationMs]，与轮末气泡同一笔账）。
 */
@Composable
internal fun TurnHeaderRow(
    running: Boolean,
    /** 轮首用户消息的时间戳：运行中据此逐秒计时，收工后不再读它。 */
    startMs: Long,
    durationMs: Long?,
    outcome: TurnOutcome,
    liveLabel: String?,
    expanded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // 只有运行中那一条轮头挂计时器（每轮仅一条，且收工即取消），不构成常驻开销。
    var nowMs by remember(startMs) { mutableStateOf(startMs) }
    LaunchedEffect(running, startMs) {
        if (!running) return@LaunchedEffect
        nowMs = System.currentTimeMillis()
        while (true) {
            delay(TURN_ELAPSED_TICK_MS)
            nowMs = System.currentTimeMillis()
        }
    }
    // 拿不到耗时（窗口截断的半轮、消息缺时间戳）时干脆不占位，不编一个「1s」出来。
    val elapsedText = when {
        running -> formatTaskDuration((nowMs - startMs).coerceAtLeast(0))
        durationMs != null -> formatTaskDuration(durationMs)
        else -> null
    }
    val statusText = when {
        running -> liveLabel ?: stringResource(R.string.chat_turn_running)
        outcome == TurnOutcome.FAILED -> stringResource(R.string.chat_turn_failed)
        outcome == TurnOutcome.CANCELLED -> stringResource(R.string.chat_turn_cancelled)
        else -> stringResource(R.string.chat_turn_completed_plain)
    }
    val statusColor = when {
        running -> MaterialTheme.colorScheme.onSurfaceVariant
        outcome == TurnOutcome.FAILED -> MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = ChatStyle.toolRowMinHeight)
            .clip(RoundedCornerShape(ChatStyle.panelCorner))
            .clickable(
                enabled = !running,
                onClickLabel = stringResource(
                    if (expanded) R.string.common_collapse_action else R.string.common_expand
                ),
                onClick = onToggle
            ),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = statusText,
            color = statusColor,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        if (elapsedText != null) {
            Spacer(Modifier.width(Spacing.xs))
            Text(
                text = elapsedText,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                style = MaterialTheme.typography.labelSmall,
                maxLines = 1
            )
        }
        if (!running) {
            Spacer(Modifier.width(Spacing.xs))
            ExpandableChevronIcon(
                expanded = expanded,
                style = ChevronRotationStyle.RIGHT_DOWN,
                contentDescription = stringResource(
                    if (expanded) R.string.common_collapse_action else R.string.common_expand
                ),
                tint = Brand.IconGray,
                size = 18.dp
            )
        }
    }
}

/** 滚动到底部按钮：圆形，悬浮在输入框右上角，不在底部时显示。 */
@Composable
internal fun ScrollToBottomButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    CircleScrollButton(
        onClick = onClick,
        icon = FeatherIcons.ArrowDown,
        contentDescription = stringResource(R.string.common_scroll_to_bottom),
        modifier = modifier
    )
}

/** 回上一条用户消息按钮：圆形，与 [ScrollToBottomButton] 同款，堆在它上方。 */
@Composable
internal fun ScrollToPrevUserButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    CircleScrollButton(
        onClick = onClick,
        icon = FeatherIcons.ArrowUp,
        contentDescription = stringResource(R.string.common_scroll_to_prev_user),
        modifier = modifier
    )
}

@Composable
private fun CircleScrollButton(
    onClick: () -> Unit,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String,
    modifier: Modifier = Modifier
) {
    Surface(
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        shadowElevation = 6.dp,
        modifier = modifier
            .size(SCROLL_BUTTON_SIZE_DP.dp)
            .clickable(onClick = onClick)
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                tint = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.size(20.dp)
            )
        }
    }
}

/** 消息条数超过此值后，渲染项列表改在后台线程重建。 */
private const val ASYNC_CHAT_ITEMS_THRESHOLD = 120

private class AsyncChatItems(val sessionId: String?, val key: Any, val items: List<ChatRenderItem>)

/**
 * 构建 LazyColumn 的渲染项。
 *
 * 长会话里重建整张列表要遍历全部消息（拆轮、分组、拆块），在主线程上做会卡住每次落库与
 * 补载历史。超过阈值后改在后台算，算完前继续显示上一版（LazyColumn 与它的条数一直自洽）；
 * 切换会话后的首版仍同步算，避免短暂显示上一个会话的内容。
 */
@Composable
internal fun rememberChatRenderItems(
    messages: List<AgentUIMessage>,
    groupOverrides: Map<String, Boolean>,
    turnOverrides: Map<String, Boolean>,
    activeTurnKey: String?,
    cancelledTurnKey: String?,
    sessionId: String?,
    turnKeys: Map<String, String>,
    holdBackGroupKeys: Set<String> = emptySet(),
): List<ChatRenderItem> {
    val key = remember(
        messages, groupOverrides, turnOverrides, activeTurnKey, cancelledTurnKey, sessionId, turnKeys,
        holdBackGroupKeys,
    ) { Any() }
    // 同一个 id 出现两条（重试、占位与最终行合并的交界处）会让下面的渲染项 key 重复，
    // LazyColumn 直接抛异常整页崩掉。保留靠后的那条：它才是结果行。
    val uniqueMessages = remember(messages) {
        val seen = HashSet<String>(messages.size)
        val out = ArrayList<AgentUIMessage>(messages.size)
        for (message in messages.asReversed()) {
            if (seen.add(message.id)) out += message
        }
        out.asReversed()
    }
    val build = {
        dedupeChatItemKeys(groupSubAgentCards(keepSubAgentCardsVisible(flattenTurnProcesses(buildChatItems(
            messages = uniqueMessages,
            groupOverrides = groupOverrides,
            turnOverrides = turnOverrides,
            activeTurnKey = activeTurnKey,
            sessionId = sessionId,
            turnKeys = turnKeys,
            cancelledTurnKey = cancelledTurnKey,
            holdBackGroupKeys = holdBackGroupKeys,
        )), messages)))
    }
    val useAsync = messages.size > ASYNC_CHAT_ITEMS_THRESHOLD
    var asyncItems by remember { mutableStateOf<AsyncChatItems?>(null) }
    val ready = asyncItems?.takeIf { useAsync && it.sessionId == sessionId }
    // 同会话有上一版就先用它顶着（最多滞后一次后台重建）；只有跨会话的首版没有可比的一版，
    // 才在主线程当场算——否则会把上一个会话的消息短暂显示出来。
    val syncItems = if (ready == null) remember(key) { build() } else null
    LaunchedEffect(key, useAsync) {
        if (!useAsync) return@LaunchedEffect
        if (asyncItems?.key === key) return@LaunchedEffect
        // 组合期已经算过同一份输入：直接登记，不再让后台重算一遍（长会话下那是整张表的重复遍历）
        val built = syncItems ?: withContext(Dispatchers.Default) { build() }
        asyncItems = AsyncChatItems(sessionId, key, built)
    }
    return ready?.items ?: syncItems.orEmpty()
}

/**
 * 记住最后一个非空值，供 [androidx.compose.animation.AnimatedVisibility] 的退出动画继续渲染旧内容。
 *
 * 用普通对象而不是 [androidx.compose.runtime.MutableState] 持有：这里只需要跨重组留住上一个值，
 * 不需要它自己触发重组（源值变化本身就会重组读取点），进快照系统反而会多引发一次无效重组。
 */
@Composable
internal fun <T : Any> rememberLastNonNull(value: T?): T? {
    val holder = remember { LastNonNullHolder<T>() }
    if (value != null) holder.value = value
    return holder.value
}

private class LastNonNullHolder<T : Any>(var value: T? = null)

/** 只有接在原尾项之后的新增消息才入场。同毫秒补入的历史不能仅靠时间戳区分。 */
internal class MessageEntryScheduler {
    private var initialized = false
    private var tailId: String? = null
    private val seen = mutableSetOf<String>()
    private var maxSeenTimestamp = Long.MIN_VALUE

    fun schedule(messages: List<AgentUIMessage>, staggerMs: Int, maxDelayMs: Int): Map<String, Long> {
        val anchor = tailId?.let { id -> messages.indexOfLast { it.id == id }.takeIf { it >= 0 } }
        val firstNew = when {
            !initialized -> messages.size
            tailId == null -> 0
            anchor != null -> anchor + 1
            else -> messages.size
        }
        initialized = true
        tailId = messages.lastOrNull()?.id
        val delays = mutableMapOf<String, Long>()
        var toolDelay = 0L
        messages.forEachIndexed { index, message ->
            val appended = seen.add(message.id) && index >= firstNew && message.timestamp >= maxSeenTimestamp
            maxSeenTimestamp = maxOf(maxSeenTimestamp, message.timestamp)
            if (!appended || message.isBackgroundNotification || message.isCompactionMarker ||
                message.isContextSummary || message.isCompactionFailure || message.isSamplingLoopStop
            ) return@forEachIndexed
            if (message.role == MessageRole.TOOL) {
                delays[message.id] = toolDelay
                toolDelay = (toolDelay + staggerMs).coerceAtMost(maxDelayMs.toLong())
            } else {
                delays[message.id] = 0L
                toolDelay = 0L
            }
        }
        return delays
    }
}
