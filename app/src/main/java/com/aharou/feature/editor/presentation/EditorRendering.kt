package com.aharou.feature.editor.presentation

import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toArgb
import io.github.rosemoe.sora.event.ColorSchemeUpdateEvent
import io.github.rosemoe.sora.event.SelectionChangeEvent
import io.github.rosemoe.sora.text.Content
import io.github.rosemoe.sora.widget.CodeEditor
import io.github.rosemoe.sora.widget.component.EditorTextActionWindow
import io.github.rosemoe.sora.widget.schemes.EditorColorScheme

/**
 * 编辑器配色与绘制相关的零散渲染逻辑，从 `CodeEditorScreen` 拆出来（该文件卡在行数棘轮基线上）。
 * 都只吃 `CodeEditor` 实例，与页面状态无关。
 */

/** 编辑器底色向主题表面色靠拢的比例。 */
private const val EDITOR_THEME_TINT = 0.9f

/**
 * 给编辑器底色掺入当前主题的表面色。
 *
 * TextMate 主题的背景（Dark+ 的 #1E1E1E、Light+ 的纯白）是照 VSCode 的中性色调的，
 * 原样使用会让编辑器在带色温的主题下明显脱离其余界面。保留一成原色以维持编辑区的基调。
 */
internal fun applyThemedBackground(editor: CodeEditor, themeSurface: Color) {
    val scheme = editor.colorScheme
    val base = Color(scheme.getColor(EditorColorScheme.WHOLE_BACKGROUND))
    scheme.setColor(
        EditorColorScheme.WHOLE_BACKGROUND,
        lerp(base, themeSurface, EDITOR_THEME_TINT).toArgb()
    )
}

/** 行号 gutter 背景与编辑区拉开一点亮度差便于区分。基于编辑器背景色自适应，随主题走。 */
internal fun applyLineNumberBackground(editor: CodeEditor, dark: Boolean) {
    val scheme = editor.colorScheme
    val base = Color(scheme.getColor(EditorColorScheme.WHOLE_BACKGROUND))
    val target = if (dark) Color.White else Color.Black
    scheme.setColor(EditorColorScheme.LINE_NUMBER_BACKGROUND, lerp(base, target, 0.08f).toArgb())
}

/** 把 sp 换算为像素，用于行号左边距等需 px 的 sora API。 */
internal fun spToPx(context: android.content.Context, sp: Float): Float =
    TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, context.resources.displayMetrics)

/** 根据“显示空白符号”与“显示自动换行箭头”开关合成 sora 的非打印字符绘制标志。 */
internal fun nonPrintableFlags(showWhitespace: Boolean, showWrapArrow: Boolean): Int {
    var flags = 0
    if (showWhitespace) {
        flags = flags or CodeEditor.FLAG_DRAW_WHITESPACE_LEADING or
            CodeEditor.FLAG_DRAW_WHITESPACE_INNER or
            CodeEditor.FLAG_DRAW_WHITESPACE_TRAILING or
            CodeEditor.FLAG_DRAW_WHITESPACE_FOR_EMPTY_LINE or
            CodeEditor.FLAG_DRAW_LINE_SEPARATOR
    }
    if (showWrapArrow) {
        flags = flags or CodeEditor.FLAG_DRAW_SOFT_WRAP
    }
    return flags
}

/**
 * 编辑器大文件按键无分配脏标记追踪器。
 *
 * sora 的 `editor.text.toString()` 会把整份 2MB `Content` 重新拼接成连续 String；若每次按键都调，
 * 连续打字会产生几十 MB/s 的瞬时堆分配与 GC 卡顿。
 *
 * 判定顺序：
 * 1. `text.length != baseline.length`：O(1) 已知必然为 dirty；
 * 2. `text.documentVersion == cleanDocumentVersion`：处于初始干净态或保存原点（含 undo 回保存点），O(1) 已知 clean；
 * 3. `!editor.canUndo()`：撤销栈已退到底，若初始加载即为 baseline 则回到原点（clean），若是从脏草稿快照恢复
 *    打开的，仅在此刻（或栈空长度碰巧一致时）走逐字符比对，不拼 2MB String。
 */
internal class EditorDirtyTracker {
    @Volatile
    var cleanDocumentVersion: Long = -1L
        private set

    fun markClean(version: Long) {
        cleanDocumentVersion = version
    }

    fun invalidateCleanVersion() {
        cleanDocumentVersion = -1L
    }

    fun isDirty(editor: CodeEditor, baseline: String): Boolean {
        val text = editor.text
        if (text.length != baseline.length) return true
        val currentVer = text.documentVersion
        if (currentVer == cleanDocumentVersion) return false
        if (!editor.canUndo()) {
            val equal = contentEqualsBaseline(text, baseline)
            if (equal) cleanDocumentVersion = currentVer
            return !equal
        }
        // 连续编辑期间长度碰巧回到 baseline.length（如删 1 字又敲 1 字）：
        // 小文件（<= 64KB）直接逐字符比对以支持手动敲回原字符即消脏；超大文件跳过逐键全量扫描，留到切标签/保存/撤销回原点时精确结算。
        if (baseline.length <= INLINE_COMPARE_MAX_CHARS) {
            val equal = contentEqualsBaseline(text, baseline)
            if (equal) cleanDocumentVersion = currentVer
            return !equal
        }
        return true
    }

    companion object {
        private const val INLINE_COMPARE_MAX_CHARS = 64 * 1024

        fun contentEqualsBaseline(content: Content, baseline: String): Boolean {
            val len = baseline.length
            if (content.length != len) return false
            var offset = 0
            val lineCount = content.lineCount
            for (lineIdx in 0 until lineCount) {
                val line = content.getLine(lineIdx)
                val lineLen = line.length
                if (offset + lineLen > len) return false
                for (col in 0 until lineLen) {
                    if (line[col] != baseline[offset + col]) return false
                }
                offset += lineLen
                if (lineIdx < lineCount - 1) {
                    val sep = line.lineSeparator.content
                    val sepLen = sep.length
                    if (offset + sepLen > len) return false
                    for (k in 0 until sepLen) {
                        if (sep[k] != baseline[offset + k]) return false
                    }
                    offset += sepLen
                }
            }
            return offset == len
        }
    }
}

/** 符号栏方向键：把光标水平移动一个字符，跨越行首/行尾时换到相邻行。 */
internal fun moveCursorHorizontally(editor: CodeEditor, forward: Boolean) {
    val cursor = editor.cursor
    val line = cursor.leftLine
    val column = cursor.leftColumn
    if (forward) {
        val lineLength = editor.text.getColumnCount(line)
        when {
            column < lineLength -> editor.setSelection(line, column + 1)
            line < editor.lineCount - 1 -> editor.setSelection(line + 1, 0)
        }
    } else {
        when {
            column > 0 -> editor.setSelection(line, column - 1)
            line > 0 -> editor.setSelection(line - 1, editor.text.getColumnCount(line - 1))
        }
    }
}

private const val ADD_TO_INPUT_TEXT_SP = 13f
private const val ADD_TO_INPUT_PADDING_DP = 12f

/** 往 sora 自带的选中工具条上挂一个「加入输入栏」。 */
internal fun installAddToInputAction(editor: CodeEditor, label: String, onAdd: (String) -> Unit) {
    val scroller = editor.getComponent(EditorTextActionWindow::class.java)?.view as? ViewGroup
        ?: return
    val row = scroller.getChildAt(0) as? ViewGroup ?: return
    val buttons = row.getChildAt(0) as? ViewGroup ?: return

    val context = editor.context
    val selectableItem = TypedValue()
    context.theme.resolveAttribute(android.R.attr.selectableItemBackground, selectableItem, true)
    val density = context.resources.displayMetrics.density
    val horizontalPadding = (ADD_TO_INPUT_PADDING_DP * density).toInt()
    val button = Button(context).apply {
        text = label
        isAllCaps = false
        setTextSize(TypedValue.COMPLEX_UNIT_SP, ADD_TO_INPUT_TEXT_SP)
        setBackgroundResource(selectableItem.resourceId)
        minWidth = 0
        minimumWidth = 0
        setPadding(horizontalPadding, 0, horizontalPadding, 0)
        setOnClickListener {
            val cursor = editor.cursor
            val selected = editor.text.subSequence(cursor.left, cursor.right).toString()
            if (selected.isNotEmpty()) onAdd(selected)
        }
    }
    button.setTextColor(editor.colorScheme.getColor(EditorColorScheme.TEXT_ACTION_WINDOW_ICON_COLOR))
    editor.subscribeAlways(ColorSchemeUpdateEvent::class.java) {
        button.setTextColor(editor.colorScheme.getColor(EditorColorScheme.TEXT_ACTION_WINDOW_ICON_COLOR))
    }
    val syncVisibility = {
        button.visibility = if (editor.cursor.isSelected) View.VISIBLE else View.GONE
    }
    editor.subscribeAlways(SelectionChangeEvent::class.java) { syncVisibility() }
    syncVisibility()

    buttons.addView(
        button,
        LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
    )
}

/** 让目标行居中所需的垂直滚动量（已按可滚范围收敛，文件首尾附近自然贴边）。 */
internal fun centerScrollOffset(editor: CodeEditor, line: Int): Int? = runCatching {
    val rowBottom = editor.layout.getCharLayoutOffset(line, 0)[0]
    val rowTop = rowBottom - editor.rowHeight
    (rowTop - (editor.height - editor.rowHeight) / 2f).toInt()
        .coerceIn(0, editor.scrollMaxY.coerceAtLeast(0))
}.getOrNull()

/** 无动画落位到指定垂直滚动量，与 sora 内部 ensurePositionVisible 的无动画分支同款做法。 */
internal fun scrollVerticallyTo(editor: CodeEditor, offsetY: Int) {
    val scroller = editor.scroller
    scroller.startScroll(editor.offsetX, editor.offsetY, 0, offsetY - editor.offsetY, 0)
    scroller.abortAnimation()
    editor.invalidate()
}
