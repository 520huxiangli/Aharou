package com.aharou.feature.agent.presentation.component

import androidx.compose.foundation.text.contextmenu.data.TextContextMenuKeys
import androidx.compose.foundation.text.contextmenu.modifier.appendTextContextMenuComponents
import androidx.compose.foundation.text.contextmenu.modifier.filterTextContextMenuComponents
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.requireLayoutCoordinates
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.relocation.BringIntoViewModifierNode
import androidx.compose.ui.relocation.bringIntoView as requestParentVisibility
import kotlinx.coroutines.launch

internal class SelectionSnapshot<T>(var displayed: T)

internal class MessageSelectionPause {
    var paused by mutableStateOf(false)
        private set

    fun select() { paused = true }
    fun resume() { paused = false }
    fun onScrollSettled(movedOuter: Boolean, atBottom: Boolean) {
        if (movedOuter && atBottom) resume()
    }
    fun canFollow(pointerDown: Boolean) = !paused && !pointerDown
}

internal val LocalMessageSelectionPause = staticCompositionLocalOf<MessageSelectionPause?> { null }
internal val LocalMessageSelectionFocus = staticCompositionLocalOf<(() -> Boolean)?> { null }

private data class MessageFocusBoundary(val input: InputModeManager) : ModifierNodeElement<MessageFocusNode>() {
    override fun create() = MessageFocusNode(input)
    override fun update(node: MessageFocusNode) { node.input = input }
}

private class MessageFocusNode(var input: InputModeManager) : Modifier.Node(), BringIntoViewModifierNode {
    override suspend fun bringIntoView(childCoordinates: LayoutCoordinates, boundsProvider: () -> Rect?) {
        val container = requireLayoutCoordinates()
        // 长按会请求显示整个 SelectionContainer。仅拦它本身，保留链接、子控件与键盘焦点定位。
        if (childCoordinates === container && input.inputMode == InputMode.Touch) return
        requestParentVisibility {
            if (!container.isAttached || !childCoordinates.isAttached) return@requestParentVisibility null
            val rect = boundsProvider() ?: return@requestParentVisibility null
            rect.translate(container.localPositionOf(childCoordinates, Offset.Zero))
        }
    }
}

// Compose 1.10 的 SelectionManager 先注册 Copy，再注册 SelectAll；空选区没有 Copy。
// 工具栏在容器内部创建，必须按每次菜单构建重新判断，不能用外层共享的 TextToolbar。
internal class SelectionMenuGuard {
    private var revision = 0
    private var canCopy = false

    fun begin() {
        revision++
        canCopy = false
    }

    fun copyAvailable() { canCopy = true }
    fun invalidRevision(): Int? = if (canCopy) null else revision
    fun stillInvalid(expected: Int) = revision == expected && !canCopy
}

@Composable
internal fun SelectableMessageContainer(content: @Composable () -> Unit) {
    val input = LocalInputModeManager.current
    val pause = LocalMessageSelectionPause.current
    var generation by remember { mutableIntStateOf(0) }
    key(generation) {
        var focused by remember { mutableStateOf(false) }
        val hasFocus = remember { { focused } }
        val scope = rememberCoroutineScope()
        val guard = remember { SelectionMenuGuard() }
        val menu = remember {
            Modifier.appendTextContextMenuComponents { guard.begin() }
                .filterTextContextMenuComponents { component ->
                    if (!focused) return@filterTextContextMenuComponents true
                    when (component.key) {
                        TextContextMenuKeys.CopyKey -> guard.copyAvailable()
                        TextContextMenuKeys.SelectAllKey -> {
                            val revision = guard.invalidRevision() ?: return@filterTextContextMenuComponents true
                            // 等本帧选区提交。换了消息、菜单已重建或手柄正在调整时不销毁新选区。
                            scope.launch {
                                withFrameNanos { }
                                if (focused && guard.stillInvalid(revision)) generation++
                            }
                            return@filterTextContextMenuComponents false
                        }
                    }
                    true
                }
        }
        CompositionLocalProvider(LocalMessageSelectionFocus provides hasFocus) {
            SelectionContainer(
                modifier = Modifier.then(MessageFocusBoundary(input)).onFocusChanged {
                    focused = it.isFocused
                    if (focused && input.inputMode == InputMode.Touch) pause?.select()
                }.then(menu),
                content = content
            )
        }
    }
}
