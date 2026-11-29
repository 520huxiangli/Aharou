package com.aharou.core.pure

import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.delay

/**
 * 容器初始化的失败归因与重试判定。
 *
 * 本文件**只许放不依赖 Android 的纯逻辑**：不起进程、不读文件、不碰 Context，
 * 这样它能在裸 JVM 上直接跑断言，不依赖 Robolectric（容器里跑不动）。
 * `scripts/check_pure_logic.py` 会拦下任何 `android.*` / `androidx.*` 引用。
 *
 * 存在的理由：初始化失败时，[com.aharou.feature.agent.domain.container.ContainerInstaller]
 * 抛出的真实原因（布局缺失、解压失败、磁盘不足）过去会被上层替换成一句
 * 「容器未安装（缺少 rootfs/proot）」，用户和模型都拿不到线索。
 */

/** 低于这个剩余空间就认为解压必然失败，重试也没有意义。 */
private const val CRITICAL_FREE_SPACE_MB = 1024L

/**
 * 把初始化异常翻译成一句能说明「谁的问题」的人话。
 *
 * 优先用异常自带的消息：`verifyRootfsReady` 抛的是资源文案，已经是给人看的。
 * 只有消息为空时才按类型兜底，绝不用 `throwable.toString()` 那种带类名的机器文本
 * 顶上去——那等于把「不知道原因」伪装成「有原因」。
 */
internal fun initFailureMessage(cause: Throwable, freeSpaceMb: Long): String {
    val raw = cause.message?.trim().orEmpty()
    val head = when {
        raw.isNotEmpty() -> raw
        cause is OutOfMemoryError -> "内存不足，无法解压容器"
        cause is java.io.IOException -> "读写容器文件失败（${cause::class.simpleName ?: "IO 异常"}）"
        else -> "容器初始化失败（${cause::class.simpleName ?: "未知异常"}）"
    }
    return if (freeSpaceMb in 0..CRITICAL_FREE_SPACE_MB) {
        "$head（剩余空间 ${freeSpaceMb}MB，可能不足）"
    } else {
        head
    }
}

/**
 * 这个失败值不值得再跑一次初始化。
 *
 * 判据是「重试会不会得到同一个结果」：
 * - 空间不足、布局缺失、启动超时这类**确定性失败**重试只会白等一遍解压；
 * - IO 抖动、进程被系统回收这类**瞬时失败**才值得重来。
 *
 * 默认重试，是因为解压本身幂等（有 `.installed` 标记），重试的代价只是时间。
 */
internal fun isRetryableInitFailure(cause: Throwable): Boolean = when (cause) {
    is CancellationException -> false
    is OutOfMemoryError -> false
    // verifyRootfsReady 的三种判定（布局缺失 / 启动失败 / 启动超时）都走这里：
    // 重跑一次解压会得到一模一样的结论，只会让用户多等几分钟。
    is IllegalStateException -> false
    else -> true
}

/**
 * 跑一次可能瞬时失败的初始化，最多 [attempts] 次。
 *
 * 两次之间留 [delayMs]：立刻重来往往撞在同一个内存压力或文件锁上，
 * 而 800ms 明显短于「用户开始怀疑 App 卡住」的时间。
 *
 * 取消必须原样抛出——初始化跑在引擎级作用域，调用方（终端页）退出不该中断它，
 * 但真正的取消（进程退出、作用域关闭）仍要生效。
 */
internal suspend fun retryInit(
    attempts: Int = 2,
    delayMs: Long = 800L,
    shouldRetry: (Throwable) -> Boolean = ::isRetryableInitFailure,
    block: suspend () -> Unit,
) {
    var last: Throwable? = null
    for (attempt in 1..attempts) {
        try {
            block()
            return
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            last = e
            if (attempt == attempts || !shouldRetry(e)) break
            delay(delayMs)
        }
    }
    throw last ?: IllegalStateException("容器初始化未执行")
}
