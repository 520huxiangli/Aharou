package com.aharou.feature.agent.domain.skill

import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.domain.common.NameValidation
import com.aharou.feature.workspace.domain.FileAccessProvider
import java.io.InputStream
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Skill 仓库，聚合各 [SkillSource]（内置 + 全局目录 + 项目目录）提供的技能，
 * 并按 [SkillConfigRepository] 的禁用名单过滤注入清单。
 *
 * 全局技能 `~/.aharou/skills`、项目级技能 `<workspace>/.aharou/skills`，两者都经 [FileAccessProvider]
 * 以容器路径读写，跟随当前执行环境（本地宿主目录或远程 SSH 工作区）；内置技能随 App 打包，只读。
 */
@Singleton
class SkillRepository @Inject constructor(
    private val builtinSkillSource: BuiltinSkillSource,
    private val globalDirectorySkillSource: GlobalDirectorySkillSource,
    private val projectDirectorySkillSource: ProjectDirectorySkillSource,
    private val skillConfigRepository: SkillConfigRepository,
    private val fileAccess: FileAccessProvider
) {
    internal val revision: Long get() = skillConfigRepository.revision

    /** 全部技能（含来源作用域），未过滤禁用；同名按 内置 < 全局 < 项目 逐级覆盖。 */
    fun listAllSkills(): List<SkillEntry> = mergeAll(
        builtinSkillSource.listSkills(),
        globalDirectorySkillSource.listSkills(),
        projectDirectorySkillSource.listSkills()
    )

    /** 启用的技能列表（注入系统提示词用），禁用技能被过滤。 */
    fun listSkills(): List<Skill> =
        filterDisabled(listAllSkills(), skillConfigRepository.disabledNames()).map { it.skill }

    /** 读取指定 skill 的完整指令正文；不存在 / 解析失败 / 已被禁用时返回 null。 */
    fun loadInstructions(name: String): String? {
        if (name.lowercase() in skillConfigRepository.disabledNames()) return null
        return projectDirectorySkillSource.loadInstructions(name)
            ?: globalDirectorySkillSource.loadInstructions(name)
            ?: builtinSkillSource.loadInstructions(name)
    }

    /**
     * 列出指定技能的附属文件（路径相对技能目录，见 [SkillFileListing]）。
     *
     * 技能不存在、已被禁用、或它是没有磁盘目录的内置技能时返回 [SkillFileListing.root] 为 null 的空清单；
     * 列目录失败也返回空清单而不抛异常——附属清单只是帮模型少探一轮目录，拿不到不能把 loadSkill 拖挂。
     */
    fun listSkillFiles(name: String): SkillFileListing {
        if (isSkillDisabled(name)) return SkillFileListing(root = null)
        val dirPath = listAllSkills()
            .firstOrNull { it.skill.name.equals(name, ignoreCase = true) }
            ?.skill?.dirPath
            ?: return SkillFileListing(root = null)
        return runCatching { SkillFileLister.list(fileAccess, dirPath) }
            .getOrElse { e ->
                FileLogger.w(TAG, "列出技能附属文件失败: $name ($dirPath)", e)
                SkillFileListing(root = dirPath)
            }
    }

    /** 技能是否在任一作用域中被禁用。 */
    fun isSkillDisabled(name: String): Boolean =
        name.lowercase() in skillConfigRepository.disabledNames()

    /** 在指定作用域启用/禁用某个技能。内置技能不可停用，直接忽略。 */
    fun setSkillDisabled(name: String, disabled: Boolean, scope: SkillScope) {
        if (scope == SkillScope.BUILTIN) return
        skillConfigRepository.setDisabled(name, disabled, scope)
    }

    /**
     * 写入技能文件（新建或编辑）。[originalName] 为编辑前的名称，新建时传 null；返回 null 表示成功。
     *
     * 编辑时写回原目录里的原指令文件（可能叫 CLAUDE.md），改名只改 frontmatter 的 name、不动目录名——
     * 技能正文常按 `~/.aharou/skills/<目录>/run.py` 引用同目录脚本，跟着改名会把这些引用打断。
     */
    fun save(form: SkillForm, scope: SkillScope, originalName: String? = null): SkillSaveError? {
        if (scope == SkillScope.BUILTIN) return SkillSaveError.READ_ONLY
        val name = form.name.trim()
        if (!isValidName(name)) return SkillSaveError.INVALID_NAME
        if (form.instructions.isBlank()) return SkillSaveError.EMPTY_INSTRUCTIONS

        val scopeSkills = entriesIn(scope)
        val keepingName = originalName != null && originalName.equals(name, ignoreCase = true)
        if (!keepingName && scopeSkills.any { it.name.equals(name, ignoreCase = true) }) {
            return SkillSaveError.NAME_CONFLICT
        }

        val existingDir = originalName?.let { old ->
            scopeSkills.firstOrNull { it.name.equals(old, ignoreCase = true) }?.dirPath
        }

        val text = SkillParser.serialize(
            name = name,
            description = form.description,
            requiredTools = form.requiredTools,
            instructions = form.instructions
        )

        val provider = fileAccess
        return try {
            val dir = existingDir?.takeIf { provider.isDirectory(it) } ?: "${skillsRoot(scope)}/$name"
            provider.mkdirs(dir)
            val target = instructionFile(provider, dir) ?: "${dir.trimEnd('/')}/$INSTRUCTION_FILE"
            provider.writeFile(target, text, overwrite = true)
            skillConfigRepository.notifySkillChange()
            null
        } catch (e: Exception) {
            FileLogger.e(TAG, "保存技能失败: $name", e)
            SkillSaveError.IO_FAILED
        }
    }

    /** 指定作用域的技能根目录（容器路径）。内置技能随 App 打包，没有可写目录。 */
    fun skillsRoot(scope: SkillScope): String = when (scope) {
        SkillScope.GLOBAL -> globalDirectorySkillSource.skillsRoot
        SkillScope.PROJECT -> projectDirectorySkillSource.skillsRoot
        SkillScope.BUILTIN -> error("内置技能随 App 打包，没有可写目录")
    }

    /**
     * 从 Markdown 文本导入技能到指定作用域；[fallbackName] 为 frontmatter 缺 name 时的兜底名。
     * 名称非法 / 同名冲突 / 正文为空时整体失败，不落盘；[overwrite] 为 true 时同名直接覆盖。
     */
    fun importMarkdown(
        text: String,
        fallbackName: String,
        scope: SkillScope,
        overwrite: Boolean = false
    ): SkillImportReport =
        SkillImporter.importMarkdown(
            fileAccess, skillsRoot(scope), existingNamesIn(scope), text, fallbackName, overwrite
        ).also { if (it.imported.isNotEmpty()) skillConfigRepository.notifySkillChange() }

    /** 从 zip 输入流导入技能（可含多个技能目录）到指定作用域。[overwrite] 同 [importMarkdown]。 */
    fun importZip(
        input: InputStream,
        fallbackName: String,
        scope: SkillScope,
        overwrite: Boolean = false,
        provider: FileAccessProvider = fileAccess
    ): SkillImportReport {
        val root = skillsRoot(scope)
        val existing = SkillDirectoryScanner.scan(provider, root, lang = "")
            .associate { it.name.lowercase() to it.dirPath }
        return SkillImporter.importArchive(
            provider, root, existing.keys, input, fallbackName, overwrite, existing
        ).also { if (it.imported.isNotEmpty()) skillConfigRepository.notifySkillChange() }
    }

    /**
     * 指定作用域里真实存在的技能。**必须按来源直查**：`listAllSkills()` 是合并视图，
     * 同名技能只留优先级最高的那一条，用它按作用域找实体时低优先级那侧会被整条藏掉——
     * 结果就是「目标已有同名」判不出来，删除 / 导出也定位不到目录。
     */
    private fun entriesIn(scope: SkillScope): List<Skill> = when (scope) {
        SkillScope.BUILTIN -> builtinSkillSource.listSkills()
        SkillScope.GLOBAL -> globalDirectorySkillSource.listSkills()
        SkillScope.PROJECT -> projectDirectorySkillSource.listSkills()
    }

    /** 指定作用域下已有技能名（小写），供导入查重。 */
    private fun existingNamesIn(scope: SkillScope): Set<String> =
        entriesIn(scope).map { it.name.lowercase() }.toSet()

    /**
     * 把指定作用域的技能整个导出成一个 zip（见 [SkillExporter]），技能不存在或读不到时返回 null。
     *
     * 内置技能没有磁盘目录（正文在 assets），用 [SkillParser.serialize] 现攒一份 SKILL.md 打包，
     * 包内结构与其它技能一致——导出的东西同样能导回来，不用单开一条「只导 md」的路。
     */
    fun exportZip(name: String, scope: SkillScope): ByteArray? {
        if (scope == SkillScope.BUILTIN) return exportBuiltin(name)
        val skill = entriesIn(scope).firstOrNull { it.name.equals(name, ignoreCase = true) }
            ?: return null
        val dirPath = skill.dirPath ?: return null
        return SkillExporter.zip(fileAccess, dirPath, skill.name)
    }

    private fun exportBuiltin(name: String): ByteArray? {
        val skill = builtinSkillSource.listSkills()
            .firstOrNull { it.name.equals(name, ignoreCase = true) } ?: return null
        val text = SkillParser.serialize(
            name = skill.name,
            description = skill.description,
            requiredTools = skill.requiredTools,
            instructions = skill.instructions
        )
        return SkillExporter.zipOf(
            skill.name,
            mapOf(INSTRUCTION_FILE to text.toByteArray(Charsets.UTF_8))
        )
    }

    /** 删除指定作用域的技能（删除其目录，不可恢复）。返回是否成功；内置技能不可删。 */
    fun deleteSkill(name: String, scope: SkillScope): Boolean {
        if (scope == SkillScope.BUILTIN) return false
        val dirPath = entriesIn(scope).firstOrNull { it.name.equals(name, ignoreCase = true) }
            ?.dirPath ?: return false
        val dirName = dirPath.trimEnd('/').substringAfterLast('/')
        val target = "${archiveRoot(scope)}/${System.currentTimeMillis()}-$dirName"
        return runCatching {
            fileAccess.mkdirs(archiveRoot(scope))
            fileAccess.move(dirPath, target, overwrite = false)
            skillConfigRepository.notifySkillChange()
            FileLogger.i(TAG, "技能已归档：$name ($scope) -> $target")
            true
        }.getOrElse {
            FileLogger.w(TAG, "归档技能失败：$name ($scope)", it)
            false
        }
    }

    /**
     * 归档区放在 skills 的同级，不放进 skillsRoot：技能扫描会把 skillsRoot 下的每个子目录
     * 当成一个技能，归档目录放在里面得额外过滤，放外面天然不会被读到。
     */
    fun archiveRoot(scope: SkillScope): String =
        skillsRoot(scope).trimEnd('/').substringBeforeLast('/') + "/skills-archive"

    /** 归档里的一项：目录名形如 `<归档毫秒>-<原目录名>`。 */
    data class ArchivedSkill(
        val name: String,
        val dirName: String,
        val scope: SkillScope,
        val archivedAt: Long,
        val dirPath: String
    )

    fun listArchivedSkills(scope: SkillScope): List<ArchivedSkill> {
        if (scope == SkillScope.BUILTIN) return emptyList()
        val root = archiveRoot(scope)
        if (!fileAccess.isDirectory(root)) return emptyList()
        return runCatching {
            fileAccess.listFiles(root).filter { it.isDirectory }.mapNotNull { entry ->
                val archivedAt = entry.name.substringBefore('-').toLongOrNull() ?: return@mapNotNull null
                val dirName = entry.name.substringAfter('-')
                ArchivedSkill(dirName, dirName, scope, archivedAt, "$root/${entry.name}")
            }.sortedByDescending { it.archivedAt }
        }.getOrElse { emptyList() }
    }

    /** 判断归档技能要恢复的目标目录是否已存在（供失败原因提示区分同名冲突与 IO 失败）。 */
    fun hasSkillDirConflict(archived: ArchivedSkill): Boolean {
        if (archived.scope == SkillScope.BUILTIN) return false
        val target = "${skillsRoot(archived.scope).trimEnd('/')}/${archived.dirName}"
        return runCatching { fileAccess.exists(target) }.getOrDefault(false)
    }

    /** 把归档的技能搬回原作用域；目标已有同名目录时不覆盖，直接失败。 */
    fun restoreArchivedSkill(archived: ArchivedSkill): Boolean {
        val target = "${skillsRoot(archived.scope).trimEnd('/')}/${archived.dirName}"
        if (fileAccess.exists(target)) return false
        return runCatching {
            fileAccess.move(archived.dirPath, target, overwrite = false)
            skillConfigRepository.notifySkillChange()
            FileLogger.i(TAG, "技能已恢复：${archived.dirName} -> $target")
            true
        }.getOrElse {
            FileLogger.w(TAG, "恢复技能失败：${archived.dirName}", it)
            false
        }
    }

    /**
     * 在全局与当前项目之间搬一个技能：直接搬它的目录（[FileAccessProvider.move]），目录名原样带走，
     * 不同名字的技能互不干扰。目标位置已有同名技能时不覆盖，直接返回 [SkillMoveResult.NAME_CONFLICT]。
     *
     * 用「搬目录」而不是「导出成 zip 再导入」：后者要经过打包、解包、逐个文件写回三道关，
     * 任何一道静默失败都会变成“什么都没发生”，而且目录名会被换成技能名——技能名与目录名不一致时就搬歪了。
     */
    fun moveSkill(name: String, fromScope: SkillScope, toScope: SkillScope): SkillMoveResult {
        if (fromScope == SkillScope.BUILTIN || toScope == SkillScope.BUILTIN) return SkillMoveResult.READ_ONLY
        if (fromScope == toScope) return SkillMoveResult.FAILED
        if (name.lowercase() in existingNamesIn(toScope)) return SkillMoveResult.NAME_CONFLICT

        val source = entriesIn(fromScope).firstOrNull { it.name.equals(name, ignoreCase = true) }?.dirPath
        if (source.isNullOrBlank()) {
            FileLogger.w(TAG, "移动技能失败（找不到源目录）：$name ($fromScope)")
            return SkillMoveResult.FAILED
        }

        val dirName = source.trimEnd('/').substringAfterLast('/')
        val target = "${skillsRoot(toScope).trimEnd('/')}/$dirName"
        return try {
            fileAccess.move(source, target, overwrite = false)
            skillConfigRepository.notifySkillChange()
            FileLogger.i(TAG, "移动技能成功：$name $source -> $target")
            SkillMoveResult.OK
        } catch (e: Exception) {
            FileLogger.e(TAG, "移动技能失败：$name ($source -> $target)", e)
            SkillMoveResult.FAILED
        }
    }

    companion object {
        private const val TAG = "SkillRepository"

        /** 新建技能时写入的指令文件名。 */
        private const val INSTRUCTION_FILE = "SKILL.md"

        /** 名称同时用作目录名，禁掉路径分隔符与保留字符；长度上限防止极端目录名。 */
        internal fun isValidName(name: String): Boolean = NameValidation.isValid(name, MAX_NAME_LENGTH)

        private const val MAX_NAME_LENGTH = 64

        /** 目录里已有的指令文件完整路径：SKILL.md 优先，其次 CLAUDE.md（与 [SkillParser.parse] 同一套回退）。 */
        internal fun instructionFile(provider: FileAccessProvider, dirPath: String): String? {
            val files = runCatching { provider.listFiles(dirPath) }.getOrNull() ?: return null
            val name = files.firstOrNull { !it.isDirectory && it.name.equals("SKILL.md", ignoreCase = true) }?.name
                ?: files.firstOrNull { !it.isDirectory && it.name.equals("CLAUDE.md", ignoreCase = true) }?.name
                ?: return null
            return "${dirPath.trimEnd('/')}/$name"
        }

        /** 合并三级来源：同名逐级覆盖（内置 < 全局 < 项目），按名称排序。 */
        internal fun mergeAll(
            builtin: List<Skill>,
            global: List<Skill>,
            project: List<Skill>
        ): List<SkillEntry> {
            val byName = LinkedHashMap<String, SkillEntry>()
            builtin.forEach { byName[it.name.lowercase()] = SkillEntry(it, SkillScope.BUILTIN) }
            global.forEach { byName[it.name.lowercase()] = SkillEntry(it, SkillScope.GLOBAL) }
            project.forEach { byName[it.name.lowercase()] = SkillEntry(it, SkillScope.PROJECT) }
            return byName.values.sortedBy { it.skill.name.lowercase() }
        }

        /** 过滤禁用技能（禁用名单已归一化为小写）。 */
        internal fun filterDisabled(entries: List<SkillEntry>, disabled: Set<String>): List<SkillEntry> =
            entries.filterNot { it.skill.name.lowercase() in disabled }
    }
}
