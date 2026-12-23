package com.aharou.feature.agent.domain.prompt

import android.content.Context
import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.domain.container.ContainerInstaller
import com.aharou.feature.agent.domain.rule.RuleFiles
import com.aharou.feature.workspace.domain.ProjectAharouRoot
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/** 片段来源，优先级从高到低：项目 > 全局 > 本地 > 内置。 */
enum class PromptFragmentSource { PROJECT, GLOBAL, LOCAL, BUILTIN }

/** 一个编号最终生效的片段。 */
data class PromptFragment(
    val number: Int,
    val title: String,
    val source: PromptFragmentSource,
    val content: String,
    /** 生效层文件；来源为内置时为 null。 */
    val file: File?,
    /** 正文开头的 `<!-- ... -->` 注释，作为列表摘要。 */
    val description: String,
    /** 该片段本轮是否会被注入：关掉的片段仍在列表里，只是不进系统提示词。 */
    val enabled: Boolean = true
) {
    val stableReorderKey: String
        get() = "prompt:$number"

    /** 自定义来源（可删、可改）；内置与本地副本只能关开关或另存覆盖。 */
    val custom: Boolean
        get() = source == PromptFragmentSource.PROJECT || source == PromptFragmentSource.GLOBAL

    val body: String
        get() = content.replace(LEADING_COMMENT, "")

    companion object {
        private val LEADING_COMMENT = Regex("(?s)^\\s*<!--.*?-->\\s*")

        fun composeContent(description: String, body: String): String =
            if (description.isBlank()) body else "<!-- ${description.trim().replace("-->", "-- >")} -->\n$body"
    }

    /** 生效层是否可写（项目/全局可写，本地/内置只读）。 */
    val editable: Boolean
        get() = source == PromptFragmentSource.PROJECT || source == PromptFragmentSource.GLOBAL
}

/** 按需片段（`prompts/agent/` 下的单个 md）：无数字身份，按名称覆盖，用到时才读取。 */
data class PromptAuxFragment(
    val name: String,
    val title: String,
    val source: PromptFragmentSource,
    val enabled: Boolean,
    val content: String
)

/**
 * 提示词片段的四级来源解析：同一编号只生效优先级最高的一层。
 *
 * - 项目：工作区 `.aharou/prompts.custom/`（远程走 [ProjectAharouRoot] 私有目录）
 * - 全局：`<aharouDir>/prompts.custom/`
 * - 本地：`<aharouDir>/prompts/`（启动时从内置释放的副本）
 * - 内置：`assets/prompts/`
 *
 * 编号即身份（文件名前两位数字），只在没有显式顺序时决定拼接顺序。
 */
@Singleton
class PromptFragmentCatalog @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val containerInstaller: ContainerInstaller,
    private val projectAharouRoot: ProjectAharouRoot,
    private val promptFileResolver: PromptFileResolver
) {

    private val globalDir: File get() = File(containerInstaller.aharouDir, CUSTOM_DIR)
    private val localDir: File get() = File(containerInstaller.aharouDir, LOCAL_DIR)

    /** 某工作区对应的项目层目录；无工作区返回 null。 */
    private fun projectDir(projectRoot: String?): File? =
        projectRoot?.takeIf { it.isNotBlank() }
            ?.let { File(projectAharouRoot.forPath(it), CUSTOM_DIR) }

    /** 编辑/新增的写入层：有工作区写项目层，否则写全局层。 */
    fun writableDir(projectRoot: String?): File = projectDir(projectRoot) ?: globalDir

    @Synchronized
    fun list(projectRoot: String?): List<PromptFragment> {
        val builtin = builtinFiles()
        val project = numberedFragments(projectDir(projectRoot))
        val global = numberedFragments(globalDir)
        val numbers = LinkedHashSet<Int>().apply {
            addAll(builtin.keys)
            addAll(project.keys)
            addAll(global.keys)
        }
        // 关闭标记项目层与全局层各记一份，任一层关掉就不注入（关闭的语义是「别给我用」，无需逐层叠加）。
        val disabled = (projectDir(projectRoot)?.let { PromptFragmentResolver.disabledNumbers(it) } ?: emptySet()) +
            PromptFragmentResolver.disabledNumbers(globalDir)
        val builtinOff = isBuiltinDisabled()
        val ordered = PromptFragmentResolver.ordered(
            numbers, PromptFragmentResolver.readOrder(projectDir(projectRoot)), PromptFragmentResolver.readOrder(globalDir)
        )
        return ordered.mapNotNull { number ->
            resolve(number, builtin, project, global)?.let { fragment ->
                fragment.copy(enabled = number !in disabled && !(builtinOff && !fragment.custom))
            }
        }
    }

    fun fragment(number: Int, projectRoot: String?): PromptFragment? = resolve(
        number,
        builtinFiles(),
        numberedFragments(projectDir(projectRoot)),
        numberedFragments(globalDir)
    )

    /** 界面和注入共用生效顺序，关闭只影响注入。 */
    fun renderStatic(projectRoot: String?): String =
        list(projectRoot)
            .filter { it.enabled }
            .mapNotNull { it.content.replace(LEADING_COMMENT, "").trim().takeIf { text -> text.isNotEmpty() } }
            .joinToString("\n\n")

    /** 「仅自定义片段」模式：只取项目层与全局层的自定义片段正文。 */
    fun renderCustomOnly(projectRoot: String?): String =
        list(projectRoot)
            .filter { it.custom && it.enabled }
            .mapNotNull { it.content.replace(LEADING_COMMENT, "").trim().takeIf { text -> text.isNotEmpty() } }
            .joinToString("\n\n")

    /** 是否存在「完全禁用内置提示词」标记（全局层）。 */
    fun isBuiltinDisabled(): Boolean = PromptFragmentResolver.isBuiltinDisabled(globalDir)

    /**
     * 提示词页上的按需片段列表。只列真会进对话的那几个：起标题/压缩/记忆整理这类内部一次性提示词
     * 关掉只会让对应功能悄悄退化，不值得给开关，但仍可用 `prompts.custom/agent/<同名>` 覆盖。
     */
    fun auxFragments(projectRoot: String?): List<PromptAuxFragment> {
        return AUX_NAMES.mapNotNull { name ->
            val (source, content) = runCatching { promptFileResolver.resolveRaw(name, projectRoot) }.getOrNull()
                ?: return@mapNotNull null
            PromptAuxFragment(
                name = name,
                // 片段名带 `-`，不能用 titleOf（它按第一个 `-` 切，会切成 mode）
                title = name.substringAfterLast('/').removeSuffix(".md"),
                source = source,
                enabled = !promptFileResolver.isDisabled(name, projectRoot),
                content = content
            )
        }
    }

    /** 按需片段的覆盖写入：写到 [target] 指定层（项目/全局），同名文件即覆盖。 */
    @Synchronized
    fun saveAuxOverride(
        name: String,
        content: String,
        projectRoot: String?,
        target: PromptFragmentSource,
        expected: PromptAuxFragment? = null
    ): Boolean = try {
        require(name in AUX_NAMES)
        val dir = when (target) {
            PromptFragmentSource.PROJECT -> requireNotNull(projectDir(projectRoot))
            PromptFragmentSource.GLOBAL -> globalDir
            else -> error(target)
        }
        if (expected != null) check(promptFileResolver.resolveRaw(name, projectRoot) == (expected.source to expected.content))
        PromptFragmentResolver.writeAtomic(File(dir, name), content)
        true
    } catch (e: Exception) {
        FileLogger.e(TAG, "写按需片段失败: $name", e)
        false
    }

    /** 按需片段的启用/关闭；标记与数字片段同在 `.disabled/`，键是片段文件名。 */
    fun setAuxEnabled(name: String, enabled: Boolean, projectRoot: String?): Boolean {
        if (name !in AUX_NAMES) return false
        val ok = PromptFragmentResolver.setNamedDisabled(globalDir, name, !enabled) &&
            (!enabled || projectDir(projectRoot)?.let { PromptFragmentResolver.setNamedDisabled(it, name, false) } != false)
        if (!ok) FileLogger.e(TAG, "切换按需片段开关失败: $name")
        return ok
    }

    /** 被关掉的动态注入区块：`prompts.custom/.disabled-blocks/<key>` 存在即关。 */
    fun disabledBlocks(): Set<String> =
        File(globalDir, BLOCK_DIR).listFiles()
            ?.filter { it.isFile }
            ?.map { it.name }
            ?.toSet()
            ?: emptySet()

    /** 开关一个动态注入区块（全局偏好，不跟随工作区）。 */
    fun setBlockEnabled(block: InjectionBlock, enabled: Boolean): Boolean =
        PromptFragmentResolver.setMarker(File(File(globalDir, BLOCK_DIR), block.key), !enabled)

    /**
     * 保存某编号的覆盖。
     *
     * - [target] 指定写入层（项目/全局）；null 表示写到该编号当前生效的层（只读层则回落可写层）。
     * - [previousNumber] 编辑时若改了编号，传原编号，用于清掉旧编号的覆盖。
     * - 不跨层搬走原件；改号或新建时不覆盖其他身份。
     */
    @Synchronized
    fun saveOverride(
        number: Int,
        title: String,
        content: String,
        projectRoot: String?,
        target: PromptFragmentSource? = null,
        previousNumber: Int? = null,
        expected: PromptFragment? = null
    ): Boolean {
        if (number !in 0..99 || title.isBlank()) return false
        val project = projectDir(projectRoot)
        val previous = previousNumber?.let { fragment(it, projectRoot) ?: return false }
        if (expected != null && previous?.copy(enabled = expected.enabled) != expected) return false
        val dir = when (target) {
            PromptFragmentSource.PROJECT -> project ?: return false
            PromptFragmentSource.GLOBAL -> globalDir
            null -> previous?.takeIf { it.editable }?.file?.parentFile ?: writableDir(projectRoot)
            else -> return false
        }
        val old = previous?.takeIf { it.editable && it.file?.parentFile == dir }?.file
        val destination = File(dir, "%02d-%s.md".format(java.util.Locale.ROOT, number, sanitizeTitle(title)))
        val existing = dir.listFiles()?.filter { it.isFile && PromptFragmentResolver.parseNumber(it.name) == number }.orEmpty()
        if (existing.any { it != old }) return false
        if (number != previousNumber && (number in builtinFiles() || number in numberedFragments(project) ||
                number in numberedFragments(globalDir))) return false
        return try {
            val before = linkedMapOf<File, ByteArray>()
            val after = linkedMapOf(destination to content.toByteArray())
            if (old != null) before[old] = checkNotNull(previous).content.toByteArray()
            if (previousNumber != null && previousNumber != number) {
                val keepOld = old == null || previousNumber in builtinFiles() ||
                    (dir != globalDir && previousNumber in numberedFragments(globalDir))
                migrateMetadata(dir, project, previousNumber, number, keepOld, before, after)
            }
            RuleFiles.applyChanges(before, after) {
                val files = checkNotNull(dir.listFiles())
                check(files.none { it != destination && it.isFile && PromptFragmentResolver.parseNumber(it.name) == number })
            }
            true
        } catch (e: Exception) {
            FileLogger.e(TAG, "写提示词覆盖失败: $number", e)
            false
        }
    }

    private fun migrateMetadata(
        dir: File, project: File?, from: Int, to: Int, keepOld: Boolean,
        before: MutableMap<File, ByteArray>, after: MutableMap<File, ByteArray>
    ) {
        val resolver = PromptFragmentResolver
        // 开关默认写在全局层；项目改号只能继承关闭状态，不能替其他工作区开启旧号。
        val markers = listOfNotNull(project, globalDir).distinct().map { resolver.disabledMarker(it, from) }
            .filter { it.isFile }
        for (marker in markers) {
            val source = checkNotNull(marker.parentFile?.parentFile)
            val target = if (dir == project) dir else source
            val next = resolver.disabledMarker(target, to)
            if (!next.isFile) after[next] = byteArrayOf()
            if (!keepOld && source == target) before[marker] = marker.readBytes()
        }
        for (layer in listOfNotNull(dir, project).distinct()) {
            val file = resolver.orderFile(layer)
            if (!file.isFile || file.length() > 1024) continue
            val snapshot = file.readBytes()
            val order = resolver.parseOrder(snapshot.toString(Charsets.UTF_8))
            if (from !in order) continue
            before[file] = snapshot
            after[file] = order.filterNot { it == to }.joinToString("\n") {
                when {
                    it != from -> it.toString()
                    keepOld -> "$to\n$from"
                    else -> to.toString()
                }
            }.toByteArray()
        }
    }

    @Synchronized
    fun reorder(reordered: List<PromptFragment>, projectRoot: String?): Boolean {
        val numbers = reordered.map { it.number }
        if (numbers.isEmpty() || numbers.sorted() != list(projectRoot).map { it.number }.sorted()) return false
        val dir = writableDir(projectRoot)
        return try {
            PromptFragmentResolver.writeAtomic(PromptFragmentResolver.orderFile(dir), numbers.joinToString("\n"))
            true
        } catch (e: Exception) {
            FileLogger.e(TAG, "重排提示词失败", e)
            false
        }
    }

    // 重置还会删除同号被遮蔽的文件，不能等用户确认之后才读取它们的版本。
    @Synchronized
    fun resetTargets(projectRoot: String?, fragments: List<PromptFragment>): List<PromptFragment> {
        val visible = fragments.filter { it.editable }.associateBy { it.file }
        val project = projectDir(projectRoot)
        return overrideFiles(projectRoot).map { file ->
            visible[file] ?: checkNotNull(readFragment(
                file, checkNotNull(PromptFragmentResolver.parseNumber(file.name)),
                if (file.parentFile == project) PromptFragmentSource.PROJECT else PromptFragmentSource.GLOBAL
            ))
        }
    }

    private fun overrideFiles(projectRoot: String?): Set<File> =
        listOfNotNull(projectDir(projectRoot), globalDir).distinct().flatMap { dir ->
            if (!dir.exists()) emptyList() else checkNotNull(dir.listFiles()).filter {
                it.isFile && PromptFragmentResolver.parseNumber(it.name) != null
            }
        }.toSet()

    @Synchronized
    fun deleteOverrides(projectRoot: String?, expected: List<PromptFragment>, reset: Boolean): Boolean {
        if (expected.isEmpty() || expected.any { !it.editable }) return false
        return try {
            val current = list(projectRoot).filter { it.editable }
            val targets = if (reset) resetTargets(projectRoot, current) else current
            val byFile = targets.associateBy { it.file }
            if (reset && byFile.size != expected.size) return false
            val before = linkedMapOf<File, ByteArray>()
            for (item in expected) {
                val file = item.file ?: return false
                if (file in before || byFile[file]?.copy(enabled = item.enabled) != item) return false
                before[file] = item.content.toByteArray()
            }
            RuleFiles.applyChanges(before, emptyMap()) {
                if (reset) check(overrideFiles(projectRoot).isEmpty())
            }
            true
        } catch (e: Exception) {
            FileLogger.e(TAG, "删除提示词失败", e)
            false
        }
    }

    /** 切换「完全禁用内置提示词」标记（全局层）。 */
    fun setBuiltinDisabled(disabled: Boolean): Boolean =
        PromptFragmentResolver.setMarker(File(globalDir, PromptFragmentResolver.DISABLE_BUILTIN_FILE), disabled)

    /**
     * 单个片段的启用/关闭。标记统一写在全局层（这是跨项目的偏好，不跟随当前工作区），
     * 读取时项目层与全局层都认同——手工放在项目层 `.disabled/` 里的标记同样生效。
     */
    @Synchronized
    fun setFragmentEnabled(number: Int, enabled: Boolean, projectRoot: String?): Boolean {
        val ok = PromptFragmentResolver.setDisabled(globalDir, number, !enabled) &&
            (!enabled || projectDir(projectRoot)?.let { PromptFragmentResolver.setDisabled(it, number, false) } != false)
        if (!ok) FileLogger.e(TAG, "切换片段开关失败: $number")
        return ok
    }

    @Synchronized
    private fun resolve(
        number: Int,
        builtin: Map<Int, String>,
        project: Map<Int, File>,
        global: Map<Int, File>
    ): PromptFragment? {
        project[number]?.let { return readFragment(it, number, PromptFragmentSource.PROJECT) }
        global[number]?.let { return readFragment(it, number, PromptFragmentSource.GLOBAL) }
        builtin[number]?.let { name ->
            File(localDir, name).takeIf { it.isFile }?.let {
                return readFragment(it, number, PromptFragmentSource.LOCAL)
            }
            readAsset(name)?.let { content ->
                return PromptFragment(
                    number,
                    titleOf(name),
                    PromptFragmentSource.BUILTIN,
                    content,
                    null,
                    extractDescription(content)
                )
            }
        }
        return null
    }

    private fun readFragment(file: File, number: Int, source: PromptFragmentSource): PromptFragment? =
        readText(file)?.let { content ->
            PromptFragment(number, titleOf(file.name), source, content, file, extractDescription(content))
        }

    /** 目录顶层 `<两位数字>-<名称>.md`，按编号去重（同编号取字典序首个）。 */
    private fun numberedFragments(dir: File?): Map<Int, File> =
        dir?.let { PromptFragmentResolver.numberedFragments(it).toMap() }.orEmpty()

    /** `assets/prompts` 顶层带编号的 md：编号 → 文件名。 */
    private fun builtinFiles(): Map<Int, String> {
        val names = runCatching { context.assets.list(ASSET_DIR)?.toList() }.getOrNull() ?: return emptyMap()
        val byNumber = LinkedHashMap<Int, String>()
        names.filter { it.endsWith(".md") }.sorted().forEach { name ->
            PromptFragmentResolver.parseNumber(name)?.let { byNumber.putIfAbsent(it, name) }
        }
        return byNumber
    }

    private fun readAsset(name: String): String? = runCatching {
        context.assets.open("$ASSET_DIR/$name").bufferedReader().use { it.readText() }
    }.getOrNull()

    private fun readText(file: File): String? = runCatching { file.readText() }.getOrNull()

    private fun titleOf(fileName: String): String {
        val base = fileName.removeSuffix(".md")
        return base.substringAfter('-', missingDelimiterValue = base)
    }

    /** 正文开头的 `<!-- ... -->` 注释即摘要（内置片段都带一行）。 */
    private fun extractDescription(content: String): String =
        DESCRIPTION.find(content)?.groupValues?.get(1)?.trim().orEmpty()

    private fun sanitizeTitle(title: String): String =
        title.trim().replace(Regex("[^A-Za-z0-9._\\u4e00-\\u9fa5-]"), "-").take(40).ifBlank { "fragment" }

    private companion object {
        const val TAG = "PromptFragmentCatalog"
        const val ASSET_DIR = "prompts"
        const val CUSTOM_DIR = "prompts.custom"
        const val LOCAL_DIR = "prompts"
        const val BLOCK_DIR = ".disabled-blocks"

        /** 页面上可开关的按需片段（会进对话的那几个）。 */
        val AUX_NAMES = listOf(
            "agent/plan-mode.md",
            "agent/auto-mode.md",
            "agent/subagent-base.md",
            "agent/memory-discipline.md",
            "agent/stuck-nudge.md",
            "agent/workspace-android.md",
            "agent/workspace-flutter.md",
            "agent/workspace-node.md"
        )
        val LEADING_COMMENT = Regex("(?s)^\\s*<!--.*?-->\\s*")
        val DESCRIPTION = Regex("^\\s*<!--\\s*(.*?)\\s*-->", RegexOption.DOT_MATCHES_ALL)
    }
}
