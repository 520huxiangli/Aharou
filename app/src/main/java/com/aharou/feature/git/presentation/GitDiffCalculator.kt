package com.aharou.feature.git.presentation

import android.content.Context
import android.content.res.Configuration
import com.aharou.core.util.FileLogger
import com.aharou.core.util.LineDiff
import com.aharou.feature.git.domain.GitOutputTooLargeException
import com.aharou.feature.git.domain.GitRepository
import com.aharou.feature.git.presentation.component.DiffData
import com.aharou.feature.git.presentation.component.DiffRow
import com.aharou.feature.git.presentation.component.highlightCode
import com.aharou.feature.git.presentation.component.inferSyntaxLanguage
import com.aharou.feature.settings.data.repository.AppThemeMode
import com.aharou.feature.settings.data.repository.ThemeSettingsRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/**
 * Git Diff 文本与语法高亮计算器。
 *
 * 从 [GitViewModel] 拆出以控制主 ViewModel 远低于 1000 行架构上限。
 */
@Singleton
class GitDiffCalculator @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val themeSettings: ThemeSettingsRepository,
) {
    private companion object {
        const val TAG = "GitDiffCalculator"
        const val MAX_DIFF_LINES = 2000
        const val MAX_DIFF_LINE_LENGTH = 2000
        private const val REF_WORKTREE = "worktree"
        private const val REF_INDEX = "index"
        private const val REF_EMPTY = "empty"
    }

    suspend fun commitFileDiff(repository: GitRepository, hash: String, path: String): DiffData =
        computeDiff(path, "${hash}^", hash, repository::showFileContent)

    suspend fun worktreeDiff(repository: GitRepository, path: String): DiffData {
        // 与 git diff / revertWorktree 语义对齐：优先以暂存区（index）作为基线，仅无索引记录时回退 HEAD。
        val hasIndex = repository.hasIndexEntry(path)
        val oldRef = if (hasIndex) REF_INDEX else "HEAD"
        return computeDiff(path, oldRef, REF_WORKTREE) { ref, p ->
            when (ref) {
                REF_WORKTREE -> repository.worktreeFileContent(p)
                REF_INDEX -> repository.indexFileContent(p)
                else -> repository.showFileContent(ref, p)
            }
        }
    }

    suspend fun stagedDiff(repository: GitRepository, path: String): DiffData =
        computeDiff(path, "HEAD", REF_INDEX) { ref, p ->
            if (ref == REF_INDEX) repository.indexFileContent(p) else repository.showFileContent(ref, p)
        }

    suspend fun untrackedDiff(repository: GitRepository, path: String): DiffData =
        computeDiff(path, REF_EMPTY, REF_WORKTREE) { ref, p ->
            if (ref == REF_WORKTREE) repository.worktreeFileContent(p) else ""
        }

    suspend fun computeDiff(
        path: String,
        oldRef: String,
        newRef: String,
        contentProvider: suspend (String, String) -> String
    ): DiffData = withContext(Dispatchers.Default) {
        val oldContent: String
        val newContent: String
        try {
            oldContent = contentProvider(oldRef, path)
            newContent = contentProvider(newRef, path)
        } catch (e: GitOutputTooLargeException) {
            FileLogger.i(TAG, "文件过大，跳过 diff 内容: $path")
            return@withContext DiffData(path, oldRef, newRef, emptyList(), 0, 0, isLarge = true)
        }

        if (oldContent.contains('\u0000') || newContent.contains('\u0000')) {
            return@withContext DiffData(path, oldRef, newRef, emptyList(), 0, 0, isBinary = true)
        }

        val oldLines = oldContent.split('\n')
        val newLines = newContent.split('\n')
        if (maxOf(oldLines.size, newLines.size) > MAX_DIFF_LINES ||
            oldLines.any { it.length > MAX_DIFF_LINE_LENGTH } ||
            newLines.any { it.length > MAX_DIFF_LINE_LENGTH }
        ) {
            return@withContext DiffData(path, oldRef, newRef, emptyList(), 0, 0, isLarge = true)
        }

        val diffLines = LineDiff.diff(oldContent, newContent)
        val language = inferSyntaxLanguage(path)
        val darkMode = currentDarkMode()
        val (oldHighlighted, newHighlighted) = coroutineScope {
            val old = async { highlightCode(oldContent, language, darkMode) }
            val new = async { highlightCode(newContent, language, darkMode) }
            old.await() to new.await()
        }

        val oldOffsets = lineOffsets(oldContent)
        val newOffsets = lineOffsets(newContent)

        var oldNum = 0
        var newNum = 0
        val rows = diffLines.map { line ->
            val (oldN, newN) = when (line.type) {
                LineDiff.LineType.CONTEXT -> { oldNum++; newNum++; oldNum to newNum }
                LineDiff.LineType.REMOVE -> { oldNum++; oldNum to null }
                LineDiff.LineType.ADD -> { newNum++; null to newNum }
            }
            val highlighted = when (line.type) {
                LineDiff.LineType.REMOVE -> sliceLineHighlight(oldHighlighted, oldOffsets, oldN?.let { it - 1 })
                LineDiff.LineType.ADD -> sliceLineHighlight(newHighlighted, newOffsets, newN?.let { it - 1 })
                LineDiff.LineType.CONTEXT -> sliceLineHighlight(oldHighlighted, oldOffsets, oldN?.let { it - 1 })
            }
            DiffRow(line.type, line.text, highlighted, oldN, newN)
        }

        val added = rows.count { it.type == LineDiff.LineType.ADD }
        val removed = rows.count { it.type == LineDiff.LineType.REMOVE }
        DiffData(path, oldRef, newRef, rows, added, removed)
    }

    private suspend fun currentDarkMode(): Boolean {
        val themeMode = themeSettings.themeModeFlow.first()
        val systemDark = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        return when (themeMode) {
            AppThemeMode.AUTO -> systemDark
            AppThemeMode.DARK -> true
            AppThemeMode.LIGHT -> false
        }
    }

    private fun sliceLineHighlight(
        highlighted: androidx.compose.ui.text.AnnotatedString?,
        offsets: IntArray,
        lineIndex: Int?
    ): androidx.compose.ui.text.AnnotatedString? {
        if (highlighted == null || lineIndex == null || lineIndex < 0 || lineIndex >= offsets.size) return null
        val start = offsets[lineIndex]
        val end = if (lineIndex + 1 < offsets.size) offsets[lineIndex + 1] - 1 else highlighted.length
        if (start >= highlighted.length || end <= start) return null
        return highlighted.subSequence(start, end)
    }

    private fun lineOffsets(text: String): IntArray {
        val lines = text.split('\n')
        val offsets = IntArray(lines.size + 1)
        var pos = 0
        for (i in lines.indices) {
            offsets[i] = pos
            pos += lines[i].length + 1
        }
        offsets[lines.size] = pos
        return offsets
    }
}
