package com.aharou.feature.agent.domain.container

import com.aharou.core.pure.retryInit
import com.aharou.core.util.BoundedLineReader
import com.aharou.core.util.FileLogger
import com.aharou.core.util.LINE_TRUNCATED_NOTE
import com.aharou.core.util.ProcessIdentity
import com.aharou.core.util.ProotShutdown
import com.aharou.core.util.SigpipeGuard
import com.aharou.R
import com.aharou.feature.settings.data.repository.ExecutionMode
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.InputStreamReader
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 本地 PRoot 容器命令执行后端，实现 [CommandEngine]；PRoot 专属方法不属于接口，
 * 仅供本地 MCP stdio / 凭据 helper / 终端 PTY 使用。
 */
/**
 * 一次 PRoot 调用的完整描述：可执行文件 + 参数列表 + 环境变量。
 *
 * [argv] 的第 0 个元素即 proot 二进制路径，其余为参数。
 *
 * 两种消费方都要拿到「完整 argv」：Termux TerminalSession 的 cmd 只用于 execvp 查找，
 * 真正的 argv 由 args 原样构成，必须含 argv[0]，否则选项整体错位一位。
 */
data class ProotInvocation(
    val argv: List<String>,
    val env: Map<String, String>
) {
    val executable: String get() = argv.first()

    /**
     * 供 Termux [com.termux.terminal.TerminalSession] 使用的完整环境数组（"KEY=VALUE"）。
     *
     * [ProcessBuilder] 的 environment() 初始即为父进程（App）环境的副本，再叠加 [env]，
     * 因此 proot 能拿到 ANDROID_ROOT/ANDROID_DATA/LD_LIBRARY_PATH 等系统变量；但
     * TerminalSession 接收的是「完整、不继承父进程」的环境数组，只喂 [env] 会让 proot
     * 这个动态链接的 Android 可执行文件因缺系统环境而 exec 失败、瞬间退出（终端表现为
     * 「会话已结束」而日志无其他报错）。故在此显式合并父进程环境（先经 [ContainerEnvSanitizer] 清洗）后叠加 [env]。
     */
    val ptyEnvArray: Array<String>
        get() = (ContainerEnvSanitizer.scrubbedSystemEnv() + env).map { "${it.key}=${it.value}" }.toTypedArray()
}

@Singleton
class LinuxContainerEngine @Inject constructor(
    @param:ApplicationContext private val context: android.content.Context,
    private val envVarRepository: com.aharou.feature.settings.data.repository.EnvVarRepository,
    private val containerInstaller: ContainerInstaller,
    private val containerOsDetector: ContainerOsDetector,
    private val profileResolver: ContainerProfileResolver,
    private val pathHomeResolver: com.aharou.feature.workspace.domain.PathHomeResolver,
    private val runtimeProcessStore: RuntimeProcessStore,
    private val gradleHeapApplier: ContainerGradleHeapApplier,
    private val prootSeccomp: com.aharou.feature.settings.data.repository.ProotSeccompPolicy
) : CommandEngine {
    /** 容器初始化的实时进度，供所有入口（终端页/AI/后台终端/MCP）共享同一份状态。 */
    /** tawcroot 自检结论（profile.id → 是否可用）：只在第一次选用时探一次，失败后该容器回退 proot。 */
    private val tawcrootState = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    private val _initProgress = MutableStateFlow<ContainerInitState>(ContainerInitState.Idle)
    override val initProgress: StateFlow<ContainerInitState> = _initProgress.asStateFlow()

    /** 串行化容器初始化（含后台 initScope 内的任务创建与执行），避免多入口并发重复解压/配置。 */
    private val initMutex = Mutex()

    /**
     * 容器初始化的独立协程作用域：不随任何页面/调用方取消而中断，
     * 保证退出终端页后初始化仍在后台继续，下次进入可复用或等待其完成。
     */
    private val initScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 当前在途的初始化 job（受 [initMutex] 保护），完成后置 null。 */
    private var initJob: Job? = null

    /** 在途 job 的目标容器 id：换容器时不能复用别人的 job，否则会等错对象再误判未安装。 */
    private var initJobProfileId: String? = null

    /** 本类不持有任何「当前 profile」可变状态；执行路径按自己的 projectPath 现场取局部 profile 往下传。 */
    private val defaultProfile: ContainerProfile get() = profileResolver.defaultProfile()

    /**
     * 当前正在途的凭据请求计数（自定义 credential helper 阻塞等 app 弹窗回填的对数）。
     *
     * 由 [com.aharou.feature.credentials.data.CredentialRequestBridge] 在收到 helper 的 cred-req 时 inc、
     * 写回 cred-resp 时 dec。[launchKillWatchdog] 据此放宽超时——helper 在途时用户的 git 命令是「正等
     * 用户填凭据」而非「卡死」，watchdog 不应按常规超时强杀，详见其改造注释。
     */
    private val credentialPromptInFlight = java.util.concurrent.atomic.AtomicInteger(0)

    /** 凭据请求进入途（bridge 收到 helper 的 cred-req 时调）。 */
    fun incPromptInFlight() { credentialPromptInFlight.incrementAndGet() }

    /** 凭据请求结束途（bridge 写回 cred-resp 时调）。 */
    fun decPromptInFlight() { credentialPromptInFlight.decrementAndGet() }

    /**
     * 原生判断容器内某个命令是否可用：把容器 PATH 逐项映射回宿主文件（rootfs 目录 + aharou 绑定），
     * 省掉「为一个探测跑一整趟 PRoot」。
     *
     * 返回 null 表示判断不了（容器未就绪），调用方必须回退到容器内探测。判「在」可直接采信；
     * 判「不在」在没做过真机对照前不要当结论——那正是容易把已装工具报成缺失的方向。
     */
    fun probeContainerExecutable(name: String): Boolean? {
        if (name.isBlank()) return null
        // 探针不针对具体工作区，用全局默认。
        val profile = defaultProfile
        if (!containerInstaller.isInstalledFor(profile)) return null
        val rootfs = containerInstaller.rootfsDirFor(profile)
        val aharouBin = java.io.File(containerInstaller.aharouDir, "bin")
        return CONTAINER_PATH.split(':').any { dir ->
            val base = if (dir == AHAROU_BIN_DIR) aharouBin else java.io.File(rootfs, dir.trimStart('/'))
            val candidate = java.io.File(base, name)
            candidate.isFile && candidate.canExecute()
        }
    }

    companion object {
        private const val TAG = "LinuxContainerEngine"

        /** 容器内 PATH，与 [buildContainerEnv] 注入的那份保持同源（改这里一处即可）。 */
        private const val CONTAINER_PATH = "/root/.aharou/bin:/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin"

        /** PATH 中来自 aharou 目录绑定的那一段，物理上不在 rootfs 下。 */
        private const val AHAROU_BIN_DIR = "/root/.aharou/bin"

        /** 命令里的 URL 与 scp 形式（https://host、git@host:path），用于提前兑底域名解析。 */
        private val HOST_IN_COMMAND = Regex("""(?:https?://|git@)([A-Za-z0-9][A-Za-z0-9.-]*\.[A-Za-z]{2,})""")

        /**
         * 子进程 stdin 的重定向目标：接空设备，让「按 stdin 是否可读决定行为」的程序立刻拿到 EOF。
         */
        private val STDIN_FROM_DEV_NULL: ProcessBuilder.Redirect =
            ProcessBuilder.Redirect.from(java.io.File("/dev/null"))

        /** 命令默认超时（毫秒）：未显式指定时套用，避免命令卡死时永久占用会话。 */
        const val DEFAULT_TIMEOUT_MS = 120_000L

        /** 命令超时上限（毫秒）：再大的请求也会被钳到此值，防止事实上的“无限等待”。 */
        const val MAX_TIMEOUT_MS = 1_800_000L

        /**
         * 基础包配置版本：改 assets/aharou/provision.sh 时同步 +1，触发设备重跑该脚本（幂等）。
         * 独立于 [ContainerInstaller] 的 rootfs INSTALL_VERSION：rootfs 升级会删掉本标记，
         * 新 rootfs 必然重跑；标记由脚本自身写入，App 端只读它判断完成与否。
         */
        private const val PROVISION_VERSION = "provision-script-v14"
    }

    /** 标记基础包已按 [PROVISION_VERSION] 配置完成（内容为版本号，或用户手动安装的跳过标记），按当前 profile 的 rootfs 目录存放（内置/自定义各自独立）。 */
    /**
     * 命令里出现的域名要先能在容器里解析，否则 git clone 直接报「Could not resolve host」。
     * 站点是用户随手填的（github / cnb.cool / gitcode……），不可能写进默认名单，所以从命令文本里扫。
     */
    private fun ensureHostsForCommand(command: String, profile: ContainerProfile) {
        val hosts = HOST_IN_COMMAND.findAll(command)
            .map { it.groupValues[1].lowercase() }
            .distinct()
            .toList()
        if (hosts.isEmpty()) return
        val isClone = command.contains(" clone ")
        runCatching {
            com.aharou.core.net.GitHubDnsFallback.ensureResolvable(
                containerInstaller.rootfsDirFor(profile),
                hosts,
                forceRefresh = isClone,
            )
        }.onFailure { FileLogger.d(TAG, "域名兑底失败：${it.message}") }
    }

    private fun provisionMarker(profile: ContainerProfile): java.io.File =
        java.io.File(containerInstaller.rootfsDirFor(profile), ".provisioned")

    /**
     * 在容器内流式执行命令：每读到一行就 emit 一个 [CommandEvent.Line]，命令结束 emit
     * [CommandEvent.Exit]。首次调用会触发 rootfs 安装（幂等）。
     *
     * 与 [runCommandSync] 共用同一进程构建逻辑，区别仅在于输出按行实时下发，
     * 让终端能看到执行「过程」而非只有最终结果。
     *
     * [timeoutMs] 为命令最长执行时间（毫秒），默认 [DEFAULT_TIMEOUT_MS]，上限 [MAX_TIMEOUT_MS]。
     * 超时后强制终止子进程并在末尾追加一行超时提示，[CommandEvent.Exit] 退出码记为 null。
     * 由于 readLine 是阻塞读，单靠协程超时无法打断，这里用独立看门狗 destroy 进程来解除阻塞。
     */
    override fun runCommandStream(
        command: String,
        projectPath: String?,
        timeoutMs: Long,
        idleTimeoutMs: Long?
    ): Flow<CommandEvent> = flow {
        // 本次执行用的容器：按工作区覆盖解析（没配覆盖即全局默认）。
        val profile = profileResolver.forWorkspace(projectPath)
        // 未就绪（rootfs 未解压或基础包未配置）时不自动初始化，直接提示用户去终端页完成初始化。
        notReadyHintFor(profile)?.let {
            emit(CommandEvent.Line(it))
            emit(CommandEvent.Exit(null))
            return@flow
        }
        emitAll(streamExecNoInstall(command, projectPath, timeoutMs, profile, idleTimeoutMs))
    }.flowOn(Dispatchers.IO)
    /**
     * 在容器内流式执行命令的「裸」实现：每读到一行就 emit [CommandEvent.Line]，命令结束 emit
     * [CommandEvent.Exit]。**不触发懒安装**（不调 [ensureInstalled]），假定 rootfs 已就绪。
     *
     * 抽出此方法供 [runCommandStream]（先 [ensureInstalled]）与初始化脚本执行（先
     * [ContainerInstaller.installRootfsIfNeed]，不能再触发 ensureInstalled 否则递归）共用，
     * 让初始化也能逐行拿到输出以更新进度。
     *
     * [timeoutMs] 为命令最长执行时间（毫秒），默认 [DEFAULT_TIMEOUT_MS]，上限 [MAX_TIMEOUT_MS]。
     * 超时后强制终止子进程并在末尾追加一行超时提示，[CommandEvent.Exit] 退出码记为 null。
     * 由于 readLine 是阻塞读，单靠协程超时无法打断，这里用独立看门狗 destroy 进程来解除阻塞。
     */
    private fun streamExecNoInstall(
        command: String,
        projectPath: String?,
        timeoutMs: Long,
        profile: ContainerProfile,
        idleTimeoutMs: Long? = null
    ): Flow<CommandEvent> = flow {
        val effectiveTimeout = timeoutMs.coerceIn(1L, MAX_TIMEOUT_MS)
        val effectiveIdle = idleTimeoutMs?.coerceIn(1L, MAX_TIMEOUT_MS)
        FileLogger.d(TAG, "执行命令(流式) cwd=$projectPath profile=${profile.id} timeout=${effectiveTimeout}ms idle=${effectiveIdle}ms: ${sanitizeCommandForLog(command)}")
        // 先记下当前已有的子进程，启动后取差集：这是不依赖 Process.pid() 的兜底定位手段
        val childrenBefore = ProcessIdentity.childPids()
        // 名额在 startContainerProcess 内申请：排队发生在进程启动之前，所以不计入 timeout/idle 计时。
        val started = startContainerProcess(command, projectPath, profile)
        try {
            val process = started.process
            val identity = ProcessIdentity.capture(process)
                ?: ProcessIdentity.childPids().minus(childrenBefore).minOrNull()?.let { ProcessIdentity.Handle(it, null) }
            identity?.let { runtimeProcessStore.record(it.pid, it.startTimeTicks, command) }
            // 排过队就明说一句：这句会随输出进最终结果，免得模型以为命令本身慢。
            started.queueNotice?.let { emit(CommandEvent.Line(it)) }
            val timedOut = AtomicBoolean(false)
            val lastProgressAt = java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis())
            // 看门狗跑在独立 scope（独立 Job）上：若放进包裹 emit 的 coroutineScope 里，emit 的
            // Job 与 flow 收集者不一致会触发「Flow invariant is violated」。这里仅用它在超时时杀进程。
            val watchScope = CoroutineScope(Dispatchers.IO + Job())
            val watchdog = ContainerCommandWatchdog.launch(
                watchScope,
                process,
                identity,
                effectiveTimeout,
                timedOut,
                command,
                credentialPromptInFlight,
                runtimeProcessStore,
                effectiveIdle,
                lastProgressAt,
            )
            // 取消监听挂在当前 job 下、用 awaitCancellation 挂起：父 job 一取消它就立刻走到 finally。
            // 不能用 invokeOnCompletion——默认重载只在 job 完成时回调，而命令卡在阻塞的 readLine 上时
            // 协程不响应取消、job 停在 cancelling 永不完成，钩子便永远不触发、进程也就杀不掉。
            val processKiller = CoroutineScope(currentCoroutineContext()).launch {
                try {
                    awaitCancellation()
                } finally {
                    if (process.isAlive) {
                        FileLogger.i(TAG, "命令被取消，终止进程: ${sanitizeCommandForLog(command)}")
                        terminateTree(process, identity, command)
                    }
                }
            }
            val reader = BoundedLineReader(InputStreamReader(process.inputStream))
            var emittedLines = 0
            try {
                while (true) {
                    val line = reader.readLine() ?: break
                    lastProgressAt.set(System.currentTimeMillis())
                    emittedLines++
                    emit(CommandEvent.Line(if (line.truncated) "${line.text}\n$LINE_TRUNCATED_NOTE" else line.text))
                }
                val exitCode = process.waitFor()
                watchdog.cancel()
                processKiller.cancel()
                if (timedOut.get()) {
                    FileLogger.w(TAG, "命令超时(${effectiveTimeout}ms)已终止: ${sanitizeCommandForLog(command)}")
                    emit(CommandEvent.Line(timeoutNotice(effectiveTimeout, emptyOutput = emittedLines == 0)))
                    emit(CommandEvent.Exit(null))
                } else {
                    if (exitCode != 0) FileLogger.w(TAG, "命令退出码=$exitCode: ${sanitizeCommandForLog(command)}")
                    else FileLogger.v(TAG, "命令完成(退出码 0): ${sanitizeCommandForLog(command)}")
                    emit(CommandEvent.Exit(exitCode))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 取消后管道关闭也会抛 IOException，先确认协程是否已取消，别把取消当普通错误吞掉。
                currentCoroutineContext().ensureActive()
                // 看门狗超时 destroy 进程会关闭 stdout 管道，使阻塞中的 readLine 抛 IOException
                //（而非返回 null）。若不在此吸收，异常会让 flow 异常终止、CommandEvent.Exit 不再 emit，
                // 上层 executeStream 的 collect 随即中断，已逐行展示给用户的输出在最终 ToolResult 里丢失。
                // 故此处按是否超时分流：超时则 emit 超时提示 + Exit(null)，保留已 emit 的各行；
                // 非 IO 异常也转成一行提示 + Exit，避免 flow 异常终止丢掉已输出内容。
                watchdog.cancel()
                if (timedOut.get()) {
                    FileLogger.w(TAG, "命令超时(${effectiveTimeout}ms)已终止(readLine 异常): ${sanitizeCommandForLog(command)}", e)
                    emit(CommandEvent.Line(timeoutNotice(effectiveTimeout, emptyOutput = emittedLines == 0)))
                    emit(CommandEvent.Exit(null))
                } else {
                    FileLogger.e(TAG, "命令读输出异常(已保留此前输出): ${sanitizeCommandForLog(command)}", e)
                    emit(CommandEvent.Line("[命令执行异常：${e.message}]"))
                    emit(CommandEvent.Exit(null))
                }
            } finally {
                // 协程取消（用户离开页面等）时确保子进程被回收，避免泄漏
                processKiller.cancel()
                watchdog.cancel()
                watchScope.cancel()
                runCatching { reader.close() }
                terminateTree(process, identity, command)
            }
        } finally {
            // 取消、超时、读输出异常都要走到：名额漏放会让后续命令白白多排一次队。
            started.release()
        }
    }.flowOn(Dispatchers.IO)

    /**
     * 在容器内同步执行命令并返回输出。首次调用会触发 rootfs 安装（幂等）。
     *
     * [timeoutMs] 为命令最长执行时间（毫秒），默认 [DEFAULT_TIMEOUT_MS]，上限 [MAX_TIMEOUT_MS]。
     * 超时后强制终止子进程，返回已收集到的部分输出并在末尾追加超时提示。
     */
    override suspend fun runCommandSync(
        command: String,
        projectPath: String?,
        timeoutMs: Long
    ): String = withContext(Dispatchers.IO) {
        val profile = profileResolver.forWorkspace(projectPath)
        // 未就绪时不自动初始化，直接返回引导文案，由用户去终端页完成初始化。
        notReadyHintFor(profile)?.let { return@withContext it }
        execCaptured(command, projectPath, timeoutMs, profile).output
    }

    /**
     * 同 [runCommandSync]，但一并返回退出码（超时/异常时为 null）。供需要据退出码判成败的调用方
     * 使用——如 git 写操作：git 非零退出码并非进程崩溃，[runCommandSync] 仅返回文本会让上层误报成功。
     */
    override suspend fun runCommandSyncWithExit(
        command: String,
        projectPath: String?,
        timeoutMs: Long
    ): CommandResult = withContext(Dispatchers.IO) {
        val profile = profileResolver.forWorkspace(projectPath)
        // 未就绪时不自动初始化，直接返回引导文案，由用户去终端页完成初始化。
        notReadyHintFor(profile)?.let { return@withContext CommandResult(it, null) }
        val r = execCaptured(command, projectPath, timeoutMs, profile)
        CommandResult(r.output, r.exitCode, r.truncated)
    }

    /** 一次容器内执行的内部结果：限幅后的完整输出 + 退出码（超时/异常时为 null）。 */
    internal data class ExecResult(val output: String, val exitCode: Int?, val truncated: Boolean = false)

    /**
     * 仅在容器已就绪（rootfs 已安装）时执行命令；不会触发 rootfs 解压。
     *
     * 供只读工具做性能增强使用：例如 search 可优先用 rg，但不能因为一次自动批准的搜索
     * 隐式解压容器或联网安装环境。未安装时返回 null。
     */
    override suspend fun runCommandSyncIfReady(
        command: String,
        projectPath: String?,
        timeoutMs: Long
    ): CommandResult? {
        val profile = profileResolver.forWorkspace(projectPath)
        if (!containerInstaller.isInstalledFor(profile)) return null
        val result = execCaptured(command, projectPath, timeoutMs, profile)
        return CommandResult(result.output, result.exitCode, result.truncated)
    }

    override suspend fun runCommandSyncUnbounded(
        command: String,
        projectPath: String?,
        timeoutMs: Long
    ): CommandResult = withContext(Dispatchers.IO) {
        val profile = profileResolver.forWorkspace(projectPath)
        notReadyHintFor(profile)?.let { return@withContext CommandResult(it, null) }
        val r = execCaptured(command, projectPath, timeoutMs, profile, unbounded = true)
        CommandResult(r.output, r.exitCode, r.truncated)
    }

    /**
     * 在容器内同步执行命令并捕获输出。**假定 rootfs 已安装**（不做懒安装/配置），
     * 供 [runCommandSync]（先 [ensureInstalled]）与初始化脚本执行（先 [installRootfsIfNeed]）复用，
     * 避免配置流程反向触发 [ensureInstalled] 形成递归。
     *
     * [timeoutMs] 为命令最长执行时间（毫秒），钳到 [MAX_TIMEOUT_MS]。超时则强杀进程，
     * 返回已收集的部分输出并在末尾追加超时提示，[ExecResult.exitCode] 记为 null。
     */
    internal suspend fun execCaptured(
        command: String,
        projectPath: String?,
        timeoutMs: Long,
        profile: ContainerProfile,
        unbounded: Boolean = false, seccompOverride: Boolean? = null
    ): ExecResult = withContext(Dispatchers.IO) {
        try {
            val effectiveTimeout = timeoutMs.coerceIn(1L, MAX_TIMEOUT_MS)
            FileLogger.d(TAG, "执行命令(同步) cwd=$projectPath profile=${profile.id} timeout=${effectiveTimeout}ms: ${sanitizeCommandForLog(command)}")
            val childrenBefore = ProcessIdentity.childPids()
            // 名额在 startContainerProcess 内申请：排队发生在进程启动之前，所以不计入 effectiveTimeout。
            val started = startContainerProcess(command, projectPath, profile, seccompOverride)
            try {
                val process = started.process
                val identity = ProcessIdentity.capture(process)
                    ?: ProcessIdentity.childPids().minus(childrenBefore).minOrNull()?.let { ProcessIdentity.Handle(it, null) }
                identity?.let { runtimeProcessStore.record(it.pid, it.startTimeTicks, command) }
                val timedOut = AtomicBoolean(false)
                // 取消监听挂在当前 job 下、用 awaitCancellation 挂起：父 job 一取消它就立刻走到 finally。
                // 不能用 invokeOnCompletion——默认重载只在 job 完成时回调，而命令卡在阻塞的 readLine 上时
                // 协程不响应取消、job 停在 cancelling 永不完成，钩子便永远不触发、进程也就杀不掉。
                val processKiller = CoroutineScope(currentCoroutineContext()).launch {
                    try {
                        awaitCancellation()
                    } finally {
                        if (process.isAlive) {
                            FileLogger.i(TAG, "命令被取消，终止进程: ${sanitizeCommandForLog(command)}")
                            terminateTree(process, identity, command)
                        }
                    }
                }

                // 限幅累积：超大输出只保留开头+结尾，避免撑爆内存与模型上下文。
                // 不限幅模式（unbounded）保留连续开头、到 MAX_UNBOUNDED_CHARS 为止，
                // 超限即停止并置 truncated（调用方如 git 据此提示「输出过大」）。
                val output = if (unbounded) BoundedOutput.hardCapped(MAX_UNBOUNDED_CHARS) else BoundedOutput()
                // 看门狗与读循环并发：超时则 destroy 进程，使阻塞的 readLine 立即返回 null 退出循环。
                var exitCode: Int? = null
                try {
                    coroutineScope {
                        val watchdog = ContainerCommandWatchdog.launch(
                            this, process, identity, effectiveTimeout, timedOut, command, credentialPromptInFlight, runtimeProcessStore
                        )
                        val reader = BoundedLineReader(InputStreamReader(process.inputStream))
                        try {
                            while (true) {
                                val line = reader.readLine() ?: break
                                output.append(if (line.truncated) "${line.text}\n$LINE_TRUNCATED_NOTE" else line.text)
                                output.append("\n")
                            }
                            exitCode = process.waitFor()
                        } finally {
                            watchdog.cancel()
                            runCatching { reader.close() }
                        }
                    }
                } finally {
                    processKiller.cancel()
                    terminateTree(process, identity, command)
                }

                // 是否一个字都没输出要在拼排队说明之前判定，否则说明本身会把「空输出」抹掉。
                val emptyOutput = output.totalChars == 0L
                if (timedOut.get()) {
                    FileLogger.w(TAG, "命令超时(${effectiveTimeout}ms)已终止: ${sanitizeCommandForLog(command)}")
                    output.append(timeoutNotice(effectiveTimeout, emptyOutput))
                    output.append("\n")
                } else {
                    FileLogger.v(TAG, "命令完成(退出码 $exitCode，输出 ${output.totalChars} 字符): ${sanitizeCommandForLog(command)}")
                }
                // 排队说明放最后：它解释「为什么慢」，跟在输出后面读起来最自然，也不影响退出码位置。
                started.queueNotice?.let {
                    output.append(it)
                    output.append("\n")
                }
                ExecResult(output.build(), if (timedOut.get()) null else exitCode, output.truncated)
            } finally {
                // 取消、超时、读输出异常都要走到：名额漏放会让后续命令白白多排一次队。
                started.release()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            FileLogger.e(TAG, "执行命令异常: ${sanitizeCommandForLog(command)}", e)
            ExecResult("Error: ${e.message}", null)
        }
    }

    /**
     * 启动看门狗：等待 [timeoutMs] 后若进程仍存活，则标记超时并优雅→强制终止，借此解除
     * 调用方阻塞中的 readLine。返回的 [Job] 由调用方在正常结束时 cancel 掉。
     *
     * **凭据弹窗在途时暂停**：到点若 [credentialPromptInFlight] > 0（自定义 git credential helper
     * 正阻塞等 app 弹窗回填用户的凭据请求），watchdog 不杀——这条 git 命令是「正等用户填凭据」
     * 而非「卡死」，按常规超时强杀会让用户离开几分钟回来发现推送已失败、得重来。改为每轮重查：
     * 在途则宽限一段（1min）再查，直至不在途才杀；绝对上限 [MAX_TIMEOUT_MS]（30min）即便在途
     * 也兜底杀，避免事实无限等待。终端 PTY 路径不经 watchdog（[TerminalSessionManager] 裸 tty），天然最耐等。
     */
    private fun terminateTree(process: Process, identity: ProcessIdentity.Handle?, command: String) {
        ContainerCommandWatchdog.terminateTree(process, identity, command, runtimeProcessStore)
    }

    /**
     * 超时提示行（拼进输出，喂回模型/展示给用户）。
     *
     * 一个字都没输出就超时要额外点一句：命令多半不是「算得慢」，而是卡在等输入 / 等一个已经退出的
     * 管道对端（`yes x | head` 这类），或者启动阶段就没起来。只说「超时」模型会以为是命令太重。
     */
    private fun timeoutNotice(timeoutMs: Long, emptyOutput: Boolean): String {
        val base = "[命令执行超时：超过 ${timeoutMs}ms 已被强制终止]"
        if (!emptyOutput) return base
        return "$base\n[提示：整段时间没有任何输出，更可能卡在等输入 / 等管道对端（如 `yes | head` 这类管道），而不是真的在计算]"
    }

    /**
     * 启动进程。rootfs/proot 安装就绪则用 PRoot 进入容器；
     * 否则回退到 Android 原生 shell（rootfs 缺失时的兜底）。
     *
     * 起进程前先向 [ContainerProcessBudget] 申请并发名额：名额不足时在这里排队（永不拒绝、
     * 也不影响命令自身超时）。启动失败当场释放，成功则交给调用方在进程收尾时释放。
     */
    private suspend fun startContainerProcess(
        command: String,
        projectPath: String?,
        profile: ContainerProfile,
        seccompOverride: Boolean? = null
    ): AdmittedProcess {
        // 域名兜底要联网，不占进程名额，放在申请之前，免得白占一个名额等 DNS。
        ensureHostsForCommand(command, profile)
        val slot = ContainerProcessBudget.acquire(TAG)
        try {
            val processBuilder = if (containerInstaller.isInstalledFor(profile)) {
                buildProcessBuilder(buildProotInvocation(command, projectPath, profile, seccompOverride))
            } else {
                FileLogger.w(TAG, "PRoot 未安装，回退到原生 shell")
                buildNativeProcess(command, projectPath)
            }

            // Redirect stderr to stdout so we capture everything in one stream
            processBuilder.redirectErrorStream(true)
            processBuilder.redirectInput(STDIN_FROM_DEV_NULL)
            // 在真正 fork 的线程上临时解除 SIGPIPE 阻塞，否则子进程继承掩码，管道命令会挂到超时。
            return AdmittedProcess(SigpipeGuard.withSigpipeUnblocked { processBuilder.start() }, slot)
        } catch (t: Throwable) {
            // 进程没起来就没有占位，名额当场还回去（finally 只覆盖已启动的进程）。
            slot.release()
            throw t
        }
    }

    /** 容器是否已安装就绪（按全局默认 profile；带工作区的判断走 [ContainerProfileResolver.forWorkspace]）。 */
    override fun isContainerInstalled(): Boolean = containerInstaller.isInstalledFor(defaultProfile)

    /** 按指定 profile 判断 rootfs 是否已解压就绪（工作区覆盖到自定义容器时用）。 */
    fun isInstalledFor(profile: ContainerProfile): Boolean = containerInstaller.isInstalledFor(profile)

    /**
     * 终端 PTY 该用哪个容器：与 [buildProotInvocation] 同源（工作区覆盖优先）。
     * 供 [com.aharou.feature.terminal.domain.TerminalSessionManager] 先按它安装、再按它选 shell。
     */
    fun profileForTerminal(projectPath: String?): ContainerProfile = profileResolver.forWorkspace(projectPath)

    /**
     * 基础包是否已配置完成（按全局默认 profile 的标记）。首次进入终端时由初始化菜单
     * （assets/aharou/provision.sh）引导安装，完成后脚本写标记；未完成时不影响进入 shell。
     */
    override fun isProvisioned(): Boolean = isProvisionedFor(defaultProfile)

    /** 按指定 profile 判断基础包配置是否完成（[defaultShell] 据此选 bash/sh）。 */
    fun isProvisionedFor(profile: ContainerProfile): Boolean {
        val marker = provisionMarker(profile)
        return marker.exists() && marker.readText().trim() == PROVISION_VERSION
    }

    /**
     * 容器未就绪（rootfs 未解压）时返回引导文案，就绪返回 null。
     * 命令执行入口据此不自动初始化、直接失败并引导用户去终端页完成初始化。
     */
    override fun notReadyHint(): String? = notReadyHintFor(defaultProfile)

    /** 按指定 profile 判断容器是否就绪（MCP 按运行时容器启动前检查用）。 */
    fun notReadyHintFor(profile: ContainerProfile): String? {
        if (containerInstaller.isInstalledFor(profile)) return null
        val fallback = defaultProfile
        // 覆盖到未安装的自定义容器时必须点名：笼统的「去终端页完成初始化」会把用户引到
        // 只装全局默认容器的路径上，照做也解决不了这个工作区的问题。
        return if (profile.id == fallback.id) {
            context.getString(R.string.container_not_ready_hint)
        } else {
            context.getString(R.string.container_not_ready_hint_profile, profile.name, fallback.name)
        }
    }

    /**
     * 容器默认命令 shell：优先用 profile 指定的 [ContainerProfile.shellPath]；未指定时
     * 按 provision 状态选 `/bin/bash`（脚本已安装 bash）或 `/bin/sh`。
     */
    override fun defaultShell(): String = defaultShellFor(defaultProfile)

    /**
     * 按指定 profile 选 shell（规则同 [defaultShell]）；执行路径传自己的局部 profile 进来。
     * 公开给终端会话：交互 shell 与 proot 启动必须用同一个 profile 选出的 shell。
     */
    fun defaultShellFor(profile: ContainerProfile): String {
        profile.shellPath?.takeIf { it.isNotBlank() }?.let { return it }
        return if (isProvisionedFor(profile)) "/bin/bash" else "/bin/sh"
    }

    /**
     * 幂等地确保容器可用：解压 rootfs/proot（首次耗时）。所有容器（内置/自定义）一致——
     * 基础工具安装不在此阶段自动执行，由进入终端时的初始化菜单（assets/aharou/provision.sh）
     * 引导用户选择，装包失败也不阻塞进入 shell。
     * 仅由终端页（[TerminalSessionManager]）作为唯一初始化入口调用；命令执行入口不再自动触发。
     *
     * 耗时初始化（解压）在引擎级 [initScope] 中执行，不随调用方（终端页 viewModelScope）
     * 取消而中断——退出终端页后初始化仍在后台继续，下次进入可复用同一 job 或等待其完成。
     * 全程通过 [initProgress] 上报阶段进度。rootfs 解压失败时置 [ContainerInitState.Failed]
     * 并抛异常（不静默置 Ready），让终端页进入失败态、可重试。
     */
    override suspend fun ensureInstalled() {
        // 无工作区参数：始终初始化全局默认容器。
        ensureInstalledFor(defaultProfile)
    }

    /**
     * 按指定容器幂等初始化——工作区覆盖到自定义容器时，终端页要装的是那个容器而不是全局默认，
     * 否则终端永远回退到默认容器（覆盖形同虚设）。
     *
     * 耗时的解压仍在引擎级 [initScope] 里跑，不随调用方取消而中断，语义同 [ensureInstalled]。
     */
    /**
     * 首次选用 tawcroot 时跑一条 `true` 自检；失败就记下结论，该容器此后的所有命令都回退 proot。
     *
     * 光有二进制不够：seccomp 路径翻译在某些 ROM 上就是跑不动，而失败发生在命令层，
     * 用户看到只会是「容器 shell 起不来」。自检把这个问题提前到进入终端之前。
     */
    private suspend fun ensureTawcrootProbed(profile: ContainerProfile) {
        if (ContainerRuntime.of(profile.runtime) != ContainerRuntime.TAWCROOT) return
        if (!containerInstaller.tawcrootBin.isFile || tawcrootState.containsKey(profile.id)) return
        val ok = runCatching { execCaptured("true", null, 8_000, profile) }.getOrNull()?.exitCode == 0
        tawcrootState[profile.id] = ok
        FileLogger.i(TAG, "tawcroot 自检${if (ok) "通过" else "失败，该容器回退 proot"}")
    }

    suspend fun ensureInstalledFor(profile: ContainerProfile) {
        val startedAt = System.currentTimeMillis()
        FileLogger.i(
            TAG,
            "ensureInstalled 开始：profile=${profile.id}(${profile.name}) mode=${profile.mode} " +
                "已安装=${containerInstaller.isInstalledFor(profile)}"
        )
        // 每次进入终端页前确保提取最新的内置文档
        containerInstaller.extractDocs()
        if (containerInstaller.isInstalledFor(profile)) {
            // 旧 rootfs（如已导入的 Ubuntu 26.04）不会重新解压，这里兜底巡检修复已知兼容性问题
            containerInstaller.repairRootfsCompatibility(containerInstaller.rootfsDirFor(profile))
            ensureTawcrootProbed(profile)
            _initProgress.value = ContainerInitState.Ready
            refreshContainerHome(profile)
            detectAndCacheOsIfNeeded(profile)
            prootSeccomp.onContainerReady(profile, containerOsDetector.cachedOs(profile.id)) { runSeccompProbe(profile, it) }
            FileLogger.i(TAG, "ensureInstalled 完成（快路径，耗时 ${System.currentTimeMillis() - startedAt}ms）")
            logContainerDiagnostics("ensureInstalled 快路径", profile)
            return
        }
        // 启动或复用后台初始化 job；initMutex 只保护 job 的创建/复用，真正的耗时工作在 initScope 里跑。
        val job = initMutex.withLock {
            val existing = initJob
            if (existing == null || !existing.isActive || initJobProfileId != profile.id) {
                FileLogger.i(TAG, "创建后台初始化任务：profile=${profile.id}")
                initJob = initScope.launch { doInit(profile) }
                initJobProfileId = profile.id
            } else {
                FileLogger.i(TAG, "复用进行中的后台初始化任务：profile=${profile.id}")
            }
            initJob!!
        }
        // 后台 job 内部抛出的异常不会由 join 重新抛出，这里挂完成回调记录下来，
        // 避免“日志断在开始安装”后就没了下文。
        job.invokeOnCompletion { cause ->
            if (cause != null) FileLogger.e(TAG, "后台初始化任务异常结束：profile=${profile.id}", cause)
        }
        // 等待完成；若调用方（终端页）被取消，join 抛 CancellationException，但后台 job 继续执行。
        job.join()
        if (containerInstaller.isInstalledFor(profile)) {
            ensureTawcrootProbed(profile)
            _initProgress.value = ContainerInitState.Ready
            refreshContainerHome(profile)
            detectAndCacheOsIfNeeded(profile)
            prootSeccomp.onContainerReady(profile, containerOsDetector.cachedOs(profile.id)) { runSeccompProbe(profile, it) }
            FileLogger.i(TAG, "ensureInstalled 完成（耗时 ${System.currentTimeMillis() - startedAt}ms）")
            logContainerDiagnostics("ensureInstalled 完成后", profile)
        } else {
            val reason = (_initProgress.value as? ContainerInitState.Failed)?.reason
                ?: "容器未安装（缺少 rootfs/proot）"
            FileLogger.e(TAG, "ensureInstalled 失败：$reason（profile=${profile.id}）")
            logContainerDiagnostics("ensureInstalled 失败", profile)
            _initProgress.value = ContainerInitState.Failed(reason)
            throw IllegalStateException(reason)
        }
    }

    /**
     * dump 一次容器运行环境（rootfs / proot 二进制 / 初始化脚本 / 磁盘空间）到日志；实现见
     * [dumpContainerDiagnostics]（独立文件，避免本类超过单文件行数门禁）。
     */
    fun logContainerDiagnostics(reason: String, profile: ContainerProfile = defaultProfile) {
        dumpContainerDiagnostics(containerInstaller, profile, reason)
    }

    /** 瞬时失败自动重试一次；确定性失败（布局缺失、磁盘不足）不重试，判定见 [com.aharou.core.pure.isRetryableInitFailure]。 */
    private suspend fun doInit(profile: ContainerProfile) = retryInit {
        containerInstaller.installRootfsIfNeed(profile) { _initProgress.value = it }
    }

    /** 查容器内 $HOME 并缓存到 [com.aharou.feature.workspace.domain.PathHomeResolver]，供各工具展开 ~。 */
    private suspend fun refreshContainerHome(profile: ContainerProfile) {
        runCatching {
            val result = execCaptured("echo \$HOME", projectPath = null, timeoutMs = 3000, profile = profile)
            val home = result.output.trim().ifEmpty { null }
            if (home != null) pathHomeResolver.containerHome = home
        }.onFailure { FileLogger.w(TAG, "查容器 \$HOME 失败", it) }
    }

    /**
     * 容器首次运行后识别系统类型（读 /etc/os-release 的 ID 字段）并写入缓存；
     * 已有缓存或识别失败跳过，下次运行再试。远程 SSH 无本地 rootfs，不检测。
     */
    private suspend fun detectAndCacheOsIfNeeded(profile: ContainerProfile) {
        if (profile.mode == ExecutionMode.REMOTE_SSH) return
        if (containerOsDetector.cachedOs(profile.id) != null) return
        runCatching {
            val result = execCaptured(
                "if [ -f /etc/os-release ]; then . /etc/os-release 2>/dev/null; echo \"\$ID\"; fi",
                projectPath = null,
                timeoutMs = 3000,
                profile = profile
            )
            val osId = result.output.trim().lowercase().ifBlank { null }
            if (osId != null && result.exitCode == 0) {
                containerOsDetector.cacheOs(profile.id, osId)
                FileLogger.i(TAG, "容器系统识别: ${profile.id} -> $osId")
            }
        }.onFailure { FileLogger.w(TAG, "容器系统识别失败: ${profile.id}", it) }
    }

    /**
     * 以长驻进程方式在容器内执行命令（如 `sshd -D`）。调用前需保证容器已安装。
     * 与 [runCommandStream] 不同，这里不读取/消费输出流，由调用方决定如何处理（通常丢弃）。
     */
    fun startProotProcess(command: String, projectPath: String?, profile: ContainerProfile? = null): Process {
        val pb = buildProcessBuilder(if (profile == null) buildProotInvocation(command, projectPath) else buildProotInvocation(command, projectPath, profile))
        pb.redirectErrorStream(true)
        pb.redirectInput(STDIN_FROM_DEV_NULL)
        return SigpipeGuard.withSigpipeUnblocked { pb.start() }
    }

    /**
     * 以长驻进程方式在容器内启动一个程序并保留**分离的** stdin/stdout/stderr，供调用方
     * 双向流式通信（如 MCP stdio server：往 stdin 写 JSON-RPC、从 stdout 读 JSON-RPC）。
     *
     * 与 [startProotProcess] 的关键区别：**不** redirectErrorStream，stderr 独立保留，
     * 保证 stdout 是干净的协议流（server 的日志走 stderr，不会污染 JSON-RPC）。
     *
     * [program] 为容器内可执行文件名/路径（如 `npx`），[programArgs] 为其参数，二者经
     * `/bin/sh -c 'exec "$0" "$@"'` 逐项透传，避免 shell 引号/转义问题。[extraEnv] 叠加到
     * 容器默认环境（覆盖同名项）。调用前需保证容器已安装（[ensureInstalled]）。
     */
    fun startStdioProcess(
        program: String,
        programArgs: List<String>,
        projectPath: String?,
        extraEnv: Map<String, String> = emptyMap(),
        profile: ContainerProfile? = null,
        inheritUserConfig: Boolean = true,
        workingDir: String? = null
    ): Process {
        val invocation = buildStdioInvocation(program, programArgs, projectPath, extraEnv, profile ?: profileResolver.forWorkspace(projectPath), inheritUserConfig, workingDir)
        val pb = buildProcessBuilder(invocation)
        // 刻意不 redirectErrorStream：stdout 留给 JSON-RPC，stderr 由调用方单独消费。
        // 同样刻意不重定向 stdin：这里的 stdin 就是 JSON-RPC 的请求通道，接 /dev/null 会让 server 立刻收到 EOF 退出。
        return SigpipeGuard.withSigpipeUnblocked { pb.start() }
    }

    /** 同 [startStdioProcess]，额外把进程身份登记进 [RuntimeProcessStore]：App 被系统杀掉后，
     *  残留的语言服务器进程才能被辨认回收；[tag] 写入账本，调用方按前缀区分归属。 */
    fun startTrackedStdioProcess(
        program: String,
        programArgs: List<String>,
        projectPath: String?,
        tag: String,
        extraEnv: Map<String, String> = emptyMap(),
        profile: ContainerProfile? = null,
        inheritUserConfig: Boolean = true,
        workingDir: String? = null
    ): TrackedStdioProcess {
        val effectiveProfile = profile ?: profileResolver.forWorkspace(projectPath)
        val childrenBefore = ProcessIdentity.childPids()
        val process = startStdioProcess(program, programArgs, projectPath, extraEnv, effectiveProfile, inheritUserConfig, workingDir)
        val identity = ProcessIdentity.capture(process)
            ?: ProcessIdentity.childPids().minus(childrenBefore).minOrNull()?.let { ProcessIdentity.Handle(it, null) }
        identity?.let { runtimeProcessStore.record(it.pid, it.startTimeTicks, tag) }
        return TrackedStdioProcess(process, identity?.pid) { runtimeProcessStore.clear(it) }
    }

    /**
     * 构造「在容器内直接 exec 某程序（保留分离流）」的 PRoot 调用。
     * 用 `sh -c 'exec "$0" "$@"' program arg1 arg2 …` 把参数原样交给 execvp，规避引号问题。
     */
    private fun buildStdioInvocation(
        program: String,
        programArgs: List<String>,
        projectPath: String?,
        extraEnv: Map<String, String>,
        profile: ContainerProfile,
        inheritUserConfig: Boolean,
        workingDir: String? = null
    ): ProotInvocation {
        val argv = buildBaseProotArgv(projectPath, profile, inheritUserConfig, workingDir)
        if (argv.contains("--")) argv.addAll(listOf(program) + programArgs) else {
            argv.add("/bin/sh"); argv.add("-c"); argv.add("exec \"\$0\" \"\$@\""); argv.add(program); argv.addAll(programArgs)
        }
        return ProotInvocation(argv, prootSeccomp.withPolicy(buildContainerEnv(profile, inheritUserConfig) + profile.env + extraEnv, profile.id))
    }

    /**
     * 构造进入容器执行 [command] 的完整 PRoot 调用（argv + env）。
     * 暴露给终端会话：Termux TerminalSession 需要把可执行文件与参数分开传入。
     */
    fun buildProotInvocation(command: String, projectPath: String?): ProotInvocation =
        buildProotInvocation(command, projectPath, profileResolver.forTerminal(projectPath))

    internal fun buildProotInvocation(command: String, projectPath: String?, profile: ContainerProfile): ProotInvocation =
        buildProotInvocation(command, projectPath, profile, seccompOverride = null)

    private fun buildProotInvocation(
        command: String, projectPath: String?, profile: ContainerProfile, seccompOverride: Boolean?
    ): ProotInvocation {
        val argv = buildBaseProotArgv(projectPath, profile)
        if (argv.contains("--")) argv.addAll(listOf(defaultShellFor(profile), "-c", command)) else {
            argv.add(defaultShellFor(profile)); argv.add("-c"); argv.add(command)
        }
        return ProotInvocation(argv, prootSeccomp.withPolicy(buildContainerEnv(profile) + profile.env, profile.id, seccompOverride))
    }

    /**
     * 构造 PRoot 调用的公共前缀 argv：proot 二进制 + rootfs + 标准绑定 + 伪 root + 工作区绑定，
     * 但**不含**最终的客户机命令（由各调用方自行追加 `/bin/sh -c …` 或 `exec` 形式）。
     */
    private fun buildBaseProotArgv(
        projectPath: String?,
        profile: ContainerProfile,
        inheritUserConfig: Boolean = true,
        workingDir: String? = null
    ): MutableList<String> {
        // 实验性 tawcroot：profile 选了它、且二进制真在，才走这条路；否则一律 proot。
        if (ContainerRuntime.of(profile.runtime) == ContainerRuntime.TAWCROOT && containerInstaller.tawcrootBin.isFile && tawcrootState[profile.id] != false) return buildTawcrootPrefix(context, containerInstaller, projectPath, profile, workingDir)
        val rootfs = containerInstaller.rootfsDirFor(profile).absolutePath
        val prootBin = containerInstaller.prootBin.absolutePath
        if (!containerInstaller.prootBin.exists()) {
            // 不可能缺失除非打包配置回退：jniLibs sourceSet 或 packaging.jniLibs.useLegacyPackaging
            // 丢了，此时 nativeLibraryDir 为空，proot 报 ENOENT 而看不出真因。
            FileLogger.e(TAG, "proot 不在 nativeLibraryDir：$prootBin（检查 jniLibs 与 useLegacyPackaging）")
        }
        val argv = mutableListOf(
            prootBin,
            "-r", rootfs,
            "-b", "/dev",
            "-b", "/proc",
            "-b", "/sys",
            "-b", "/system",  // 绑定 /system 让宿主动态库可用
            "-0"              // 伪 root，apk 等需要
        )

        // 把当前工作区目录绑定到容器内 ~/workspace（即 /root/workspace），使命令与文件工具作用于同一目录
        if (projectPath != null) {
            argv.add("-b")
            argv.add("$projectPath:/root/workspace")
            argv.add("-w")
            argv.add(workingDir ?: "/root/workspace")
        } else if (workingDir != null) {
            // 插件进程不需要工作区绑定，只把 cwd 指向自己的安装目录。
            argv.add("-w")
            argv.add(workingDir)
        }

        if (inheritUserConfig) argv.addAll(containerUserBindings(context, containerInstaller))

        // profile 的额外绑定与参数：内置与导入容器默认也在此注入（见 ContainerProfile.DEFAULT_PROOT_ARGS），
        // 与用户手动添加同一条路径，保证参数落在 argv 末尾。
        for (b in profile.extraBindings) {
            // 非法绑定必须在进 argv 之前挡掉：proot 会因它启动失败、整个会话起不来，
            // 而用户看不出是哪条挂载闯的祸（存量配置里可能留着历史版本的越界路径）。
            val error = ContainerProfile.validateBinding(b)
            if (error == null) {
                argv.add("-b")
                argv.add(b)
            } else {
                FileLogger.w(TAG, "忽略非法挂载绑定 $b：$error")
            }
        }
        argv.addAll(profile.extraArgs)
        gradleHeapApplier.apply(profile)
        return argv
    }

    /** 容器内进程的标准环境变量（proot loader / 动态库 / PATH / HOME 等）。 */
    private fun buildContainerEnv(profile: ContainerProfile, inheritUserConfig: Boolean = true): Map<String, String> {
        // 每个容器用自己 rootfs 下的 /tmp：镜像自带该目录，但重置/删除别的容器不该影响本容器，
        // 且 proot 要求 PROOT_TMP_DIR 已存在，故启动前确保建好（同 -b 源路径的处理）。
        val tmpDir = containerInstaller.prootTmpDirFor(profile).apply { mkdirs() }
        // github.com 被 DNS 污染时注入 /etc/hosts 兜底，否则容器内 git 一律报「Could not resolve host」；
        // resolv.conf 只在「跟随系统」模式下刷（换 WiFi / 挂代理后宿主 DNS 会变），固定 DNS 的不碰。
        com.aharou.core.net.GitHubDnsFallback.ensureResolvable(containerInstaller.rootfsDirFor(profile))
        containerInstaller.refreshSystemDns(containerInstaller.rootfsDirFor(profile))
        return mapOf(
            // Android proot 必需的环境变量
            "PROOT_TMP_DIR" to tmpDir.absolutePath, // Android 没有 /tmp
            // Termux proot 的 loader 分离，必须用 PROOT_LOADER/_32 指向，否则无法注入子进程而起不来。
            "PROOT_LOADER" to containerInstaller.prootLoader.absolutePath,
            "PROOT_LOADER_32" to containerInstaller.prootLoader32.absolutePath,
            // Termux proot 动态链接 libtalloc.so / libandroid-shmem.so（与 proot 同居 nativeLibraryDir），
            // 需让 linker64 能找到它们；libc.so/liblog.so 走系统默认路径(/system/lib64)。
            "LD_LIBRARY_PATH" to "${containerInstaller.prootLibDir.absolutePath}:/system/lib64:/system/lib",
            // 说明（statx / seccomp）：旧 proot 5.1.0 的 seccomp 过滤表没有 statx，Node 用 statx 解析
            // 模块路径会拿到未翻译的 ~/workspace/xxx → ENOENT「Cannot find module」。Termux proot
            // (5.1.107.x) 已含 statx，默认模式即可正确翻译，故这里**不加** PROOT_NO_SECCOMP——这正是
            // Termux 自己用 proot 的方式；强制全量 ptrace 反而在本设备触发过 ptrace(PEEKDATA) I/O error。
            // 陌生 ROM 上默认模式跑不动时，由 ProotSeccompPolicy 探测确认后对单个容器追加。
            // 前缀 /root/.aharou/bin：容器内环境工具（见 ContainerInstaller.extractEnvTool）。
            "PATH" to CONTAINER_PATH,
            "HOME" to "/root",
            // 宿主进程环境的 TMPDIR 指向 App 缓存目录（/data/user/0/<pkg>/cache），容器内 /data 未挂载、
            // 该路径不存在——mktemp/dpkg 等会因找不到临时目录失败，故显式覆盖为容器内 /tmp。
            "TMPDIR" to "/tmp",
            // git 全局配置指向持久挂载里的 .gitconfig（/root/.aicode 绑定到宿主 filesDir/aicode，
            // 跨 rootfs 升级不丢）。git-credentials 同放该目录，credential.helper=store 经此读；
            // credential.helper 由 provision.sh 经 includeIf 限定 /root/workspace/ 加载（最小化注入）。
            "GIT_CONFIG_GLOBAL" to "/root/.aharou/.gitconfig",
            // safe.directory=* 关掉 git 的 dubious ownership 检查。用户自选的外部工作区落在
            // sdcardfs/FUSE 存储，其合成的文件属主 uid 与 proot 内 euid(0) 不一致，git 判为可疑属主
            // 后 fatal 拒绝操作——表现为 `git init` 成功（init 不查属主）但随后 `git rev-parse` 全部失败，
            // Git 页因此一直显示「未初始化」。容器是单用户沙盒，不存在跨用户仓库，全量放行是安全的。
            // 用 GIT_CONFIG_COUNT 注入而非写进 .gitconfig：对已初始化的旧容器也立即生效，且不改用户配置文件。
            // Git 页 / 终端 / agent 都经此环境启动，一处覆盖全部本地 git 入口。
            "GIT_CONFIG_COUNT" to "1",
            "GIT_CONFIG_KEY_0" to "safe.directory",
            "GIT_CONFIG_VALUE_0" to "*",
            "TERM" to "xterm-256color",
            "LANG" to "C.UTF-8",
            // 时区跟随手机：容器镜像默认写死 UTC（/etc/localtime → Etc/UTC），注入 TZ 后
            // date/Python/Node/Go/JVM 等按手机当前时区显示；改手机时区后新起的命令即生效。
            "TZ" to containerTimeZone(containerInstaller.rootfsDirFor(profile))
            // 全局 HTTP 代理：开启时注入 HTTP_PROXY/HTTPS_PROXY/ALL_PROXY/NO_PROXY，
            // 容器内 curl/git/npm/pip 等一律走代理；关闭或配置不完整时为空 map 不影响直连。
        ) + com.aharou.core.net.AppProxy.proxyEnv(context) + if (inheritUserConfig) envVarRepository.asMap() else emptyMap()
    }

    /**
     * 容器内时区（TZ 环境变量值），跟随手机当前系统时区。
     *
     * glibc 认 TZ 且优先于 /etc/localtime，注入后容器内所有本地命令都按手机时区显示。
     * 优先用 IANA 名（含 DST 规则），但需 rootfs 的 /usr/share/zoneinfo 里真有该文件——Alpine
     * 等精简镜像默认不带 tzdata，或系统返回 "GMT+08:00" 这类非 IANA 名时会缺失；此时退化成
     * 按当前 UTC 偏移生成的 POSIX 写法（如 `<UTC+8>-8`），不处理 DST 但总能生效。
     */
    private fun buildProcessBuilder(invocation: ProotInvocation): ProcessBuilder {
        // 包一层 mksh 中转再 exec：直接起进程会把 App 那边屏蔽的 SIGQUIT 继承给 proot，害它收不到退出请求
        val processBuilder = ProcessBuilder(ProotShutdown.wrapForSignalMaskClearing(invocation.argv))
        processBuilder.environment().apply { ContainerEnvSanitizer.scrubInherited(this); putAll(invocation.env) }
        return processBuilder
    }

    private fun buildNativeProcess(command: String, projectPath: String?): ProcessBuilder {
        // Fallback to Android's native shell
        val processBuilder = ProcessBuilder("/system/bin/sh", "-c", command)
        if (projectPath != null) {
            processBuilder.directory(java.io.File(projectPath))
        }
        return processBuilder
    }
}
