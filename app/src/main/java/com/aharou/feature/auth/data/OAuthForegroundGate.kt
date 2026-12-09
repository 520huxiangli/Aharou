package com.aharou.feature.auth.data

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ProcessLifecycleOwner
import com.aharou.core.util.FileLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * 回调到达时用户通常还停在 Custom Tab 里，此时 App 处于后台，系统会直接拒绝其网络请求
 * （DNS 返回「无地址」）。因此拿到 code 后先等 App 回到前台再换 token。
 */
object OAuthForegroundGate {

    private const val TAG = "OAuthForeground"
    private const val MAX_WAIT_MS = 5 * 60_000L

    suspend fun awaitForeground() {
        val lifecycle = ProcessLifecycleOwner.get().lifecycle
        val state = withContext(Dispatchers.Main.immediate) { lifecycle.currentState }
        if (isForeground(state)) return

        FileLogger.i(TAG, "回调到达时 App 在后台（$state），等回到前台再换 token")
        val started = System.currentTimeMillis()
        val arrived = withTimeoutOrNull(MAX_WAIT_MS) {
            withContext(Dispatchers.Main.immediate) { awaitStarted(lifecycle) }
        }
        if (arrived == null) {
            FileLogger.w(TAG, "等待 ${System.currentTimeMillis() - started}ms 仍未回前台，继续尝试换 token")
        }
    }

    private fun isForeground(state: Lifecycle.State): Boolean = state.isAtLeast(Lifecycle.State.STARTED)

    /** 必须在主线程注册观测者。 */
    private suspend fun awaitStarted(lifecycle: Lifecycle): Unit = suspendCancellableCoroutine { cont ->
        if (isForeground(lifecycle.currentState)) {
            cont.resume(Unit)
            return@suspendCancellableCoroutine
        }
        val observer = object : LifecycleEventObserver {
            override fun onStateChanged(source: androidx.lifecycle.LifecycleOwner, event: Lifecycle.Event) {
                if (isForeground(lifecycle.currentState) && cont.isActive) {
                    lifecycle.removeObserver(this)
                    cont.resume(Unit)
                }
            }
        }
        lifecycle.addObserver(observer)
        cont.invokeOnCancellation {
            android.os.Handler(android.os.Looper.getMainLooper()).post { lifecycle.removeObserver(observer) }
        }
    }
}
