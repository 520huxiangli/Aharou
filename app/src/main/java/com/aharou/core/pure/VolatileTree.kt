package com.aharou.core.pure

import java.io.File

/**
 * 「这棵目录能不能被整棵删掉」的词法判定。
 *
 * 为什么需要它而不是一句注释：容器 rootfs 在版本升级时会被 `purgeRootfs` 整棵删除，
 * 而它和用户工作区（`filesDir/projects`）是**兄弟目录**。只要有一处把工作区算进可删范围，
 * 升级就会删掉用户的项目文件，而且编译期不响、设备上也是静默的。
 *
 * 判定是纯词法的：`toAbsolutePath().normalize()` 消掉 `..` 与重复分隔符后比较父目录，
 * **不解析符号链接**——这些路径由 App 自己拼出来，解析链接会引入 IO 与异常，而且一个指向
 * 工作区的符号链接同样应该被拒绝，而不是被解析成别的路径后放行。
 */

/**
 * [target] 是否是一个合法的容器 rootfs 目录（`filesDir/rootfs` 或 `filesDir/rootfs_<id>`）。
 *
 * 不在 [filesDir] 直下、或名字不是这两种形状的一律返回 false。
 */
internal fun isContainerRootfsDir(target: File, filesDir: File): Boolean {
    val targetPath = target.toPath().toAbsolutePath().normalize()
    val parentPath = filesDir.toPath().toAbsolutePath().normalize()
    if (targetPath.parent != parentPath) return false
    val name = targetPath.fileName?.toString() ?: return false
    // `rootfs.preserve` 这类中转目录刻意不算：它装着还没搬回的旧数据。
    return name == "rootfs" || name.startsWith("rootfs_")
}
