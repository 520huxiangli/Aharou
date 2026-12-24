package com.aharou.feature.agent.presentation

import androidx.compose.runtime.Immutable
import com.aharou.feature.agent.domain.model.AgentImage
import com.aharou.feature.agent.domain.provider.RetryErrorInfo
import com.aharou.feature.agent.presentation.component.ChatRenderItem
import com.aharou.feature.workspace.domain.FileEntry
import com.aharou.feature.workspace.domain.WorkspaceSearchHit
import kotlinx.serialization.Serializable

/**
 * 侧边栏文件树的根节点：工作区根与当前容器根各一个。
 * 根节点不可重命名/删除，只能在其下新建。
 */
@Immutable
sealed interface FileTreeRoot {
    /** 根节点显示名。 */
    val label: String

    /** 工作区根：显示名固定为 `workspace`，对应容器路径 `~/workspace`。 */
    data object Workspace : FileTreeRoot {
        override val label: String = "workspace"
    }

    /**
     * 当前容器根，对应容器内 `/`。
     * 图标与「容器与镜像」列表一致：[osId] 识别到系统时用该系统 logo，
     * 未识别时 [remote] 为真用服务器图标、为假用硬盘图标。
     */
    data class Container(
        override val label: String,
        val osId: String?,
        val remote: Boolean
    ) : FileTreeRoot
}

/**
 * 侧边栏文件树的一个可见节点（已按展开状态扁平化，携带 [depth] 供 UI 缩进）。
 * 从工作区根与当前容器根就地展开：只有 [FileBrowseState.Success] 里出现的节点才是当前可见的。
 */
@Immutable
data class FileTreeNode(
    val entry: FileEntry,
    /** 容器绝对路径（如 `~/workspace/app/src`、`/etc/apk`）；根节点为其根路径（`~/workspace`、`/`）。 */
    val path: String,
    /** 缩进层级：根为 0，其直接子项为 1，依此类推。 */
    val depth: Int,
    /** 根节点信息；非根节点为 null。 */
    val root: FileTreeRoot? = null,
    /** 目录是否已展开；非目录恒为 false。 */
    val isExpanded: Boolean,
    /** 展开该目录时读取子项失败（如权限不足）；工作区根读取失败走 [FileBrowseState.Error]。 */
    val hasError: Boolean = false,
    /** 被工作区根 .gitignore 命中：UI 以橙色弱化显示（类 VSCode）。 */
    val ignored: Boolean = false
)

/** 文件树一行的显示名：根节点用根标签（工作区根 `workspace` / 当前容器名），其余用条目名。 */
val FileTreeNode.displayName: String get() = root?.label ?: entry.name

/** 文件浏览剪切板：一次只能持有一项，复制或剪切后待粘贴。 */
@Immutable
data class BrowseClipboard(
    /** 源条目所在目录路径。 */
    val sourcePath: String,
    /** 源条目显示名（UI 提示用）。 */
    val sourceName: String,
    /** 是否剪切（粘贴成功后删除源）。 */
    val isCut: Boolean
)

/** 单轮工作流的最终结果状态（供 [AgentUIState.Result] 使用）。 */
enum class WorkflowStatus {
    SUCCESS, PARTIAL_SUCCESS, FAILED, CANCELLED
}

sealed class AgentUIState {
    object Idle : AgentUIState()
    object Loading : AgentUIState()
    object Streaming : AgentUIState()
    data class Result(val status: WorkflowStatus) : AgentUIState()
    data class Error(val message: String) : AgentUIState()
}

/** 侧边栏「文件」Tab 的文件树读取状态。远程模式走 SFTP/exec，读取可能失败或较慢，故区分三态。 */
sealed interface FileBrowseState {
    data object Loading : FileBrowseState
    data class Success(val nodes: List<FileTreeNode>) : FileBrowseState
    data class Error(val detail: String?) : FileBrowseState
}

/** 一条聊天记录搜索命中：会话标题 + 消息片段，供侧边栏结果行展示。 */
@Immutable
data class ChatSearchHit(
    val sessionId: String,
    val sessionTitle: String,
    val messageId: String,
    /** 命中词为中心的正文片段（已折叠换行空白，两端按需加省略号）。 */
    val snippet: String,
    val timestamp: Long
)

/** 侧边栏聊天记录搜索状态：当前关键词与命中的扁平结果（按时间倒序）。 */
@Immutable
data class ChatSearchState(
    val query: String = "",
    val loading: Boolean = false,
    val hits: List<ChatSearchHit> = emptyList()
)

/**
 * 侧边栏「文件」Tab 的工作区搜索状态。
 * [hits] 里文件名命中在前、内容命中在后（引擎序），UI 按文件分组展示。
 */
@Immutable
data class FileSearchState(
    val query: String = "",
    val loading: Boolean = false,
    val hits: List<WorkspaceSearchHit> = emptyList(),
    /** 命中数或候选文件数触到上限，结果不完整。 */
    val truncated: Boolean = false,
    val workspacePath: String = ""
)

/**
 * 单次 LLM 请求完成事件（含当次消耗的 Token）。
 */
@Immutable
data class LlmCallEvent(
    val sessionId: String,
    val inputTokens: Int,
    val outputTokens: Int,
    val cachedTokens: Int = 0,
    val timestamp: Long = System.currentTimeMillis()
)

/**
 * 网络请求重试状态（仅用于 UI 实时展示「正在重试 (N/M)...」提示）。
 * [error] 为触发重试的错误摘要，UI 据此展示具体原因（如 429/500/网络断开）。
 * 与 [AgentUIState] 解耦：重试是 Streaming 的子状态，不改变顶层 agent 状态机。
 */
@Immutable
data class RetryState(val attempt: Int, val maxRetries: Int, val error: RetryErrorInfo? = null)

/**
 * 供应商并发排队状态（仅用于 UI 实时展示「前方还有 N 个请求」）。
 * [requestsAhead] 是排队那一刻前方的请求数；取得名额或本轮结束时清除。
 */
@Immutable
data class RequestQueueState(val requestsAhead: Int)

/**
 * 多 Key 自动切换状态（仅用于 UI 实时展示「已切换到第 N/M 个 Key」提示）。
 * 只在切换后重发前短暂存在，重新出内容或本轮结束即清除。
 */
@Immutable
data class KeySwitchState(val newIndex: Int, val total: Int)

/**
 * 跨供应商回退的提示（仅用于 UI 展示，不落库）。
 *
 * [reverted] 为真表示备用供应商没接上、已撤销覆盖回到 [toName]，[failure] 是备用的失败原因；
 * 为假表示已从 [fromName] 切到备用 [toName]。
 */
@Immutable
data class ProviderFallbackNotice(
    val fromName: String,
    val toName: String,
    val reverted: Boolean,
    val failure: String? = null,
)

@Immutable
data class AgentUIMessage(
    val id: String,
    val role: MessageRole,
    val content: String,
    val timestamp: Long = System.currentTimeMillis(),
    val attachments: List<AgentAttachment> = emptyList(),
    // 仅 TOOL 消息：渲染用，不参与上下文回放。
    val toolName: String? = null,
    // 仅 TOOL 消息：本次调用传入的参数（JSON 文本），渲染「执行的指令」用。
    val toolArgs: String? = null,
    val isError: Boolean = false,
    // 仅 ASSISTANT 消息：本轮模型的思考过程，渲染为可折叠「思考过程」气泡；无则为 null。
    val reasoning: String? = null,
    // 上下文压缩内部锚点：不显示用户气泡，渲染为压缩分隔线。
    val isCompactionMarker: Boolean = false,
    // 上下文压缩生成的摘要消息：渲染为可展开的压缩摘要卡片，颜色与工具调用区分。
    val isContextSummary: Boolean = false,
    // 上下文压缩失败记录（TOOL 消息）：渲染为可展开的失败卡片，展示失败原因。
    val isCompactionFailure: Boolean = false,
    // 采样循环中止记录（TOOL 消息）：模型反复输出同一段内容导致回复被截断，渲染为一行提示。
    val isSamplingLoopStop: Boolean = false,
    // 后台任务完成通知：参与模型上下文但不显示为普通用户气泡，渲染为轻量提示条。
    val isBackgroundNotification: Boolean = false,
    val inputTokens: Int = 0,
    val outputTokens: Int = 0,
    // 仅 ASSISTANT 消息：本次调用输入中命中服务端缓存的 token 数，气泡下方据此算缓存命中率。
    val cachedInputTokens: Int = 0,
    // 仅 ASSISTANT 消息：本条回答失败时的错误文本，重载后据此恢复错误横幅与重试入口。
    val error: String? = null,
    // 消息变体：「重新生成」产生的同组多版本；variantCount 为版本总数（1 表示无变体），
    // variantIndex 为当前展示版本在组内的序号（0 起）。
    val variantGroupId: String? = null,
    val variantIndex: Int = 0,
    val variantCount: Int = 1
)

@Immutable
@Serializable
data class AgentAttachment(
    val fileName: String,
    val containerPath: String,
    val localPath: String,
    val mimeType: String,
    val sizeBytes: Long,
    val isImage: Boolean
)

/**
 * 目录附件的类型标记。目录不再打包上传，附件只携带路径，内容由 AI 自行遍历；
 * 提示词拼装与 UI 图标都靠这个值识别目录。
 */
const val DIRECTORY_MIME_TYPE = "inode/directory"

enum class MessageRole {
    USER, ASSISTANT, TOOL
}

/**
 * 后台任务完成通知的固定前缀。既是
 * [com.aharou.feature.agent.domain.notification.AgentNotificationFormatter] 生成通知消息时的起首文本，
 * 也是 UI 层识别此类消息（不渲染为普通用户气泡）的依据。改这里需同步两边。
 */
const val BACKGROUND_NOTIFICATION_PREFIX = "[系统通知 - 非用户输入]"

/**
 * 上下文压缩失败记录的 TOOL 消息 toolName。既是落库时的标记，也是 UI 识别失败卡片的依据；
 * 该消息无配对 toolCallId，[MessagePersistenceUseCase.buildHistory] 回放时会自动丢弃，不进入模型上下文。
 */
const val COMPACTION_FAILURE_TOOL_NAME = "上下文压缩"

/**
 * 采样循环中止记录的 TOOL 消息 toolName。与 [COMPACTION_FAILURE_TOOL_NAME] 同构：无配对 toolCallId，
 * [MessagePersistenceUseCase.buildHistory] 回放时自动丢弃，界面上渲染成一行提示。
 */
const val SAMPLING_LOOP_TOOL_NAME = "采样循环中止"

/**
 * 一次会话消息查询的结果快照。
 * - [sessionId]：这批消息所属会话；null 表示当前还没有解析出会话（冷启动中）。
 * - [messages]：已过滤、可直接渲染的消息列表。
 * - [loaded]：是否已经从数据库读到该会话的数据，用以区分「加载中」与「空会话」。
 */
@Immutable
data class ChatMessagesState(
    val sessionId: String?,
    val messages: List<AgentUIMessage>,
    val loaded: Boolean,
    val hasMore: Boolean = false,
    val isLoadingMore: Boolean = false,
    val limit: Int = 0,
    val hasNewer: Boolean = false,
    val windowAnchorId: String? = null,
    /** 只在移动窗口时变化，流式追加和本页重读保留原值。 */
    val windowId: Long = 0L,
    /** 本窗口数据库原始行边界的游标；界面变体重排不能拿来当作翻页位置。 */
    val olderRowTime: Long? = null,
    val olderRowId: String? = null,
    val newerRowTime: Long? = null,
    val newerRowId: String? = null,
)

/**
 * 「不出墨」的码点：虽非空白、也不属格式(Cf)/控制(Cc)，却渲染为零宽或纯空白。
 * 关键是 Hangul filler 一族——它们的 Unicode 类别是 Lo(其他字母)，所以**任何按类别判定的
 * 方案都抓不到**，必须显式列举。这是上一版「只过滤 Cf/Cc」修复失效的真正原因：部分模型在
 * 纯工具调用轮次吐出 U+3164 等填充字符，每调一次工具就漏出一个空气泡。
 */
internal val BLANK_GLYPH_CODE_POINTS: Set<Char> = setOf(
    0x115F, 0x1160, 0x3164, 0xFFA0, // Hangul filler（Lo，零宽，按类别抓不到）
    0x2800,                         // Braille pattern blank（So，纯空点）
    0x034F,                         // 组合用字位连接符 CGJ
    0x17B4, 0x17B5,                 // Khmer 固有元音（零宽）
    0x2060, 0xFEFF,                 // 词连接符 / BOM（Cf，冗余兜底）
    0x200B, 0x200C, 0x200D,         // 零宽空格 / ZWNJ / ZWJ（Cf，冗余兜底）
).mapTo(HashSet()) { it.toChar() }

/**
 * 文本是否含「可见(出墨)」内容。判定 = 至少有一个字符既非空白、又不属不可见类别(Cf/Cc/代理)、
 * 也不在 [BLANK_GLYPH_CODE_POINTS] 黑名单内。比 [CharSequence.isBlank] 严格得多：
 * 后者只把 whitespace 当空，会让零宽/填充字符漏出空白气泡。
 * 这是「是否渲染助手气泡」的唯一关门，持久化归一化与各渲染/过滤层共用它，改此一处即全链路生效。
 * 注意：保留代理对(emoji 等)与普通可见字符；零宽连接符 ZWJ 只在「整条文本是否为空」上当空，
 * 不会从展示文本里被剔除，故 emoji 连字序列不受影响。
 */
fun CharSequence.hasVisibleContent(): Boolean {
    var i = 0
    while (i < length) {
        val ch = get(i)
        if (!ch.isWhitespace() && ch.category != CharCategory.FORMAT &&
            ch.category != CharCategory.CONTROL && ch !in BLANK_GLYPH_CODE_POINTS
        ) {
            // 代理区划（emoji 所在补全平面）仅在成对的合法高/低代理时算可见，孤立或残缺代理仍判空
            if (ch.category != CharCategory.SURROGATE) return true
            if (Character.isHighSurrogate(ch) && i + 1 < length && Character.isLowSurrogate(get(i + 1))) return true
        }
        i++
    }
    return false
}

/**
 * 运行中工具的实时累积输出。仅存内存、不落库：用于在该工具消息气泡里实时叠加显示
 * 命令逐行 stdout；命令结束后清空，最终完整结果走正常 persist 落库。
 */
@Immutable
data class RunningToolOutput(val messageId: String, val text: String, val toolName: String = "", val toolArgs: String = "")

@Immutable
data class QueuedRequest(
    val id: String,
    val request: String,
    val modelRequest: String = request,
    val currentFile: String?,
    val selectedCode: String?,
    val projectRoot: String,
    val inputImages: List<AgentImage> = emptyList(),
    val inputAttachments: List<AgentAttachment> = emptyList(),
    val isAutoTrigger: Boolean = false,
    /** 目标续跑轮：不落用户消息（否则每轮都往历史里塞一条伪用户消息）。 */
    val persistUserMessage: Boolean = true
)

/** 工具调用分组头 item 的 contentType。 */
internal const val TOOL_GROUP_CONTENT_TYPE = "tool-group"

/** 整轮折叠头 item 的 contentType。 */
internal const val TURN_HEADER_CONTENT_TYPE = "turn-header"

/** 整轮展开时，被抽为独立过程项的「轮末助手思考」的 contentType。 */
internal const val REASONING_CONTENT_TYPE = "reasoning"

/**
 * 整轮任务折叠头 item 的渲染状态。非空即表示这是一条「执行中 / 已完成」头行。
 *
 * [endMessageId] 是轮末助手消息 id，据此查本轮耗时（口径与耗时计算函数一致）。
 */
@Immutable
internal data class TurnHeaderState(
    val key: String,
    val endMessageId: String?,
    /** 该轮是否仍在执行（末轮且 agent 忙）。 */
    val running: Boolean,
    /** 展开态（已含用户手动覆盖的结果）。 */
    val expanded: Boolean,
)

/**
 * 被窗口截断、找不到轮首的那一截过程（见 buildChatItems）的折叠头 key。
 *
 * 取块尾消息 id 而非块首：窗口继续向前补加载时新消息插在块首，块尾不变、key 保持稳定。
 */
internal fun leadingHeadKey(lastMessage: AgentUIMessage): String = "turn:head:${lastMessage.id}"

/**
 * 窗口里一个轮首都找不到时的折叠 key：块尾会随工具输出移动，不能拿它当 key，只能退回会话 id。
 */
internal fun leadingHeadSessionKey(sessionId: String): String = "turn:head:session:$sessionId"

/** 轮首用户消息 id → 整轮折叠的持久化 key（与 ViewModel.turnExpansionOverrides 同口径）。 */
internal fun turnKeyOf(firstMessageId: String): String = "turn:$firstMessageId"

/**
 * 过程项无条件平铺进主列表：折叠头只留一行，过程子项（思考 / 工具分组 / 中间正文）作为顶层 item
 * 交给 LazyColumn 按可见范围组合。
 *
 * 从前按「过程项超过 8 个才平铺」在两种结构之间切换：追加工具调用跨过阈值那一刻，整轮从「内联展开」
 * 变成「平铺」，item 结构与数量同时变化，LazyColumn 的锚点随之丢失——表现为点开长过程后继续执行工具时
 * 列表自己跳走。改成无条件平铺后结构恒定，追加工具只会在末尾多出 item。
 *
 * 展开态、顺序与层级全部沿用原渲染：[ChatRenderItem.turnProcess] 清空只是拆掉内联那层容器，
 * 子项（含身份行标记、常显项位置）原样落到顶层；分组已展开时成员行也一并平铺，
 * 由 [ChatRenderItem.groupMember] 让 UI 补回缩进。折叠头收起时不产出任何子项。
 */
internal fun flattenTurnProcesses(items: List<ChatRenderItem>): List<ChatRenderItem> = buildList {
    for (item in items) {
        val header = item.turnHeader
        if (header == null) {
            add(item)
            continue
        }
        add(item.copy(turnProcess = emptyList()))
        if (!header.expanded) continue
        for (child in item.turnProcess) {
            add(child)
            val group = child.toolGroup ?: continue
            if (child.groupExpanded) {
                group.forEach { member ->
                    add(
                        ChatRenderItem(
                            message = member,
                            key = member.id,
                            contentType = member.role.name,
                            groupMember = true,
                        )
                    )
                }
            }
        }
    }
}
