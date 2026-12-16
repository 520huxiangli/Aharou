package com.aharou.feature.git.domain

// 命令通道有单行上限，不能用 -z 把整个仓库的状态挤成一行。
internal fun gitStatusPath(x: Char, y: Char, raw: String): String {
    if (x !in "RC" && y !in "RC") return unquoteGitPath(raw)
    var quoted = false
    var escaped = false
    for (i in raw.indices) {
        when {
            escaped -> escaped = false
            quoted && raw[i] == '\\' -> escaped = true
            raw[i] == '"' -> quoted = !quoted
            !quoted && raw.startsWith(" -> ", i) -> return unquoteGitPath(raw.substring(i + 4))
        }
    }
    return unquoteGitPath(raw)
}
