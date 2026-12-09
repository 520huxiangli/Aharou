package com.aharou.feature.agent.domain.container

/**
 * 按命令族给「没显式指定超时」的命令挑一档超时。
 *
 * 为什么需要：模型调 Bash 时通常不填 timeout，于是所有命令都套同一个默认值（120s）。短命令够用，
 * 而 `apk add`、`pip install`、`gradlew build` 这类正常就要几分钟的命令会先撞上超时被强杀，模型
 * 看到的是「命令失败」而不是「时间不够」，接着就开始改命令、拆步骤，白绕一圈。
 *
 * 取舍：这里只给**上限**，不改任何命令的行为——档位偏大只会让真正卡死的命令多等一会儿（取消
 * 仍然随时有效），档位偏小却会把正常的长命令误杀。所以认不出命令族时返回 null，由调用方沿用
 * 原来的默认值，不做猜测。
 *
 * 调用方显式传了 timeout 就完全以传入值为准，不经过这里。
 */
internal object ContainerCommandTimeout {

    /** 只读 / 查询类：正常在秒级完成，卡住就是卡住，早点失败早点重试。 */
    const val QUICK_MS = 60_000L

    /** 网络 / 下载类：慢网下一个包也可能要几十秒到几分钟。 */
    const val NETWORK_MS = 180_000L

    /** 包管理安装：容器里 apk add / pip install 要解包写文件，几分钟是常态。 */
    const val INSTALL_MS = 600_000L

    /** 编译构建：gradle / make 冷编译十几分钟，再给足一点。 */
    const val BUILD_MS = 1_200_000L

    /**
     * 给出 [command] 的建议超时（毫秒）；认不出命令族返回 null（调用方用默认值）。
     *
     * 只看「第一条能认出来的命令」：`cd /tmp && make` 会被认成构建而不是 cd，
     * `set -e; gradlew assemble` 同理。管道与 && / ; 之后的分段不参与判断——命令的真实耗时
     * 由第一段决定，后面的段通常是被管道喂数据的小工具。
     */
    fun forCommand(command: String): Long? {
        for (segment in segments(command)) {
            val words = stripWrappers(words(segment))
            val program = programName(words.firstOrNull()) ?: continue
            val args = words.drop(1).map { it.lowercase() }
            classify(program, args)?.let { return it }
        }
        return null
    }

    /** 构建 / 编译驱动：见到就当构建档（它们都是「跑完才停」的长任务，上限给足不吃亏）。 */
    private val BUILD_PROGRAMS = setOf(
        "gradle", "gradlew", "make", "gmake", "cmake", "ninja", "meson", "bazel",
        "cargo", "rustc", "go", "mvn", "mvnw", "sbt", "ant",
        "tsc", "webpack", "vite", "rollup", "esbuild", "swc", "babel",
        "dotnet", "swift", "xcodebuild", "cc", "gcc", "g++", "clang", "clang++",
    )

    /** 包管理器：同样是 install，但装包和查询（view / search / download）耗时差一个量级。 */
    private val PACKAGE_MANAGERS = setOf(
        "apk", "apt", "apt-get", "dpkg", "yum", "dnf", "pacman", "zypper", "brew",
        "pip", "pip3", "pipx", "poetry", "uv", "conda",
        "npm", "pnpm", "yarn", "bun", "gem", "bundle", "composer",
    )

    /** 「装东西」的子命令：命中即安装档。 */
    private val INSTALL_VERBS = setOf("install", "add", "get", "upgrade", "update", "ci", "i")

    /** 包管理器里「跑脚本 / 跑测试」的子命令：那是构建量级，不是下载量级。 */
    private val BUILD_VERBS = setOf("run", "run-script", "test", "build", "exec", "dlx")

    /** 网络 / 下载驱动。 */
    private val NETWORK_PROGRAMS = setOf(
        "curl", "wget", "aria2c", "http", "https", "httpie",
        "ping", "ping6", "dig", "nslookup", "host", "traceroute", "nc", "ncat", "telnet",
        "scp", "sftp", "rsync", "ssh", "ftp",
    )

    /** git 里真正走网络的子命令；其余（status / log / diff / rev-parse）都是本地快命令。 */
    private val GIT_NETWORK_SUBCOMMANDS = setOf(
        "clone", "fetch", "pull", "push", "ls-remote", "remote", "submodule", "gc", "repack",
    )

    /** 只读 / 查询 / 小文件操作：秒级完成。 */
    private val QUICK_PROGRAMS = setOf(
        "ls", "cat", "head", "tail", "wc", "grep", "rg", "egrep", "fgrep", "sed", "awk",
        "tr", "cut", "sort", "uniq", "find", "fd", "echo", "printf", "pwd", "which", "whoami",
        "id", "env", "date", "basename", "dirname", "file", "stat", "du", "df", "readlink",
        "realpath", "mkdir", "rmdir", "touch", "chmod", "chown", "cp", "mv", "rm", "ln",
        "true", "false", "test", "ps", "free", "uname", "hostname", "nproc", "sleep",
        "sha256sum", "md5sum", "md5", "sha1sum", "diff", "cmp", "tree", "jq", "yq",
        "tar", "unzip", "zip", "gzip", "gunzip", "expr", "seq", "lsof", "ss", "who", "cut",
    )

    /** 命令前缀包装器：跳过它（与它的选项）再看真正的程序名。 */
    private val WRAPPERS = setOf(
        "sudo", "doas", "env", "time", "nice", "ionice", "nohup", "command", "exec", "stdbuf", "timeout",
    )

    private fun classify(program: String, args: List<String>): Long? {
        if (program in BUILD_PROGRAMS) return BUILD_MS
        if (program in PACKAGE_MANAGERS) {
            val sub = args.firstOrNull()
            return when {
                sub in INSTALL_VERBS -> INSTALL_MS
                sub in BUILD_VERBS || args.any { it == "build" || it == "test" } -> BUILD_MS
                else -> NETWORK_MS
            }
        }
        if (program == "git") {
            return if (args.firstOrNull() in GIT_NETWORK_SUBCOMMANDS) NETWORK_MS else QUICK_MS
        }
        // `python3 -m pip install x` 是容器里最常见的装包写法之一（pip 本身不一定在 PATH 上）。
        if (program.startsWith("python")) {
            classifyPythonModule(args)?.let { return it }
        }
        if (program in NETWORK_PROGRAMS) return NETWORK_MS
        if (program in QUICK_PROGRAMS) return QUICK_MS
        return null
    }

    /** `python -m pip ...` 按 pip 的规则分档；其它 python 用法（跑脚本）认不出来，返回 null。 */
    private fun classifyPythonModule(args: List<String>): Long? {
        val module = args.indexOf("-m").takeIf { it >= 0 }?.let { args.getOrNull(it + 1) } ?: return null
        if (!module.startsWith("pip") && module != "ensurepip" && module != "venv") return null
        return if (args.any { it in INSTALL_VERBS }) INSTALL_MS else NETWORK_MS
    }

    /** 按管道 / 逻辑连接符 / 分号 / 换行切段。只看第一段，故不必处理引号里的这些字符。 */
    private fun segments(command: String): List<String> =
        command.split("|", "&&", "||", ";", "\n")

    private fun words(segment: String): List<String> =
        segment.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }

    /** 跳过 `FOO=1` 这类环境变量前缀与 `sudo` / `timeout 600` 这类包装器，剩下的第一个词才是程序名。 */
    private fun stripWrappers(input: List<String>): List<String> {
        var start = 0
        while (start < input.size) {
            val word = input[start]
            if (isEnvAssignment(word)) {
                start++
                continue
            }
            val name = programName(word) ?: break
            if (name !in WRAPPERS) break
            start++
            // 包装器的选项：`nice -n`、`stdbuf -oL`。选项后面跟的取值（如 `-n 10`）认不准，
            // 大不了把下一个词当成程序名、判不出来继续看下一段。
            while (start < input.size && input[start].startsWith("-")) start++
            // timeout 的时长参数不是程序名，跳过它。
            if (name == "timeout" && start < input.size) start++
        }
        return input.drop(start)
    }

    private fun programName(word: String?): String? {
        val raw = word?.trim()?.trim('\'', '"').orEmpty()
        if (raw.isEmpty()) return null
        if (isEnvAssignment(raw)) return null
        val base = raw.substringAfterLast('/').lowercase()
        return base.removeSuffix(".exe").removeSuffix(".bat").removeSuffix(".cmd").ifBlank { null }
    }

    /** `FOO=1` / `FOO=` 形态（名字里不能有路径分隔符，避免把 `a/b=1` 这种参数当变量）。 */
    private fun isEnvAssignment(word: String): Boolean {
        val eq = word.indexOf('=')
        if (eq <= 0) return false
        val name = word.substring(0, eq)
        return name.all { it.isLetterOrDigit() || it == '_' }
    }
}
