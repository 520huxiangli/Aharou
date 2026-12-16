package com.aharou.feature.agent.domain.skill.market

import kotlinx.serialization.Serializable

/** 一条技能的中文译文（仓库只给英文时由模型翻出来）。 */
@Serializable
data class SkillTranslation(
    val name: String = "",
    val description: String = ""
)

/** 不同托管站点或分支可有相同仓库名，索引型源还可能把多个包放在同一目录。 */
internal fun MarketSkill.translationKey(): String {
    // 常见的 GitHub 主分支单目录沿用原键，避免升级后重复翻译已经付费的条目。
    if (host == SkillRepoAccess.GITHUB && branch == "main" && isDirectory &&
        dir.substringAfterLast('/').equals(name, ignoreCase = true) && name.isNotBlank()
    ) return "$repo@$dir"
    return listOf(host, repo, branch, dir, name.lowercase(), isDirectory.toString())
        .joinToString(":") { "${it.length}:$it" }
}

/**
 * 名称与描述里一个汉字都没有 = 仓库没给中文，值得送翻译。
 * 仓库自带中文的（WorkBuddy 的 `description_zh`）直接跳过，不花用户 token。
 */
internal fun MarketSkill.needsTranslation(): Boolean =
    !(name + displayName + description).any { isHan(it) }

private fun isHan(c: Char): Boolean =
    Character.UnicodeScript.of(c.code) == Character.UnicodeScript.HAN
