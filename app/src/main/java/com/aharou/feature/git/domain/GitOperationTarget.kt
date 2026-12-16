package com.aharou.feature.git.domain

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException

/** 每次重新选仓使用新实例，即使 A → B → A 也不能复用第一次打开 A 时的回调。 */
class GitOperationTarget(
    val workspaceRoot: String,
    val repoPath: String?,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<GitOperationTarget>

    fun isCurrent(selected: GitOperationTarget?, workspace: String): Boolean =
        this === selected && workspaceRoot == workspace

    internal fun directory(workspace: String): String {
        if (workspaceRoot != workspace) throw CancellationException("Git workspace changed")
        val path = repoPath ?: return workspaceRoot
        val root = workspaceRoot.trimEnd('/')
        require(path == root || path.startsWith("$root/"))
        require(path.split('/').none { it == ".." })
        return path
    }
}
