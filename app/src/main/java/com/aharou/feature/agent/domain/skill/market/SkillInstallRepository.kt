package com.aharou.feature.agent.domain.skill.market

import com.aharou.core.util.FileLogger
import com.aharou.core.util.writeTextSafely
import com.aharou.feature.agent.domain.container.ContainerInstaller
import com.aharou.feature.agent.domain.container.RemoteSshConnection
import com.aharou.feature.agent.domain.skill.AppLanguageProvider
import com.aharou.feature.agent.domain.skill.SkillDirectoryScanner
import com.aharou.feature.agent.domain.skill.SkillRepository
import com.aharou.feature.agent.domain.skill.SkillScope
import com.aharou.feature.plugin.domain.SemVer
import com.aharou.feature.settings.data.repository.ExecutionMode
import com.aharou.feature.settings.data.repository.ExecutionModeHolder
import com.aharou.feature.workspace.data.repository.WorkspaceRepository
import com.aharou.feature.workspace.domain.FileAccessProvider
import com.aharou.feature.workspace.domain.LocalFileAccess
import com.aharou.feature.workspace.domain.RemoteSftpFileAccess
import java.io.File
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class SkillInstallRecord(
    val source: String = "",
    val version: String = "",
    val installedAt: Long = 0L
)

@Serializable
internal data class SkillInstallRoot(val scope: SkillScope, val environment: String, val workspace: String)

@Serializable
internal data class ScopedSkillInstall(
    val root: SkillInstallRoot,
    val name: String,
    val host: String,
    val repo: String,
    val branch: String,
    val dir: String,
    val isDirectory: Boolean,
    val record: SkillInstallRecord
) {
    fun matches(skill: MarketSkill): Boolean = !skill.needsLocate &&
        name == skill.name.lowercase() && record.source == skill.sourceId &&
        host == skill.host && repo == skill.repo && branch == skill.branch && dir == skill.dir &&
        isDirectory == skill.isDirectory
}

@Serializable
internal data class SkillInstallData(
    // 老记录没有安装位置与仓库，不能把第一个打开市场的工作区认成安装者。
    val installed: Map<String, SkillInstallRecord> = emptyMap(),
    val scoped: List<ScopedSkillInstall> = emptyList()
) {
    fun without(root: SkillInstallRoot, names: Set<String>) =
        copy(scoped = scoped.filterNot { it.root == root && it.name in names })

    fun withImported(root: SkillInstallRoot, skill: MarketSkill, imported: List<String>, now: Long): SkillInstallData {
        val names = imported.mapTo(mutableSetOf()) { it.lowercase() }
        val remaining = without(root, names)
        return remaining.copy(scoped = remaining.scoped + names.map { name ->
            // 附带导入的其它技能没有自己的版本号，不能拿主条目的版本冒充。
            val version = if (name == skill.name.lowercase()) skill.version else ""
            ScopedSkillInstall(
                root, name, skill.host, skill.repo, skill.branch, skill.dir, skill.isDirectory,
                SkillInstallRecord(skill.sourceId, version, now)
            )
        })
    }

    fun moved(from: SkillInstallRoot, to: SkillInstallRoot, name: String): SkillInstallData {
        val key = name.lowercase()
        val old = scoped.find { it.root == from && it.name == key }
        val remaining = without(from, setOf(key)).without(to, setOf(key))
        return if (old == null) remaining else remaining.copy(scoped = remaining.scoped + old.copy(root = to))
    }

    fun snapshot(present: Map<SkillInstallRoot, Set<String>>): SkillInstallSnapshot {
        // 扫描失败与真正的空目录都可能返回空集。只过滤本次视图，不据此改写持久化记录。
        val visible = scoped.filter { it.name in present[it.root].orEmpty() }
        val projectNames = present.entries.firstOrNull { it.key.scope == SkillScope.PROJECT }?.value.orEmpty()
        return SkillInstallSnapshot(visible.associateBy { it.root.scope to it.name }, projectNames)
    }
}

internal class SkillInstallSnapshot(
    private val records: Map<Pair<SkillScope, String>, ScopedSkillInstall> = emptyMap(),
    private val projectNames: Set<String> = emptySet()
) {
    fun record(skill: MarketSkill, scope: SkillScope): SkillInstallRecord? =
        records[scope to skill.name.lowercase()]?.takeIf { it.matches(skill) }?.record

    fun effective(): Map<String, SkillInstallRecord> = records.values
        .filter { it.root.scope == SkillScope.PROJECT || it.name !in projectNames }
        .associate { it.name to it.record }
}

internal fun SkillInstallRecord.hasUpdate(candidate: String): Boolean {
    val current = parseSkillVersion(version) ?: return false
    val available = parseSkillVersion(candidate) ?: return false
    return available > current
}

private fun parseSkillVersion(version: String): SemVer? {
    val raw = version.trim()
    val text = if (raw.startsWith("v", ignoreCase = true)) raw.drop(1) else raw
    val numbers = text.substringBefore('-').substringBefore('+')
    val padding = when (numbers.count { it == '.' }) {
        0 -> ".0.0"
        1 -> ".0"
        else -> ""
    }
    return SemVer.parse(numbers + padding + text.removePrefix(numbers))
}

internal class SkillInstallLocation(
    val environment: String,
    val workspace: String,
    private val global: FileAccessProvider,
    private val project: FileAccessProvider?
) {
    val hasProjectAccess: Boolean get() = workspace.isNotBlank() && project != null
    fun root(scope: SkillScope) = SkillInstallRoot(scope, environment, if (scope == SkillScope.PROJECT) workspace else "")
    fun provider(scope: SkillScope): FileAccessProvider? = if (scope == SkillScope.PROJECT) project else global
}

@Singleton
class SkillInstallRepository @Inject constructor(
    private val containerInstaller: ContainerInstaller,
    private val workspaceRepository: WorkspaceRepository,
    private val executionMode: ExecutionModeHolder,
    private val remoteConnection: RemoteSshConnection,
    private val localFiles: LocalFileAccess,
    private val remoteFiles: RemoteSftpFileAccess,
    private val skills: SkillRepository,
    private val language: AppLanguageProvider
) {
    private fun file(): File = File(containerInstaller.aharouDir, FILE_NAME)

    internal fun location(): SkillInstallLocation? {
        val mode = executionMode.currentMode()
        val path = workspaceRepository.currentPath()
        if (mode == ExecutionMode.REMOTE_SSH) {
            if (path.isBlank()) return null
            val snapshot = remoteConnection.fileAccessSnapshot ?: return null
            val config = snapshot.config
            val files = remoteFiles.forWorkspace(path)
            if (remoteConnection.fileAccessSnapshot !== snapshot || executionMode.currentMode() != mode ||
                workspaceRepository.currentPath() != path
            ) return null
            val identity = listOf(config.host, config.port.toString(), config.username).joinToString("\u0000")
            val key = MessageDigest.getInstance("SHA-256").digest(identity.toByteArray()).joinToString("") { "%02x".format(it) }
            return SkillInstallLocation("ssh:$key", path, files, files)
        }
        val local = localFiles.forWorkspace(path)
        val project = if (path.isBlank()) {
            null
        } else {
            runCatching { workspaceRepository.treeAccess(path) ?: local }.getOrElse {
                FileLogger.w(TAG, "工作区访问授权不可用", it)
                null
            }
        }
        if (executionMode.currentMode() != mode || workspaceRepository.currentPath() != path) return null
        return SkillInstallLocation("local", path, local, project)
    }

    internal fun snapshot(location: SkillInstallLocation?): SkillInstallSnapshot {
        if (location == null) return SkillInstallSnapshot()
        val data = read() ?: return SkillInstallSnapshot()
        val scopes = buildList {
            add(SkillScope.GLOBAL)
            if (location.hasProjectAccess) add(SkillScope.PROJECT)
        }
        if (data.scoped.none { it.root.scope in scopes && it.root == location.root(it.root.scope) }) {
            return SkillInstallSnapshot()
        }
        val present = scopes.associate { scope ->
            val provider = location.provider(scope)
            val names = if (provider == null) {
                emptySet()
            } else {
                SkillDirectoryScanner.scan(provider, skills.skillsRoot(scope), language.promptCode)
                    .mapTo(mutableSetOf()) { it.name.lowercase() }
            }
            location.root(scope) to names
        }
        return data.snapshot(present)
    }

    /** 与扩展聚合页按项目优先的合并视图一致。 */
    fun all(): Map<String, SkillInstallRecord> = snapshot(location()).effective()
    fun record(name: String): SkillInstallRecord? = all()[name.lowercase()]

    internal fun save(root: SkillInstallRoot, skill: MarketSkill, imported: List<String>) =
        update { it.withImported(root, skill, imported, System.currentTimeMillis()) }

    internal fun remove(root: SkillInstallRoot, names: Collection<String>) =
        update { it.without(root, names.mapTo(mutableSetOf()) { name -> name.lowercase() }) }

    internal fun move(from: SkillInstallRoot, to: SkillInstallRoot, name: String) =
        update { it.moved(from, to, name) }

    @Synchronized
    private fun read(): SkillInstallData? {
        val f = file()
        if (!f.exists()) return SkillInstallData()
        return runCatching {
            json.decodeFromString<SkillInstallData>(f.readText(Charsets.UTF_8))
        }.getOrElse {
            FileLogger.w(TAG, "安装记录解析失败：${it.message}")
            null
        }
    }

    @Synchronized
    private fun update(change: (SkillInstallData) -> SkillInstallData) {
        val before = read() ?: return
        val after = change(before)
        if (before == after) return
        runCatching {
            val f = file()
            f.parentFile?.mkdirs()
            check(f.writeTextSafely(json.encodeToString(after), TAG))
        }.onFailure { FileLogger.e(TAG, "写入安装记录失败", it) }
    }

    private companion object {
        const val TAG = "SkillInstallRepository"
        const val FILE_NAME = "skill-installs.json"
        val json = Json { ignoreUnknownKeys = true; prettyPrint = true }
    }
}
