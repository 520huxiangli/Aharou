package com.aharou.core.util

/**
 * 在 spawn 线程上临时解除 SIGPIPE 阻塞。
 *
 * ART 会在 App 的关键线程上屏蔽 SIGPIPE，`ProcessBuilder` 走 fork/execve 时子进程原样继承，
 * 于是管道命令（`yes x | head -c N`）的写端拿不到 EPIPE、不会自行退出，整条命令挂到超时。
 * 掩码是每线程的，只能在真正调 `start()` 的那个线程上临时改，start 返回后立刻恢复。
 *
 * native 库加载失败（例如设备 ABI 与包不匹配、或构建时没编进 .so）时全部方法退化成空操作，
 * 命令照常执行，只是回到「可能挂到超时」的旧行为——不能因为这一层让容器用不了。
 */
internal object SigpipeGuard {

    private const val TAG = "SigpipeGuard"

    private val available: Boolean by lazy {
        runCatching {
            System.loadLibrary("aharou-sigpipe")
            true
        }.getOrElse {
            FileLogger.w(TAG, "SIGPIPE 原生库不可用，回退到旧行为", it)
            false
        }
    }

    /** 返回一个恢复令牌；0 表示没做任何改动，[restore] 会忽略它。 */
    fun unblock(): Long {
        if (!available) return 0L
        return runCatching { nativeUnblock() }.getOrDefault(0L)
    }

    fun restore(token: Long) {
        if (token == 0L) return
        runCatching { nativeRestore(token) }
    }

    /** 在临时解除 SIGPIPE 阻塞的状态下执行 [block]，无论成败都恢复原掩码。 */
    inline fun <T> withSigpipeUnblocked(block: () -> T): T {
        val token = unblock()
        return try {
            block()
        } finally {
            restore(token)
        }
    }

    private external fun nativeUnblock(): Long

    private external fun nativeRestore(token: Long)
}
