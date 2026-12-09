package com.aharou.feature.agent.presentation.component

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionContext
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.lifecycle.findViewTreeViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.findViewTreeSavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.aharou.R
import com.aharou.core.theme.AIEditorTheme
import com.aharou.core.theme.Radius
import com.aharou.core.theme.Spacing
import com.aharou.core.theme.semanticColors
import com.aharou.feature.agent.presentation.AgentUIMessage
import com.aharou.feature.agent.presentation.MessageRole
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.min

/**
 * 「分享为图片」：把选中的消息渲染成一张长图，再用系统分享 Intent 发出去。
 *
 * 渲染复用聊天自己的排版——消息正文直接交给 [MarkdownContent]，不做第二套 Markdown 解析；
 * 卡片在屏幕外的一个隐形 ViewGroup（[ShareStage]）里组合与测量，画进一张软件位图后立刻释放，
 * 全程不进窗口画面、不占用户可见区域。
 *
 * 长对话按「最大像素数」截断：一张 ARGB 位图的成本是 4 字节/像素，几十万像素级的整图会直接
 * 撞上 Java 堆上限，所以宁可少画几屏并明确告诉用户，也不冒 OOM 的风险。落盘走 PNG 压缩。
 */
internal object ChatShareImage {

    /** 单张长图的最大像素数（约 32MB 位图）：再大就该分页了，这里只截断并提示。 */
    private const val MAX_PIXELS = 8_000_000

    /** 长图最大高度（px）：Bitmap 纹理上限与内存的双重兜底。 */
    private const val MAX_HEIGHT_PX = 20_000

    private const val SETTLE_STEP_MS = 50L
    private const val MAX_SETTLE_MS = 4_000L

    /**
     * 渲染并分享 [messages] 的长图。必须在主线程调用（组合与测量都在主线程）；
     * 失败只弹一条提示，不抛给调用方——分享失败不该打断聊天。
     */
    suspend fun share(
        context: Context,
        ownerView: View,
        compositionContext: CompositionContext,
        darkTheme: Boolean,
        messages: List<AgentUIMessage>,
    ) {
        val result = runCatching { render(context, ownerView, compositionContext, darkTheme, messages) }
        val rendered = result.getOrNull()
        if (rendered == null) {
            Toast.makeText(context, R.string.chat_share_image_failed, Toast.LENGTH_SHORT).show()
            return
        }
        if (rendered.truncated) {
            Toast.makeText(context, R.string.chat_share_image_truncated, Toast.LENGTH_LONG).show()
        }
        val uri = runCatching {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", rendered.file)
        }.getOrNull()
        if (uri == null) {
            Toast.makeText(context, R.string.chat_share_image_failed, Toast.LENGTH_SHORT).show()
            return
        }
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "image/png"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(send, context.getString(R.string.chat_share_image_chooser))
        if (context !is android.app.Activity) chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(chooser) }
            .onFailure { Toast.makeText(context, R.string.chat_share_image_failed, Toast.LENGTH_SHORT).show() }
    }

    private class Rendered(val file: File, val truncated: Boolean)

    private suspend fun render(
        context: Context,
        ownerView: View,
        compositionContext: CompositionContext,
        darkTheme: Boolean,
        messages: List<AgentUIMessage>,
    ): Rendered {
        val host = ownerView.rootView as? ViewGroup
            ?: error("share host is not a ViewGroup")
        val widthPx = (host.width.takeIf { it > 0 } ?: ownerView.width).takeIf { it > 0 }
            ?: error("share host has no width")
        val stage = ShareStage(host, ownerView)
        val view = ComposeView(context).apply {
            setParentCompositionContext(compositionContext)
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
            setContent {
                AIEditorTheme(darkTheme = darkTheme) { ChatShareCard(messages) }
            }
        }
        return try {
            stage.attach(view, widthPx)
            settle(view)
            val fullHeight = view.height
            if (fullHeight <= 0) error("share content laid out to zero height")
            val maxHeight = min(MAX_HEIGHT_PX, MAX_PIXELS / widthPx)
            val bmp = Bitmap.createBitmap(widthPx, min(fullHeight, maxHeight).coerceAtLeast(1), Bitmap.Config.ARGB_8888)
            try {
                view.draw(Canvas(bmp))
                val file = withContext(Dispatchers.IO) {
                    val dir = File(context.cacheDir, "share").apply { mkdirs() }
                    val out = File(dir, "chat-share-${System.currentTimeMillis()}.png")
                    out.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
                    out
                }
                Rendered(file, truncated = fullHeight > maxHeight)
            } finally {
                bmp.recycle()
            }
        } finally {
            stage.dispose()
        }
    }

    /** 等组合稳定：组合是异步的，第一帧之前 [View.height] 还是 0 或旧值。 */
    private suspend fun settle(view: View) {
        var waited = 0L
        var last = -1
        var stable = 0
        while (waited < MAX_SETTLE_MS) {
            delay(SETTLE_STEP_MS)
            waited += SETTLE_STEP_MS
            if (!view.isLaidOut || view.isLayoutRequested) {
                stable = 0
                continue
            }
            val height = view.height
            if (height > 0 && height == last) stable++ else {
                stable = 0
                last = height
            }
            if (stable >= 2) return
        }
    }

    /**
     * 离屏舞台：自己只占 1x1（永不进窗口画面，也不接收触摸），孩子按「宽度精确 + 高度不限」
     * 测量——长图的高度必须由内容决定，不能沿用屏幕视口的高度上限。
     */
    private class ShareStage(host: ViewGroup, ownerSource: View) : ViewGroup(host.context) {
        init {
            setViewTreeLifecycleOwner(ownerSource.findViewTreeLifecycleOwner())
            setViewTreeViewModelStoreOwner(ownerSource.findViewTreeViewModelStoreOwner())
            setViewTreeSavedStateRegistryOwner(ownerSource.findViewTreeSavedStateRegistryOwner())
            host.addView(this, LayoutParams(1, 1))
        }

        fun attach(child: View, widthPx: Int) {
            addView(child, LayoutParams(widthPx, LayoutParams.WRAP_CONTENT))
        }

        /** 取完像素就把舞台从窗口摘掉：它只活这一次渲染，留在装饰视图里只会白白拖慢布局。 */
        fun dispose() {
            removeAllViews()
            (parent as? ViewGroup)?.removeView(this)
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            for (i in 0 until childCount) {
                val child = getChildAt(i)
                child.measure(
                    MeasureSpec.makeMeasureSpec(child.layoutParams.width, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
                )
            }
            setMeasuredDimension(1, 1)
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            for (i in 0 until childCount) {
                val child = getChildAt(i)
                child.layout(0, 0, child.measuredWidth, child.measuredHeight)
            }
        }

        // 永远不画进窗口：只由渲染器手动 view.draw(canvas) 取像素。
        override fun dispatchDraw(canvas: Canvas) = Unit

        override fun dispatchTouchEvent(ev: android.view.MotionEvent?): Boolean = false
    }
}

/**
 * 长图里的一屏内容：顶部一行标题（应用名 + 消息日期），中间是选中消息，底部一行来源标注。
 * 用户消息用气泡，助手消息沿用聊天正文的 Markdown 渲染。
 */
@Composable
private fun ChatShareCard(messages: List<AgentUIMessage>) {
    val date = remember(messages) {
        val stamp = messages.firstOrNull()?.timestamp ?: System.currentTimeMillis()
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(stamp))
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.background)
            .padding(Spacing.lg),
        verticalArrangement = Arrangement.spacedBy(Spacing.md),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = stringResource(R.string.app_name),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(Modifier.width(Spacing.sm))
            Text(
                text = date,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.semanticColors.subtleText,
            )
        }
        messages.forEach { message ->
            if (message.role == MessageRole.USER) {
                Surface(
                    color = MaterialTheme.colorScheme.primary,
                    shape = RoundedCornerShape(Radius.mdLarge),
                    modifier = Modifier.align(Alignment.End),
                ) {
                    Text(
                        text = message.content,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onPrimary,
                        modifier = Modifier.padding(horizontal = Spacing.md, vertical = Spacing.sm),
                    )
                }
            } else {
                MarkdownContent(
                    text = message.content,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.fillMaxWidth(),
                    cacheEnabled = false,
                )
            }
        }
        Text(
            text = stringResource(R.string.chat_share_image_footer),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.semanticColors.subtleText,
        )
    }
}
