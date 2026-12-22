package com.aharou.feature.terminal.domain

import com.aharou.core.util.shellQuote

internal fun terminalCommandScript(command: String, resumeShell: String? = null): String {
    // 末尾换行避免注释吞掉右括号，也允许 heredoc 终止符独占一行。
    val group = "{ $command\n}"
    // SSH 只能从独立行取码，命令末尾可能没有换行。
    val marker = "printf '\\n[command exited: %s]\\n'"
    return if (resumeShell == null) {
        // 一次性命令需隔离 exit 和 set -e，外层才能输出标记并传递真实退出码。
        "($group; ); ec=\$?; $marker \"\$ec\"; exit \$ec"
    } else {
        // 常驻命令必须在当前 shell 执行，exec 才能继承 cd/export。
        "$group; $marker \"\$?\"; exec ${shellQuote(resumeShell)}"
    }
}
