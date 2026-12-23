package com.aharou.feature.agent.domain.rule

import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.domain.prompt.PromptFileResolver
import com.aharou.feature.agent.domain.provider.OneShotProviderFactory
import com.aharou.feature.agent.domain.model.AgentMessage
import java.io.File
import java.nio.file.FileAlreadyExistsException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json

/**
 * 规则整理器：把工作区里的规则文件读一遍，交给模型做「合并重复 / 删除过时 / 同主题归并」，
 * 再按既有文件结构写回。
 *
 * 三条原则与记忆整理一致：只做整理不新增、拿不准就保留、改之前留备份。
 * 落点由代码决定（主文件仍走 [RuleFiles.activeFile] 那套口径），模型只负责内容。
 */
@Singleton
class RuleCurator @Inject constructor(
    private val oneShotProviderFactory: OneShotProviderFactory,
    private val promptFileResolver: PromptFileResolver,
) {

    @Serializable
    private data class FragmentPayload(val name: String, val content: String)

    @Serializable
    private data class CuratorPayload(
        val main: String,
        val fragments: List<FragmentPayload>,
        val mergedInto: Map<String, String> = emptyMap(),
        val notes: List<String> = emptyList(),
    )

    data class Result(
        val changed: Boolean,
        val notes: List<String> = emptyList(),
        val backupDir: String? = null,
        val error: String? = null,
    )

    /**
     * 整理 [dir] 下的规则文件。没有任何规则文件、内容过小或模型不可用时直接返回，
     * 不改动磁盘。失败一律静默返回 [Result.error]，由调用方决定要不要提示。
     */
    suspend fun curate(dir: File, global: Boolean = false): Result = withContext(Dispatchers.IO) {
        val context = currentCoroutineContext()
        val original = try {
            synchronized(RuleFiles) { RuleFiles.snapshot(dir, MAX_INPUT_CHARS * 4) }
        } catch (e: Exception) {
            FileLogger.w(TAG, "规则读取失败，放弃本次整理", e)
            return@withContext Result(changed = false, error = "读取失败，未改动")
        }
        if (original.files.isEmpty()) return@withContext Result(changed = false)
        val mainFile = original.main
        val input = buildString {
            mainFile?.let { append("### ${it.name}\n").append(original.text(it)).appendLine() }
            original.fragments.forEach { (name, file) ->
                append("### rules.d/$name\n").append(original.text(file)).appendLine()
            }
        }
        if (input.length > MAX_INPUT_CHARS) {
            FileLogger.w(TAG, "规则内容超过整理上限，跳过：${input.length} 字符")
            return@withContext Result(changed = false, error = "规则内容过多，先手动精简再整理")
        }

        context.ensureActive()
        val provider = oneShotProviderFactory.create(null)
            ?: return@withContext Result(changed = false, error = "没有可用的 AI 供应商")
        val raw = runCatching {
            withTimeout(TIMEOUT_MS) {
                provider.complete(
                    systemPrompt = promptFileResolver.resolve(PROMPT_NAME),
                    messages = listOf(AgentMessage.UserMessage(content = input)),
                    tools = emptyList(),
                ).content
            }
        }.getOrElse { e ->
            context.ensureActive()
            FileLogger.w(TAG, "规则整理调用失败", e)
            return@withContext Result(changed = false, error = e.message ?: "整理失败")
        }

        context.ensureActive()
        val payload = parse(raw) ?: run {
            FileLogger.w(TAG, "规则整理结果无法解析，保持原样")
            return@withContext Result(changed = false, error = "整理结果格式不对，未改动")
        }
        val fragments = payload.fragments.associateBy { it.name }
        val invalidName = fragments.keys.any { it !in original.fragments && !RuleFiles.fragmentPattern.matches(it) }
        if (fragments.size != payload.fragments.size || invalidName) {
            return@withContext Result(changed = false, error = "片段名称无效，未改动")
        }

        val mainText = payload.main.trim()
        if (mainText.isEmpty()) return@withContext Result(changed = false, error = "整理结果为空，未改动")
        if (mainText == mainFile?.let(original::text)?.trim() && original.fragments.keys == fragments.keys &&
            original.fragments.all { (name, file) -> original.text(file).trim() == fragments.getValue(name).content.trim() }
        ) return@withContext Result(changed = false)

        val target = mainFile ?: File(dir, RuleFiles.DEFAULT_MAIN)
        if (mainFile == null && target.exists()) return@withContext Result(changed = false, error = "规则主文件刚发生变化，未改动")
        val fragmentDir = File(dir, RuleFiles.FRAGMENT_DIR)
        val updated = linkedMapOf(target to (mainText + "\n").toByteArray())
        fragments.forEach { (name, fragment) ->
            updated[File(fragmentDir, name)] = (fragment.content.trimEnd() + "\n").toByteArray()
        }
        val expected = RuleSnapshot(target, updated)
        // 普通约定未必含有命令或步骤，不能只靠操作校验来判断漏项。
        val missing = original.fragments.keys - fragments.keys
        if (!payload.mergedInto.keys.containsAll(missing) || original.fragments.any { (name, file) ->
                val previous = original.text(file).trim()
                if (name in fragments) {
                    previous.isNotEmpty() && fragments.getValue(name).content.isBlank()
                } else {
                    val destination = payload.mergedInto[name] ?: return@any true
                    val retained = if (destination == target.name) mainText else fragments[destination]?.content
                    previous.isEmpty() || retained == null || !retained.lineSequence().joinToString("\n")
                        .contains(previous.lineSequence().joinToString("\n"))
                }
            }
        ) return@withContext Result(changed = false, error = "RULE_FRAGMENTS_MISSING")
        if (!RuleOperationRetention.preserves(original, expected)) {
            // 规则可能含私有参数，日志和返回值都不带原文。
            FileLogger.w(TAG, "整理稿未保留操作示例或步骤，保留原规则")
            return@withContext Result(changed = false, error = "RULE_OPERATIONS_CHANGED")
        }
        try {
            synchronized(RuleFiles) {
                context.ensureActive()
                if (!original.matches(RuleFiles.snapshot(dir))) return@withContext Result(changed = false)
                val backupRoot = try {
                    RuleFiles.backup(dir, original, global)
                } catch (e: Exception) {
                    FileLogger.w(TAG, "规则备份失败，放弃本次整理", e)
                    return@withContext Result(changed = false, error = "备份失败，未改动")
                }
                context.ensureActive()
                if (!original.matches(RuleFiles.snapshot(dir))) return@withContext Result(changed = false)
                RuleFiles.applyChanges(original.files, updated) {
                    context.ensureActive()
                    check(expected.matches(RuleFiles.snapshot(dir))) { "Rule files changed" }
                }
                FileLogger.i(TAG, "规则整理完成：主文件 ${target.name}，片段 ${fragments.size} 个")
                Result(changed = true, notes = payload.notes, backupDir = backupRoot.absolutePath)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            FileLogger.e(TAG, "写入整理结果失败", e)
            Result(changed = false, error = if (e is FileAlreadyExistsException) "整理目标已存在，未覆盖"
                else "写入失败：${e.message ?: "未知错误"}")
        }
    }

    private fun parse(raw: String): CuratorPayload? {
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return runCatching {
            json.decodeFromString<CuratorPayload>(raw.substring(start, end + 1))
        }.getOrNull()
    }

    private companion object {
        const val TAG = "RuleCurator"
        const val PROMPT_NAME = "agent/rule-curator.md"

        /** 整理一次最多送进去多少字符；规则本来就该精简，超过说明该人先动手了。 */
        const val MAX_INPUT_CHARS = 60_000
        const val TIMEOUT_MS = 180_000L

        val json = Json { ignoreUnknownKeys = true }
    }
}
