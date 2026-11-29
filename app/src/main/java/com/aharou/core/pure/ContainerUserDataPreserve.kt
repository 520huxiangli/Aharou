package com.aharou.core.pure

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * 容器 rootfs 升级时保住用户自己装出来的东西。
 *
 * 背景：升级判定是 `INSTALL_VERSION` 不匹配就整棵 rootfs 删掉重解压。用户在容器里
 * `pip install`、`npm -g`、`apt add`、写脚本，全在那棵树里，一次版本号变动就全没了。
 * 用户对这件事的描述是「为什么每次升级完软件，很多东西都没了」。
 *
 * 做法不是「升级时跳过删除」（判断写错就是静默丢数据），而是**先搬出来**：
 * 搬不动就抛异常，让这次升级失败、数据留在原处——宁可升级不成功，也不能在数据没搬出来的
 * 情况下删树。
 *
 * 只搬用户数据，不搬系统目录：[PRESERVED_CONTAINER_PATHS] 之外的一切照旧重建。
 *
 * 本文件只用 `java.io` / `java.nio`，不 import Android，因此可以在裸 JVM 上跑真实目录
 * 把整条路径验一遍（`ContainerUserDataPreserveTest`）。
 */

/** 升级时要跨版本保留的相对路径（相对 rootfs 根）。 */
internal val PRESERVED_CONTAINER_PATHS: List<String> = listOf(
    // 用户 home：.gradle 缓存、.npm、.local（pip --user）、自己写的脚本。
    "root",
    // 多用户场景。
    "home",
    // npm -g / pip 装进系统前缀的东西。
    "usr/local"
)

/** 保留目录的中转位置：与 rootfs 同级，名字带 `.preserve` 后缀（不会被当成可删的容器目录）。 */
internal fun preserveStagingDirFor(rootfs: File): File = File(rootfs.parentFile, "${rootfs.name}.preserve")

/**
 * 一步完成：算出中转位置、搬出用户数据并返回中转目录；搬不动抛异常。
 *
 * 调用方拿到返回值后必须在解压完成时调 [restoreUserData] 搬回。
 */
internal fun preserveUserDataFor(rootfs: File): File {
    val staging = preserveStagingDirFor(rootfs)
    preserveUserData(rootfs, staging)
    return staging
}

/**
 * 把 [rootfs] 里需要保留的目录搬到 [staging]，返回实际搬走的相对路径。
 *
 * [staging] 若已存在，说明上一次升级中途断了，先把里面的东西合并回 [rootfs] 再开始，
 * 否则这次搬出会覆盖掉那边仅存的一份。
 *
 * 搬不动直接抛：调用方必须放弃这次删除。
 */
internal fun preserveUserData(rootfs: File, staging: File): List<String> {
    if (!rootfs.isDirectory) return emptyList()
    if (staging.exists()) restoreUserData(rootfs, staging)

    val moved = mutableListOf<String>()
    for (relative in PRESERVED_CONTAINER_PATHS) {
        val source = File(rootfs, relative)
        if (!source.exists()) continue
        val target = File(staging, relative)
        target.parentFile?.mkdirs()
        // 同一个文件系统里 rename 只改目录项，几 GB 的 ~/.gradle 和空目录一样快。
        if (!source.renameTo(target)) moveTree(source.toPath(), target.toPath())
        if (source.exists() || !target.exists()) {
            throw IllegalStateException("无法搬出容器保留目录：$relative")
        }
        moved += relative
    }
    return moved
}

/**
 * 把 [staging] 里的保留目录合并回 [rootfs]。
 *
 * 目标不存在直接搬回；已存在则**逐项合并**：新 rootfs 已有的同名条目保留（那是系统文件），
 * 只把用户独有的东西搬进来。符号链接按链接本身搬移，不跟随。
 */
internal fun restoreUserData(rootfs: File, staging: File): List<String> {
    if (!staging.isDirectory) return emptyList()
    val restored = mutableListOf<String>()
    for (relative in PRESERVED_CONTAINER_PATHS) {
        val source = File(staging, relative)
        if (!source.exists()) continue
        val target = File(rootfs, relative)
        if (target.exists()) {
            mergeTree(source.toPath(), target.toPath())
        } else {
            target.parentFile?.mkdirs()
            if (!source.renameTo(target)) moveTree(source.toPath(), target.toPath())
        }
        if (source.exists()) throw IllegalStateException("无法合并容器保留目录：$relative")
        restored += relative
    }
    // 整棵空掉的 staging 收掉，避免下次被当成「上次没搬完」。
    staging.delete()
    return restored
}

/** 递归移动 [source] 到 [target]；目标已存在时保留目标、丢弃源（只用于合并场景）。 */
private fun mergeTree(source: Path, target: Path) {
    if (!Files.exists(source, LinkOption.NOFOLLOW_LINKS)) return
    if (Files.isDirectory(source, LinkOption.NOFOLLOW_LINKS)) {
        Files.createDirectories(target)
        Files.newDirectoryStream(source).use { stream ->
            stream.forEach { child -> mergeTree(child, target.resolve(child.fileName)) }
        }
        Files.deleteIfExists(source)
        return
    }
    // 目标是文件或链接：系统版本优先，丢掉源里这一份。
    if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
        Files.deleteIfExists(source)
        return
    }
    Files.move(source, target, StandardCopyOption.REPLACE_EXISTING)
}

/** 递归搬移 [source] 到 [target]，目标已存在时覆盖（用于目标不存在或空目录的场景）。 */
private fun moveTree(source: Path, target: Path) {
    if (!Files.exists(source, LinkOption.NOFOLLOW_LINKS)) return
    if (Files.isDirectory(source, LinkOption.NOFOLLOW_LINKS)) {
        Files.createDirectories(target)
        Files.newDirectoryStream(source).use { stream ->
            stream.forEach { child -> moveTree(child, target.resolve(child.fileName)) }
        }
        Files.deleteIfExists(source)
        return
    }
    target.parent?.let { Files.createDirectories(it) }
    Files.move(source, target, StandardCopyOption.REPLACE_EXISTING)
}
