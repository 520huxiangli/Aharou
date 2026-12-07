package com.aharou.core.pure

/**
 * 容器 extraBindings 绑定规则的纯词法校验。
 *
 * 放在 `core/pure` 以便在裸 JVM 上直接验证全部边界条件；
 * `ContainerProfile.validateBinding` 与 `TawcrootInvocation` 等调用方复用同一口径。
 */

/**
 * 校验一条额外绑定（格式 `宿主源:容器目标`），返回人类可读的错误原因，null 表示合法。
 *
 * 非法路径会让 proot/tawcroot 启动失败、整个会话起不来，而用户无从得知是哪条挂载闯的祸；
 * 只拒绝明确非法的形式，不限制允许的挂载根——挂在哪是用户的事。
 */
fun validateContainerBinding(binding: String): String? {
    if ('\u0000' in binding) return "挂载路径包含非法字符"
    val idx = binding.indexOf(':')
    if (idx <= 0 || idx == binding.lastIndex) return "格式应为「宿主路径:容器路径」"
    val host = binding.substring(0, idx).trim()
    val guest = binding.substring(idx + 1).trim()
    if (!host.startsWith("/")) return "宿主路径必须是绝对路径"
    if (!guest.startsWith("/")) return "容器路径必须是绝对路径"
    if (host.split('/').any { it == ".." }) return "宿主路径不允许包含 .."
    if (guest.split('/').any { it == ".." }) return "容器路径不允许包含 .."
    return null
}

/**
 * POSIX sh 单引号转义：把 [value] 整体包成单引号字面量，内部的单引号用 `'\''` 转义，
 * 供容器/远程命令拼接时安全嵌入任意字符串。
 */
fun posixShellQuote(value: String): String =
    "'" + value.replace("'", "'\\''") + "'"
