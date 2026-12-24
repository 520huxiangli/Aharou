package com.aharou.core.util

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import kotlinx.coroutines.CancellationException

/** 返回 null 表示无法取得可写的原始配置；只有确认路径缺失时才使用初始值。 */
internal inline fun <T : Any> File.readConfigOrNull(
    tag: String,
    ifMissing: () -> T,
    decode: (String) -> T
): T? = try {
    // isFile/exists 为 false 也可能是权限错误或悬空链接，不等于首次写入。
    if (Files.notExists(toPath(), LinkOption.NOFOLLOW_LINKS)) {
        ifMissing()
    } else {
        require(isFile)
        decode(readBytes().decodeToString(throwOnInvalidSequence = true))
    }
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: Exception) {
    // 解析异常的 message 可能包含原文和凭据。
    FileLogger.w(tag, "配置读取或解析失败，保留原文件：${failure.javaClass.simpleName}")
    null
}
