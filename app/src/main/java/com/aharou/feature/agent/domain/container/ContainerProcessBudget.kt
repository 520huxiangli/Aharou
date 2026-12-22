package com.aharou.feature.agent.domain.container

import com.aharou.core.util.FileLogger
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 容器命令的并发进程预算：全局一个实例，所有会话、子代理、定时任务共用同一份预算。
 *
 * 为什么需要：每条容器命令都是一棵 PRoot 进程树（proot + loader + sh + 命令自己的子进程），
 * 而 Android 12+ 对「影子进程」有上限（默认 32 个），超了会被系统直接 SIGKILL。批内工具调用是
 * 全并行发出的，一次起十几棵 proot 树就可能越过这条线，表现成命令跑到一半被无声杀掉。
 *
 * **这是并发闸门，不是调用上限**：名额不足时命令排队等待，永远不会被拒绝、也不会因为排队而失败
 * （排队久了只影响快慢）。改这段代码前请记住这条语义——把它改成「超时就报错」「超预算就拒绝」
 * 都是在削减能力，属于项目红线。
 *
 * 几条刻意的设计：
 *  - 预算按「活着的进程数」算而不是「命令数」：一条 sleep 就是 4 个进程、一个 4 段管道是 7 个，
 *    残留的常驻进程还占着名额，用命令数根本量不准。/proc 读不到时直接放行——计数失败不能
 *    变成命令跑不了。
 *  - 没有任何受管命令在跑时一律放行：残留的守护进程最多让命令变成一次一条，绝不许把后续命令
 *    永久堵死。
 *  - 长驻进程（MCP stdio、语言服务器、sshd）不经这道闸门：它们会占着名额直到退出，放进预算
 *    只会把一次性命令饿死；但它们的进程数仍计入 live 计数，让一次性命令主动让路。
 *  - 排队时间与命令自身超时无关：[acquire] 在进程启动之前返回，watchdog 从启动后才开始计时。
 */
internal object ContainerProcessBudget {
    private const val TAG = "ContainerProcessBudget"

    /** 允许的存活进程数上限：取系统默认上限（32）的一半，另一半留给输入法、聊天等常驻应用。 */
    const val PROCESS_BUDGET = 16

    /** 一条命令在它的进程出现在 /proc 之前先按这个数量记账（proot + loader + sh + 命令本身）。 */
    private const val PROCESSES_PER_COMMAND = 4

    /** 名额按上值「预付」的时长：这段时间内 live 计数还没涨上来，别把同一条命令算两遍。 */
    private const val SPAWN_GRACE_MS = 2_000L

    /** 兜底轮询间隔：主要靠 [wakeSignal] 在进程释放时即时唤醒，仅在无事件期间按此周期复查 /proc。 */
    private const val POLL_INTERVAL_MS = 250L

    /**
     * 排队短于这个时长就不往命令输出里拼说明。几百毫秒的排队是几条命令同时抢名额的常态，
     * 逐条提示只会把真正卡住的那几次淹没，也打扰人看输出。
     */
    private const val NOTICE_MIN_QUEUE_MS = 2_000L

    /** FIFO：kotlinx 的 [Mutex] 按到达顺序把锁交给等待者，先来的先拿到名额判断权。 */
    private val gate = Mutex()

    /** 名额释放时的即时唤醒信号：只用于缩短等待延迟，不改变「只排队、永不拒绝」的语义。 */
    private val wakeSignal = Channel<Unit>(Channel.CONFLATED)

    private val running = AtomicInteger(0)
    private val waiting = AtomicInteger(0)

    private class Admission(val atMs: Long, val liveAtAdmission: Int)

    private val admissions = ConcurrentHashMap<Any, Admission>()

    @Volatile
    private var clock: () -> Long = { System.nanoTime() / 1_000_000 }

    /** 当前在跑 / 在排队的受管命令数，只用于日志与诊断。 */
    val runningCount: Int get() = running.get()

    val waitingCount: Int get() = waiting.get()

    /** 一次已到手的名额。必须在进程收尾的 finally 里 [release]，取消、超时路径同样要走到。 */
    class Slot internal constructor(val queuedMs: Long, internal val liveAtAdmission: Int) {
        internal val token = Any()
        private val released = AtomicBoolean(false)

        /** 幂等：重复调用不会把计数减成负数。 */
        fun release() {
            if (released.compareAndSet(false, true)) {
                admissions.remove(token)
                running.decrementAndGet()
                wakeSignal.trySend(Unit)
            }
        }
    }

    /**
     * 申请一个名额：预算够就立刻返回，不够就排在队尾等，直到有位置——永不抛异常、永不拒绝。
     * 协程被取消（Stop、回合取消）时按取消退出，此时没有占用任何名额。
     */
    suspend fun acquire(tag: String): Slot {
        val arrivedAt = clock()
        waiting.incrementAndGet()
        val room = try {
            gate.withLock { awaitRoom(tag, arrivedAt) }
        } finally {
            waiting.decrementAndGet()
        }
        val slot = Slot(room.queuedMs, room.live)
        // 先登记预定再算在跑：下一个等待者看到的是「已有命令占位」，不会因为进程还没出现在
        // /proc 里而把同一份预算再发一次。
        admissions[slot.token] = Admission(clock(), room.live)
        running.incrementAndGet()
        return slot
    }

    /**
     * 排队说明（拼进喂回模型的输出）：让模型知道慢是排队，不是命令本身有问题，
     * 免得它据此改命令或者硬加 timeout。排队不到 [NOTICE_MIN_QUEUE_MS] 返回 null。
     */
    fun queueNotice(queuedMs: Long): String? {
        if (queuedMs < NOTICE_MIN_QUEUE_MS) return null
        return "[本次执行排队 ${queuedMs}ms：并发进程已达预算（$PROCESS_BUDGET），不是命令本身慢]"
    }

    private class Room(val live: Int, val queuedMs: Long)

    /** 在持锁状态下等到有位置；[queuedMs] 只记真正等过的时间，锁交接的抖动不算排队。 */
    private suspend fun awaitRoom(tag: String, arrivedAt: Long): Room {
        var queued = false
        while (true) {
            val live = safeCount()
            if (live == null || hasRoom(live)) {
                val waited = clock() - arrivedAt
                if (queued) {
                    FileLogger.i(
                        TAG,
                        "[$tag] 排队 ${waited}ms 后放行（live=$live running=${running.get()} 预算=$PROCESS_BUDGET）"
                    )
                }
                return Room(live ?: 0, if (queued) waited else 0L)
            }
            if (!queued) {
                queued = true
                FileLogger.i(
                    TAG,
                    "[$tag] 并发进程已达预算（live=$live running=${running.get()} 预算=$PROCESS_BUDGET），开始排队；不会拒绝，只是等"
                )
            }
            // 有受管进程释放时立刻唤醒复查，否则按 POLL_INTERVAL_MS 定时回退复查 /proc（保留只排队、永不拒绝语义）。
            withTimeoutOrNull(POLL_INTERVAL_MS) { wakeSignal.receive() }
        }
    }

    private fun hasRoom(live: Int): Boolean {
        // 没有任何受管命令在跑时一律放行：残留进程再多也只让命令变慢，不许把它堵死。
        if (running.get() == 0) return true
        return live + reservedProcesses(live) + PROCESSES_PER_COMMAND <= PROCESS_BUDGET
    }

    /** 最近放行、但进程还没在 [live] 里出现的命令所预付的进程数。误差一律朝「等一等」方向取。 */
    private fun reservedProcesses(live: Int): Int {
        val now = clock()
        val young = admissions.values.filter { now - it.atMs < SPAWN_GRACE_MS }
        if (young.isEmpty()) return 0
        val grown = (live - young.minOf { it.liveAtAdmission }).coerceAtLeast(0)
        return (young.size * PROCESSES_PER_COMMAND - grown).coerceAtLeast(0)
    }

    /** 数进程的唯一入口。Android 上永远是下面这行；换掉它可在 JVM 上验证排队/放行语义。 */
    @Volatile
    internal var processCounter: () -> Int? = { countDescendants(File("/proc"), android.os.Process.myPid()) }

    /** 数不到就返回 null，由调用方直接放行——计数失败绝不能变成命令跑不了。 */
    private fun safeCount(): Int? =
        runCatching { processCounter() }
            .onFailure { FileLogger.w(TAG, "数进程失败，本次直接放行: ${it.message}") }
            .getOrNull()

    /**
     * 数 [rootPid] 的存活后代（不含自己）。读不到 stat 的条目（别的 uid 的进程）直接跳过，
     * 扫描途中退出的进程只是漏数一个，下一次轮询会自己对上。
     */
    internal fun countDescendants(procRoot: File = File("/proc"), rootPid: Int = android.os.Process.myPid()): Int {
        val parentOf = HashMap<Int, Int>()
        procRoot.listFiles()?.forEach { dir ->
            val pid = dir.name.toIntOrNull() ?: return@forEach
            val stat = runCatching { File(dir, "stat").readText() }.getOrNull() ?: return@forEach
            parseParentPid(stat)?.let { parentOf[pid] = it }
        }
        val children = HashMap<Int, MutableList<Int>>()
        for ((pid, ppid) in parentOf) children.getOrPut(ppid) { ArrayList() }.add(pid)
        var count = 0
        val stack = ArrayDeque(children[rootPid].orEmpty())
        val seen = HashSet<Int>()
        while (stack.isNotEmpty()) {
            val pid = stack.removeLast()
            if (!seen.add(pid)) continue
            count++
            children[pid]?.let { stack.addAll(it) }
        }
        return count
    }

    /** `/proc/<pid>/stat` 是「pid (comm) state ppid …」；comm 里可能有空格与括号，从最后一个 ')' 之后切。 */
    private fun parseParentPid(stat: String): Int? {
        val close = stat.lastIndexOf(')')
        if (close < 0) return null
        return stat.substring(close + 1).trim().split(' ').getOrNull(1)?.toIntOrNull()
    }
}

/**
 * 已申请到名额的启动结果。调用方在进程收尾的 finally 里 [release]，取消、读输出异常、超时
 * 各条路径都要走到；启动本身失败时由 [LinuxContainerEngine.startContainerProcess] 就地释放。
 */
internal class AdmittedProcess(
    val process: Process,
    private val slot: ContainerProcessBudget.Slot,
) {
    /** 本次排队超过提示阈值时给模型的一句说明，否则为 null。 */
    val queueNotice: String? get() = ContainerProcessBudget.queueNotice(slot.queuedMs)

    fun release() = slot.release()
}
