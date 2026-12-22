package com.aharou.feature.agent.presentation.component

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.aharou.R
import com.aharou.core.theme.Radius
import com.aharou.feature.agent.presentation.AgentUIMessage
import compose.icons.FeatherIcons
import compose.icons.feathericons.Check
import compose.icons.feathericons.ChevronDown
import compose.icons.feathericons.ChevronUp
import compose.icons.feathericons.X
import kotlinx.coroutines.delay

// ── 小屏幕配色（对齐 原版 的迷你终端缩略图）──
private val MiniScreenBg = Color(0xFF1A1A1E)
private val MiniScreenGreen = Color(0xFF34C759)
private val MiniScreenRed = Color(0xFFFF6666)
private val MiniScreenBorder = Color(0x33808080)
private val MiniStopRed = Color(0xFFE53935)

private val MiniMono = FontFamily(Font(R.font.jetbrains_mono_nl))

/**
 * 「小屏幕」底部浮动工具条（Aharou 移植版，对齐 原版 的 FloatingToolStatusBar）。
 *
 * 结构 = [状态条 38dp] + [迷你终端缩略图 100×65dp 悬在条子上方左侧]：
 *  - 缩略图：`$ 命令` + 最后 12 行输出（实时滚动，等宽绿字）——即"看得见电脑在干什么"；
 *  - 状态条：工具名 + 运行状态 + ‹ n/m › 翻页浏览这一串工具调用 + 运行中可停止；
 *  - 点缩略图 → 打开 Aharou Computer 详情面板（onOpenDetail）。
 */
@Composable
internal fun FloatingToolStatusBar(
    selection: FloatingToolSelection,
    onPin: (AgentUIMessage?) -> Unit,
    liveOutputFor: (String) -> String?,
    onOpenDetail: (String) -> Unit,
    onStop: () -> Unit,
    minimized: Boolean = false,
    onMinimizedChange: ((Boolean) -> Unit)? = null,
    browserPool: com.aharou.feature.browser.BrowserTabPool? = null,
    vdCapture: (suspend (Int) -> android.graphics.Bitmap?)? = null,
    modifier: Modifier = Modifier,
) {
    val toolMessages = selection.pages
    val lastIndex = toolMessages.lastIndex
    val safeIndex = selection.selectedIndex
    val block = toolMessages.getOrNull(safeIndex) ?: return

    val live = liveOutputFor(block.id)
    val isRunning = live != null
    val isError = block.isError

    if (minimized) {
        // 收起态：保留极简胶囊条，一键可重新展开查看实时缩略图与历史翻页。
        Row(
            modifier = modifier
                .shadow(4.dp, RoundedCornerShape(Radius.pill))
                .clip(RoundedCornerShape(Radius.pill))
                .background(MaterialTheme.colorScheme.surface)
                .border(0.5.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(Radius.pill))
                .clickable { onMinimizedChange?.invoke(false) }
                .padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (isRunning) {
                CircularProgressIndicator(
                    modifier = Modifier.size(12.dp),
                    color = MiniScreenGreen,
                    strokeWidth = 1.5.dp,
                )
            } else {
                Icon(
                    if (isError) FeatherIcons.X else FeatherIcons.Check,
                    contentDescription = null,
                    tint = if (isError) MiniScreenRed else MiniScreenGreen,
                    modifier = Modifier.size(12.dp),
                )
            }
            Text(
                text = block.toolName ?: "tool",
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Icon(
                FeatherIcons.ChevronUp,
                contentDescription = stringResource(R.string.common_expand),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(14.dp),
            )
        }
        return
    }

    val thumbnailWidth = 100.dp
    val thumbnailHeight = 65.dp
    val barHeight = 38.dp
    val thumbnailOverhang = thumbnailHeight - barHeight
    val thumbnailInset = 10.dp
    val barStartPadding = thumbnailWidth + thumbnailInset + 8.dp

    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = thumbnailOverhang),
    ) {
        // ── Layer 1：状态条 ──
        Row(
            modifier = Modifier
                .fillMaxWidth()
                // 写死 38dp 会把「工具名 + 状态」两行的下半截切掉（系统大字体下必现），只设下限让它随内容长。
                .heightIn(min = barHeight)
                .align(Alignment.BottomCenter)
                .shadow(8.dp, RoundedCornerShape(Radius.md))
                .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(Radius.md))
                .border(0.5.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(Radius.md))
                .padding(start = barStartPadding, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (isRunning) {
                CircularProgressIndicator(
                    modifier = Modifier.size(15.dp),
                    color = MiniScreenGreen,
                    strokeWidth = 1.5.dp,
                )
            } else {
                Icon(
                    if (isError) FeatherIcons.X else FeatherIcons.Check,
                    contentDescription = null,
                    tint = if (isError) MiniScreenRed else MiniScreenGreen,
                    modifier = Modifier.size(15.dp),
                )
            }
            Spacer(Modifier.width(8.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = block.toolName ?: "tool",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = when {
                        isRunning -> stringResource(R.string.chat_turn_running)
                        isError -> stringResource(R.string.chat_turn_failed)
                        else -> stringResource(R.string.common_done)
                    },
                    fontSize = 10.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }

            // ── 翻页浏览这一串工具调用（热区放大到 36dp 避免误触）──
            if (toolMessages.size > 1) {
                IconButton(
                    onClick = {
                        val next = (safeIndex - 1).coerceAtLeast(0)
                        onPin(selection.pinForPage(next))
                    },
                    enabled = safeIndex > 0,
                    modifier = Modifier.size(36.dp),
                ) {
                    Text(
                        "‹",
                        fontSize = 16.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(
                            alpha = if (safeIndex > 0) 1f else 0.35f
                        )
                    )
                }
                Text(
                    text = "${safeIndex + 1}/${toolMessages.size}",
                    fontSize = 10.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                IconButton(
                    onClick = {
                        val next = (safeIndex + 1).coerceAtMost(lastIndex)
                        onPin(selection.pinForPage(next))
                    },
                    enabled = safeIndex < lastIndex,
                    modifier = Modifier.size(36.dp),
                ) {
                    Text(
                        "›",
                        fontSize = 16.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(
                            alpha = if (safeIndex < lastIndex) 1f else 0.35f
                        )
                    )
                }
            }

            // ── 运行中：停止键 ──
            if (isRunning) {
                IconButton(onClick = onStop, modifier = Modifier.size(36.dp)) {
                    Box(
                        modifier = Modifier
                            .size(12.dp)
                            .clip(RoundedCornerShape(3.dp))
                            .background(MiniStopRed),
                    )
                }
            }

            // ── 最小化 / 收起键 ──
            if (onMinimizedChange != null) {
                IconButton(
                    onClick = { onMinimizedChange(true) },
                    modifier = Modifier.size(36.dp),
                ) {
                    Icon(
                        FeatherIcons.ChevronDown,
                        contentDescription = stringResource(R.string.common_collapse_action),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }

        // ── Layer 2：小屏幕（迷你终端缩略图，悬在左上方）──
        ToolMiniScreenThumbnail(
            message = block,
            live = live,
            browserPool = browserPool,
            vdCapture = vdCapture,
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(start = thumbnailInset),
            onClick = { onOpenDetail(block.id) },
        )
    }
}

/** 迷你终端缩略图正文的字符上限：按行截之外再兜一道，挡住「单行几万字符」的输出。 */
private const val MINI_BODY_MAX_CHARS = 600

/**
 * 缩略图取行的扫描窗口（字符）：先把文本尾巴切到这么长再 lines()，行切分成本就与工具输出总量无关。
 * 窗口要明显大于「12 行」的常见字符量，否则会把本来能显示的短行挤掉；真实显示上限由
 * [MINI_BODY_MAX_CHARS] 再收一道。
 */
private const val MINI_BODY_SCAN_CHARS = 1600

/** 迷你终端小屏幕：`$ 命令` + 输出尾部（最多 12 行，实时滚动）。 */
@Composable
private fun ToolMiniScreenThumbnail(
    message: AgentUIMessage,
    live: String?,
    browserPool: com.aharou.feature.browser.BrowserTabPool? = null,
    vdCapture: (suspend (Int) -> android.graphics.Bitmap?)? = null,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val thumbnailShape = RoundedCornerShape(8.dp)
    val isShell = message.toolName == "Bash" || message.toolName == "terminal"
    val isBrowser = message.toolName == "browser"
    val command = if (isShell) extractComputerShellCommand(message.toolArgs) else null

    val body = remember(message.id, message.content, live) {
        val raw = live ?: message.content
        val text = if (isShell || message.isError) {
            formatComputerOutput(raw, running = false)
        } else {
            raw
        }
        // takeLast(12) 只按「行」截：工具输出常整条只有一行（压缩 JSON / 无换行长串），
        // 那样取到的就是整段几万字符，缩略图的文本排版同样会被拖垮。这里再补一层字符上限。
        // 顺序不能反：先切尾巴再 lines()，否则每次 live 更新都要把整段输出去行切一遍。
        text.takeLast(MINI_BODY_SCAN_CHARS).lines().takeLast(12)
            .joinToString("\n")
            .takeLast(MINI_BODY_MAX_CHARS)
    }

    Box(
        modifier = modifier
            .size(width = 100.dp, height = 65.dp)
            .shadow(10.dp, thumbnailShape)
            .clip(thumbnailShape)
            .background(MiniScreenBg)
            .border(0.5.dp, MiniScreenBorder, thumbnailShape)
            .clickable(onClick = onClick),
    ) {
        if (isBrowser) {
            // [Aharou] 浏览器工具：小屏幕 = 页面实时画面（对齐 原版 的 browser_use 缩略图）
            BrowserMiniScreen(pool = browserPool, running = live != null)
        } else if (message.toolName == "vscreen") {
            // [Aharou] 影子屏：小屏幕 = 虚拟屏实时画面（Agent 离屏操作，用户在这儿围观）
            VdMiniScreen(capture = vdCapture, running = live != null)
        } else {
        Column(modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp)) {
            Text(
                text = if (isShell && !command.isNullOrBlank()) "$ $command" else (message.toolName ?: "tool"),
                fontSize = 7.sp,
                lineHeight = 8.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = MiniMono,
                color = Color.White.copy(alpha = 0.6f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (body.isNotBlank()) {
                Text(
                    text = body,
                    fontSize = 5.5.sp,
                    fontFamily = MiniMono,
                    color = if (message.isError) MiniScreenRed.copy(alpha = 0.9f)
                            else MiniScreenGreen.copy(alpha = 0.85f),
                    maxLines = 12,
                    lineHeight = 6.5.sp,
                )
            }
        }
        }
    }
}

/** 缩略图抓取上限（物理像素）：小屏幕只有 100×65dp，按 300×300 抓帧已覆盖 3x 屏密度。 */
private const val MINI_FRAME_MAX_W = 300
private const val MINI_FRAME_MAX_H = 300

/**
 * 浏览器小屏幕：实时抓浏览器池活动标签的页面画面（每 2s 一帧，
 * 对齐 原版 的 browser_use 缩略图机制）。无画面时显示占位文案。
 */
@Composable
private fun BrowserMiniScreen(
    pool: com.aharou.feature.browser.BrowserTabPool?,
    running: Boolean,
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var frame by remember { mutableStateOf<android.graphics.Bitmap?>(null) }
    LaunchedEffect(pool, running, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            do {
                val active = pool?.activeManager
                if (active != null) {
                    val shot = runCatching {
                        active.captureLiveSnapshot(MINI_FRAME_MAX_W, MINI_FRAME_MAX_H)
                    }.getOrNull()
                    if (shot != null) frame = shot
                }
                if (!running) break
                delay(2000)
            } while (running)
        }
    }
    val bmp = frame
    if (bmp != null) {
        androidx.compose.foundation.Image(
            bitmap = bmp.asImageBitmap(),
            contentDescription = null,
            modifier = Modifier.fillMaxSize(),
            contentScale = androidx.compose.ui.layout.ContentScale.Crop,
        )
    } else {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(
                text = if (running) stringResource(R.string.mini_screen_capture_busy)
                else stringResource(R.string.mini_screen_capture_none),
                fontSize = 7.sp,
                fontFamily = MiniMono,
                color = MiniScreenGreen,
            )
        }
    }
}

/**
 * 影子屏小屏幕：实时抓虚拟屏画面（每 2s 一帧）。
 * Agent 在影子屏里静默操作（不占用户主屏）时，用户从这里围观它的操作页面。
 */
private const val MINI_VD_SAMPLE = 3

@Composable
private fun VdMiniScreen(
    capture: (suspend (Int) -> android.graphics.Bitmap?)?,
    running: Boolean,
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var frame by remember { mutableStateOf<android.graphics.Bitmap?>(null) }
    LaunchedEffect(capture, running, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            do {
                val shot = capture?.let { runCatching { it(MINI_VD_SAMPLE) }.getOrNull() }
                if (shot != null) frame = shot
                if (!running) break
                delay(2000)
            } while (running)
        }
    }
    val bmp = frame
    if (bmp != null) {
        androidx.compose.foundation.Image(
            bitmap = bmp.asImageBitmap(),
            contentDescription = null,
            modifier = Modifier.fillMaxSize(),
            contentScale = androidx.compose.ui.layout.ContentScale.Crop,
        )
    } else {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(
                text = if (running) stringResource(R.string.mini_screen_vd_busy)
                else stringResource(R.string.mini_screen_vd_idle),
                fontSize = 7.sp,
                fontFamily = MiniMono,
                color = MiniScreenGreen,
            )
        }
    }
}
