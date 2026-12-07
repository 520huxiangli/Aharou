package com.aharou.core.pure

/**
 * 工具错误码 → 「原样重试有没有可能成功」的判定。
 *
 * 放在纯逻辑层（不依赖 Android），让这条规则只有一处，而不是散在几百个
 * `ToolResult.Error(...)` 构造点上各说各话：同一个含义在不同工具里给出相反的
 * 可重试结论，模型就会在「无障碍没开」这种死路上反复重试。
 *
 * 只登记**明确的瞬时故障**。拿不准的一律不登记（默认不可重试）：
 * 让模型少试一次死路，比让它多试一次无意义的调用便宜得多。
 */
private val RETRYABLE_CODES: Set<String> = setOf(
    // 用户没在时限内回应，不是调用本身有错。
    "CONFIRM_TIMEOUT",
    // 截图/渲染这类偶发失败（WindowManager 忙、系统正锁屏），重来通常就好。
    "SHOT_FAILED",
    // 内部列表查询失败（子代理、团队），多为瞬时状态。
    "AGENT_LIST_FAILED",
    "TEAM_LIST_FAILED",
    // 外部服务抖动。
    "IMAGE_GEN_FAILED"
)

/**
 * 这个错误码重新发一次**完全相同**的调用值不值得。
 *
 * 注意：`SHIZUKU_NOT_READY` 刻意不在这里。它同时覆盖「未安装」「未运行」「未授权」
 * 三种情况，只有「未运行」值得重试，所以由 `ShizukuTool` 按当时的通道状态显式决定。
 */
fun isRetryableToolCode(code: String): Boolean = code in RETRYABLE_CODES
