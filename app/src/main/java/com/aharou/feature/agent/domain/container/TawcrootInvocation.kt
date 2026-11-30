package com.aharou.feature.agent.domain.container

import android.content.Context
import com.aharou.core.pure.posixShellQuote
import java.io.File

/**
 * 容器运行时后端。
 *
 * proot 是默认：成熟、经过大量真机验证。
 * tawcroot 是实验性：seccomp `RET_TRAP` + 进程内 `SIGSYS` 路径翻译，没有 ptrace，
 * 路径类系统调用比 proot 快一截（上游 wmww/tawc 的基准是 2.5~7 倍）。
 *
 * 这个文件只放**不依赖 Android** 的判定与命令行构造，可以在裸 JVM 上校验；
 * 真正起进程仍在 [LinuxContainerEngine]。
 */
enum class ContainerRuntime(val id: String) {
    PROOT("proot"),
    TAWCROOT("tawcroot");

    companion object {
        /** 未知/空值一律回 proot：默认后端永远可用。 */
        fun of(id: String?): ContainerRuntime = entries.firstOrNull { it.id == id } ?: PROOT
    }
}

/** tawcroot 在 nativeLibraryDir 里的文件名（jniLib 提取器只认 `lib*.so`）。 */
internal const val TAWCROOT_SO = "libtawcroot.so"

/**
 * 这台设备上是否真的有 tawcroot 可执行文件。
 *
 * 缺失是常态而不是异常：CI 才会产出这个二进制（NDK 只发 x86_64 宿主工具链，
 * aarch64 容器里编不了）。没有就回退 proot，不让用户看到「选了 tawcroot 却起不来」。
 */
internal fun isTawcrootAvailable(nativeLibDir: File): Boolean =
    nativeLibDir.isDirectory && File(nativeLibDir, TAWCROOT_SO).isFile

/**
 * 构造 tawcroot 的命令行。
 *
 * 与 proot 的逐项差异（以 wmww/tawc 的 `tawcroot/src/main.c` 为准）：
 * - **没有 `-0`**：伪 root 是它的默认行为，没有开关；
 * - **没有 `-w`**：工作目录靠 shell 前缀 `cd … || exit 126` 完成，`126` 与 proroot 的
 *   chdir 失败码一致，调用方对「目录不在」的判读不变；
 * - **`-b` 的源必须是目录**：它用 `O_PATH | O_DIRECTORY` 打开，单文件绑定会直接
 *   `bind add failed`，所以调用方传进来的必须是目录（`/dev` 整体、工作区目录）；
 * - **没有 `--link2symlink`**：硬链接是它内置模拟的；
 * - `-s` 必传：所有 guest 启动都经 `ProcessBuilder` 管道，`-s` 让它建立独立 session。
 */
internal fun buildTawcrootArgv(
    tawcrootBin: String,
    rootfs: String,
    binds: List<String>,
    workingDir: String?,
    command: List<String>,
): List<String> {
    val argv = mutableListOf(tawcrootBin, "-s", "-r", rootfs)
    for (binding in binds) {
        argv.add("-b")
        argv.add(binding)
    }
    argv.add("--")
    if (workingDir != null) {
        argv.add("/bin/sh")
        argv.add("-c")
        argv.add("cd ${shellQuote(workingDir)} || exit 126; exec \"\$@\"")
        argv.add("sh")
    }
    argv.addAll(command)
    return argv
}

/** POSIX 单引号转义：引号内除单引号本身外一切原样，单引号写成 `'\''`。 */
internal fun shellQuote(value: String): String = posixShellQuote(value)

/**
 * tawcroot 只收 `源:目标` 形式，不认 proot 那种单路径简写（原地绑定）；
 * 顺带滤掉 proot 绑定表里自带的 `-b` 项，并跳过空串。
 */
internal fun tawcrootBinds(raw: List<String>): List<String> =
    raw.filter { it != "-b" && it.isNotBlank() }
        .map { if (':' in it) it else "$it:$it" }

/**
 * 由引擎调用：把绑定表按 tawcroot 的要求整理好并构造命令行前缀（不含用户命令）。
 *
 * 绑定来源与 proot 保持一致（/dev、/proc、/sys、/system、工作区、用户配置、profile 额外绑定），
 * 但每条都必须是目录：tawcroot 用 `O_PATH | O_DIRECTORY` 打开源，单文件会直接 bind 失败。
 * 非法绑定在这里挡掉（与 proot 同口径），不把它带到进程启动那一步。
 */
internal fun buildTawcrootPrefix(
    context: Context,
    installer: ContainerInstaller,
    projectPath: String?,
    profile: ContainerProfile,
    workingDir: String?,
): MutableList<String> {
    val binds = buildList {
        addAll(tawcrootBinds(listOf("/dev", "/proc", "/sys", "/system")))
        if (projectPath != null) add("$projectPath:/root/workspace")
        // containerUserBindings 返回的是 proot 风格的 ["-b", "src:dst", …]，
        // 这里要把 -b 剔掉，否则会变成 -b -b 空绑定。
        addAll(tawcrootBinds(containerUserBindings(context, installer)))
        for (binding in profile.extraBindings) {
            if (binding.isNotBlank() && ContainerProfile.validateBinding(binding) == null) {
                addAll(tawcrootBinds(listOf(binding)))
            }
        }
    }
    return buildTawcrootArgv(
        tawcrootBin = installer.tawcrootBin.absolutePath,
        rootfs = installer.rootfsDirFor(profile).absolutePath,
        binds = binds,
        workingDir = workingDir ?: if (projectPath != null) "/root/workspace" else null,
        command = emptyList(),
    ).toMutableList()
}
