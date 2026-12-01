package com.aharou.feature.git.domain

/** 克隆深度策略：默认浅克隆仅拉最新提交，完整历史走全量拉取。 */
enum class CloneMode { SHALLOW, FULL }

/**
 * 构造克隆单步 `git` 子命令前缀参数（凭据隔离 + 低速断路）。
 *
 * 从 [GitRepository] 拆出以控制主仓库文件行数不突破架构上限，并保持纯函数便于单测覆盖。
 */
internal fun buildCloneGitPrefixArgs(
    originUrl: String,
    cloneUrl: String = originUrl.trim(),
    fastFailNetwork: Boolean = false,
): Array<String> = buildList {
    if (cloneUrl != originUrl.trim()) {
        // 镜像只服务公开仓库，显式屏蔽凭据 helper 避免把用户的 GitHub Token 发往第三方镜像。
        add("-c")
        add("credential.helper=")
    }
    if (fastFailNetwork) {
        // 连续 10 秒低于 128 KB/s 视为慢节点/断流，立刻触发切换镜像或直连兜底
        add("-c")
        add("http.connectTimeout=10")
        add("-c")
        add("http.lowSpeedLimit=131072")
        add("-c")
        add("http.lowSpeedTime=10")
    }
}.toTypedArray()

/** 公开 GitHub 仓库的镜像候选（只读拉取使用；origin 始终保持为原始仓库地址）。 */
internal object GitHubCloneMirrors {
    private val GITHUB_HTTPS_RE = Regex("""^https://github\.com/([^/]+/[^/]+?)(?:\.git)?/?$""", RegexOption.IGNORE_CASE)

    private val MIRROR_PREFIXES = listOf(
        "https://gh-proxy.org/",
        "https://gh-proxy.com/",
        "https://gh.sixyin.com/",
    )

    fun isPublicGithubRepo(url: String): Boolean = GITHUB_HTTPS_RE.matches(url.trim())

    fun mirrorUrlsFor(url: String): List<String> {
        val trimmed = url.trim().trimEnd('/')
        if (!isPublicGithubRepo(trimmed)) return emptyList()
        return MIRROR_PREFIXES.map { prefix -> "$prefix$trimmed" }
    }

    /**
     * 构造「原地 `git init + fetch + checkout`」克隆脚本。
     *
     * 为什么不用临时子目录克隆再 `mv .git`：PRoot `--link2symlink` 会在落盘 `.pack`/`.idx` 时创建
     * 指向**原目录绝对路径**的符号链接；一旦整体搬走 `.git` 并删掉临时目录，所有 pack 软链瞬间悬空，
     * 表现为克隆成功但 `git log` 报 `fatal: bad object HEAD`。原地 `init + fetch` 直接在最终工作区
     * 落盘 `.git/objects/pack`，同时也不受 `.aharou`/`.aicode` 存在导致的「目标目录非空」限制。
     */
    fun buildInPlaceCloneScript(
        originUrl: String,
        cloneUrl: String,
        mode: CloneMode,
        fastFailNetwork: Boolean,
        quoteArg: (String) -> String,
    ): String {
        val gitBase = buildString {
            append("git -c core.quotepath=false")
            buildCloneGitPrefixArgs(originUrl, cloneUrl, fastFailNetwork).forEach {
                append(' ').append(quoteArg(it))
            }
        }
        val quotedOrigin = quoteArg(originUrl)
        val quotedClone = quoteArg(cloneUrl)
        val cleanGit = "rm -rf .git 2>/dev/null || python3 -c \"import os,shutil; " +
            "[os.unlink(os.path.join(r,f)) for r,_,fs in os.walk('.git',topdown=False) for f in fs if os.path.islink(os.path.join(r,f))]; " +
            "shutil.rmtree('.git',ignore_errors=True)\""

        val fetchBody = when (mode) {
            CloneMode.SHALLOW -> """
                REF=${'$'}($gitBase ls-remote --symref $quotedClone HEAD | sed -n 's|^ref: refs/heads/\(.*\)\tHEAD$|\1|p' | head -n 1)
                if [ -n "${'$'}REF" ]; then
                  $gitBase fetch --progress --depth 1 $quotedClone "+refs/heads/${'$'}REF:refs/remotes/origin/${'$'}REF"
                  git -c core.quotepath=false checkout --progress -B "${'$'}REF" "refs/remotes/origin/${'$'}REF"
                  git config remote.origin.fetch "+refs/heads/${'$'}REF:refs/remotes/origin/${'$'}REF"
                  git branch -u "origin/${'$'}REF" "${'$'}REF" >/dev/null 2>&1 || true
                else
                  $gitBase fetch --progress --depth 1 $quotedClone HEAD
                  git -c core.quotepath=false checkout --progress -B main FETCH_HEAD
                fi
            """.trimIndent()

            CloneMode.FULL -> """
                REF=${'$'}($gitBase ls-remote --symref $quotedClone HEAD | sed -n 's|^ref: refs/heads/\(.*\)\tHEAD$|\1|p' | head -n 1)
                $gitBase fetch --progress $quotedClone "+refs/heads/*:refs/remotes/origin/*"
                if [ -n "${'$'}REF" ] && git show-ref --verify --quiet "refs/remotes/origin/${'$'}REF"; then
                  git -c core.quotepath=false checkout --progress -B "${'$'}REF" "refs/remotes/origin/${'$'}REF"
                  git branch -u "origin/${'$'}REF" "${'$'}REF" >/dev/null 2>&1 || true
                elif git show-ref --verify --quiet "refs/remotes/origin/main"; then
                  git -c core.quotepath=false checkout --progress -B main "refs/remotes/origin/main"
                  git branch -u "origin/main" main >/dev/null 2>&1 || true
                elif git show-ref --verify --quiet "refs/remotes/origin/master"; then
                  git -c core.quotepath=false checkout --progress -B master "refs/remotes/origin/master"
                  git branch -u "origin/master" master >/dev/null 2>&1 || true
                else
                  $gitBase fetch --progress $quotedClone HEAD
                  git -c core.quotepath=false checkout --progress -B main FETCH_HEAD
                fi
            """.trimIndent()
        }

        return """
            $cleanGit && (
              set -e
              git init -q
              git remote add origin $quotedOrigin
              $fetchBody
            ) || { rc=${'$'}?; $cleanGit; exit ${'$'}rc; }
        """.trimIndent()
    }

    fun isNetworkCloneError(raw: String): Boolean {
        val text = raw.lowercase()
        return listOf(
            "failed to connect",
            "could not connect",
            "connection timed out",
            "operation timed out",
            "operation too slow",
            "gnutls",
            "ssl",
            "tls",
            "unable to access",
            "early eof",
            "remote end hung up",
            "rpc failed",
            "could not resolve host",
            "returned error: 429",
            "returned error: 5",
        ).any { it in text }
    }

    /**
     * 执行克隆并在需要时在加速镜像与直连之间切换：
     * - 未配自定义代理的公开 GitHub 仓库优先走加速镜像（国内环境通常 2 MB/s+），镜像遇到 401/403/404 或网络失败
     *   自动回退到其他镜像，最后再尝试直连 GitHub；
     * - 已配代理或私有仓库直连优先，若遇网络断流或连续 10 秒低于 128 KB/s 再切镜像兜底。
     */
    suspend fun executeWithMirrorFallback(
        originUrl: String,
        preferMirror: Boolean = false,
        runAttempt: suspend (cloneUrl: String, fastFail: Boolean) -> String,
        onLogWarn: (String) -> Unit,
        onLogInfo: (String) -> Unit,
    ): String {
        val mirrors = mirrorUrlsFor(originUrl)
        if (mirrors.isEmpty()) {
            return runAttempt(originUrl, false)
        }
        val candidates: List<Pair<String, Boolean>> = if (preferMirror) {
            mirrors.map { it to true } + (originUrl to false)
        } else {
            listOf(originUrl to true) + mirrors.map { it to true }
        }

        var lastError: GitCommandFailureException? = null
        for ((index, candidate) in candidates.withIndex()) {
            val (cloneUrl, fastFail) = candidate
            val isLast = index == candidates.lastIndex
            if (cloneUrl != originUrl) onLogInfo("尝试镜像克隆：$cloneUrl")
            try {
                return runAttempt(cloneUrl, fastFail)
            } catch (e: GitCommandFailureException) {
                lastError = e
                val isAuth = GitErrorMessage.isAuthFailure(e.output)
                val isNetworkOrMirrorReject = isNetworkCloneError(e.output) ||
                    (cloneUrl != originUrl && e.output.contains("returned error: 40", ignoreCase = true))
                if (isLast || isAuth || !isNetworkOrMirrorReject) {
                    throw e
                }
                onLogWarn("克隆通道受阻($cloneUrl)，切换下一候选：${e.output.lineSequence().lastOrNull()}")
            }
        }
        throw lastError ?: GitCommandFailureException("克隆失败")
    }
}

