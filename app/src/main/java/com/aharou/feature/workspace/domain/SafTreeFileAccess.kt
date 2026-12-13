package com.aharou.feature.workspace.domain

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract as Docs
import android.provider.DocumentsContract.Document as Doc
import com.aharou.core.util.boundedLines
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.charset.Charset
import java.util.UUID

internal fun childDocumentId(parent: String, name: String): String {
    require(isValidFileEntryName(name) && '\u0000' !in name)
    val base = parent.trimEnd('/')
    return if (base.endsWith(':')) base + name else "$base/$name"
}

internal fun treeRelativePath(path: String, root: String, home: String): String? {
    val aliases = listOf(WorkspacePathMapper.CONTAINER_ROOT, home.trimEnd('/') + "/workspace", "/root/workspace", root)
    val base = aliases.firstOrNull { path == it || path.startsWith("$it/") }
    val relative = when {
        base != null -> path.removePrefix(base)
        path.startsWith('/') || path == "~" || path.startsWith("~/") -> return null
        else -> path
    }
    return relative.split('/').filterNot { it.isEmpty() || it == "." }.joinToString("/") {
        require(isValidFileEntryName(it) && '\u0000' !in it)
        it
    }
}

/** 只接受系统外部存储提供方。根路径用于工作区身份，实际 IO 一律使用选择器授予的树。 */
internal class SafTreeFileAccess(
    private val context: Context,
    private val root: String,
    private val tree: Uri,
    private val home: String,
    private val registered: () -> Boolean
) : FileAccessProvider {
    private val resolver = context.contentResolver
    private val rootId = Docs.getTreeDocumentId(tree)
    private val rootUri = Docs.buildDocumentUriUsingTree(tree, rootId)
    private val columns = arrayOf(Doc.COLUMN_DOCUMENT_ID, Doc.COLUMN_DISPLAY_NAME, Doc.COLUMN_MIME_TYPE,
        Doc.COLUMN_SIZE, Doc.COLUMN_LAST_MODIFIED, Doc.COLUMN_FLAGS)

    init {
        require(tree.scheme == "content" && UriPathResolver.toFilePath(context, tree)?.trimEnd('/') == root)
    }

    private data class Node(val uri: Uri, val entry: FileEntry)

    private fun checkGrant() {
        if (!registered() || resolver.persistedUriPermissions.none {
                it.uri == tree && it.isReadPermission && it.isWritePermission
            }) throw SecurityException(tree.authority)
    }

    fun available(): Boolean = runCatching {
        checkGrant()
        val entry = query(rootUri, false).single().entry
        entry.isDirectory && 'w' in entry.permissions
    }.getOrDefault(false)

    fun handles(path: String) = treeRelativePath(path, root, home) != null
    private fun relative(path: String) = requireNotNull(treeRelativePath(path, root, home))
    private fun writablePath(path: String) = relative(path).also { require(it.isNotEmpty()) }

    private fun query(parent: Uri, children: Boolean): List<Node> {
        val id = Docs.getDocumentId(parent)
        val target = if (children) Docs.buildChildDocumentsUriUsingTree(tree, id) else parent
        val cursor = resolver.query(target, columns, null, null, null) ?: throw IOException(target.authority)
        return cursor.use { c ->
            if (c.extras.getBoolean(Docs.EXTRA_LOADING) || c.extras.containsKey(Docs.EXTRA_ERROR)) throw IOException(id)
            buildList {
                while (c.moveToNext()) {
                    val childId = c.getString(0) ?: throw IOException(id)
                    val name = c.getString(1) ?: throw IOException(id)
                    // 不能把提供方返回的外部 ID 或含分隔符的显示名拼回工作区。
                    if (children) {
                        if (childId != childDocumentId(id, name)) throw IOException(id)
                    } else if (childId != id) throw IOException(id)
                    val directory = c.getString(2) == Doc.MIME_TYPE_DIR
                    val flag = if (directory) Doc.FLAG_DIR_SUPPORTS_CREATE else Doc.FLAG_SUPPORTS_WRITE
                    val writable = (c.getInt(5) and flag) != 0
                    val mode = "r" + (if (writable) "w" else "-") + (if (directory) "x" else "-")
                    add(Node(Docs.buildDocumentUriUsingTree(tree, childId),
                        FileEntry(name, directory, c.getLong(3), c.getLong(4), permissions = mode)))
                }
            }
        }
    }

    private fun child(parent: Uri, name: String): Node? {
        val matches = query(parent, true).filter { it.entry.name == name }
        if (matches.size > 1) throw IOException(name)
        return matches.firstOrNull()
    }

    private fun lookup(path: String, createDirs: Boolean = false): Node? {
        checkGrant()
        val rel = relative(path)
        var node = query(rootUri, false).singleOrNull() ?: throw IOException(root)
        if (rel.isEmpty()) return node
        for (name in rel.split('/')) {
            if (!node.entry.isDirectory) throw IOException(name)
            node = child(node.uri, name) ?: if (createDirs) create(node.uri, name, Doc.MIME_TYPE_DIR) else return null
            if (createDirs && !node.entry.isDirectory) throw IOException(name)
        }
        return node
    }

    private fun required(path: String) = lookup(path) ?: throw NoSuchFileException(File(path))
    private fun input(path: String): InputStream = resolver.openInputStream(required(path).uri) ?: throw IOException(path)

    override fun exists(path: String) = lookup(path) != null
    override fun isDirectory(path: String) = lookup(path)?.entry?.isDirectory == true
    override fun isFile(path: String) = lookup(path)?.entry?.isDirectory == false
    override fun fileSize(path: String) = lookup(path)?.entry?.size ?: 0L
    override fun lastModified(path: String) = lookup(path)?.entry?.lastModified ?: 0L
    override fun permissions(path: String) = lookup(path)?.entry?.permissions ?: "---"
    override fun listFiles(path: String): List<FileEntry> = query(required(path).uri, true).map { it.entry }

    override fun listFilesRecursive(path: String, maxDepth: Int): List<String> {
        val start = lookup(path) ?: return emptyList()
        val files = mutableListOf<String>()
        fun visit(dir: Uri, prefix: String, depth: Int) {
            if (depth <= 0) return
            for (node in query(dir, true)) {
                val name = prefix + node.entry.name
                if (node.entry.isDirectory) visit(node.uri, "$name/", depth - 1) else files.add(name)
            }
        }
        if (start.entry.isDirectory) visit(start.uri, "", maxDepth)
        return files
    }

    override fun readBytes(path: String) = input(path).use { it.readBytes() }
    override fun readBytes(path: String, maxBytes: Long) = input(path).use { it.readBytesBounded(maxBytes) }
    override fun readFile(path: String) = input(path).bufferedReader().use { it.readText() }
    override fun readLines(path: String) = boundedLines { input(path).bufferedReader() }
    override fun fingerprint(path: String): String? = if (isFile(path)) sha256Fingerprint(readBytes(path)) else null

    override fun copyToLocal(path: String): File {
        val name = writablePath(path).substringAfterLast('/')
        val dir = File(context.cacheDir, "saf/${UUID.randomUUID()}")
        if (!dir.mkdirs()) throw IOException(name)
        val output = File(dir, name)
        try {
            input(path).use { src -> output.outputStream().use { src.copyTo(it) } }
            return output
        } catch (e: Exception) {
            output.delete()
            dir.delete()
            throw e
        }
    }

    override fun resolvePath(path: String, followFinalLink: Boolean) = File(root, relative(path)).absolutePath
    override fun toDisplayPath(path: String) = (WorkspacePathMapper.CONTAINER_ROOT + "/" + relative(path)).trimEnd('/')
    override fun parentPath(path: String): String? = if (relative(path).isEmpty()) null else toDisplayPath(path).substringBeforeLast('/')
    override fun mkdirs(path: String) { lookup(path, createDirs = true) ?: throw IOException(path) }

    private fun create(parent: Uri, name: String, mime: String): Node {
        require(isValidFileEntryName(name))
        val uri = Docs.createDocument(resolver, parent, mime, name) ?: throw IOException(name)
        val node = child(parent, name)
        if (node == null || Docs.getDocumentId(uri) != Docs.getDocumentId(node.uri)) {
            runCatching { Docs.deleteDocument(resolver, uri) }
            throw IOException(name)
        }
        return node
    }

    override fun writeFile(path: String, content: String, overwrite: Boolean, encoding: Charset) =
        writeBytes(path, content.toByteArray(encoding), overwrite)
    override fun writeBytes(path: String, bytes: ByteArray, overwrite: Boolean) {
        bytes.inputStream().use { writeStream(path, it, overwrite) }
    }

    override fun writeStream(path: String, input: InputStream, overwrite: Boolean): Long {
        val rel = writablePath(path)
        val parent = lookup(rel.substringBeforeLast('/', ""), true)?.uri ?: throw IOException(path)
        val name = rel.substringAfterLast('/')
        val old = child(parent, name)
        if (old != null && (!overwrite || old.entry.isDirectory)) throw FileAlreadyExistsException(File(path))
        val temp = create(parent, "aharou-${UUID.randomUUID()}.tmp", "application/octet-stream")
        try {
            val size = resolver.openOutputStream(temp.uri, "wt")?.use { input.copyTo(it) } ?: throw IOException(path)
            checkGrant()
            replaceTarget(parent, name, old) {
                renameExact(parent, temp.uri, name)
            }
            return size
        } catch (e: Exception) {
            runCatching { Docs.deleteDocument(resolver, temp.uri) }
            throw e
        }
    }

    private fun replaceTarget(parent: Uri, name: String, old: Node?, replace: () -> Unit) {
        checkGrant()
        if (old == null) return replace()
        val current = child(parent, name) ?: throw IOException(name)
        if (current != old || current.entry.isDirectory) throw IOException(name)
        val backupName = "aharou-${UUID.randomUUID()}.bak"
        val backup = renameExact(parent, old.uri, backupName)
        commitTreeReplacement(name, backupName, replace,
            restore = { renameExact(parent, backup, name) },
            cleanup = { Docs.deleteDocument(resolver, backup) })
    }

    private fun renameExact(parent: Uri, source: Uri, name: String): Uri {
        if (child(parent, name) != null) throw FileAlreadyExistsException(File(name))
        val renamed = Docs.renameDocument(resolver, source, name) ?: throw IOException(name)
        if (Docs.getDocumentId(renamed) != childDocumentId(Docs.getDocumentId(parent), name)) {
            val oldName = Docs.getDocumentId(source).substringAfter(':').substringAfterLast('/')
            runCatching { Docs.renameDocument(resolver, renamed, oldName) }
            throw IOException(name)
        }
        return renamed
    }

    override fun delete(path: String) {
        writablePath(path)
        val node = lookup(path) ?: return
        if (node.entry.isDirectory && query(node.uri, true).isNotEmpty()) throw IOException(path)
        if (!Docs.deleteDocument(resolver, node.uri)) throw IOException(path)
    }

    override fun deleteRecursively(path: String) {
        writablePath(path)
        val node = lookup(path) ?: return
        if (!Docs.deleteDocument(resolver, node.uri)) throw IOException(path)
    }

    override fun rename(path: String, newPath: String) = move(path, newPath, false)

    override fun move(path: String, newPath: String, overwrite: Boolean) {
        val from = writablePath(path)
        val to = writablePath(newPath)
        requireSeparateTrees(from, to)
        val node = required(path)
        val source = required(from.substringBeforeLast('/', "")).uri
        val target = required(to.substringBeforeLast('/', "")).uri
        val name = to.substringAfterLast('/')
        val old = child(target, name)
        if (old != null && (!overwrite || node.entry.isDirectory || old.entry.isDirectory)) {
            throw FileAlreadyExistsException(File(newPath))
        }
        val original = node.entry.name
        if (source != target && original != name && child(target, original) != null) {
            throw FileAlreadyExistsException(File(original))
        }
        // 文件树可能仍在被其他应用修改，绝不能用复制后的整棵递归删除代替移动。
        replaceTarget(target, name, old) {
            if (source == target) {
                renameExact(source, node.uri, name)
            } else {
                val moved = Docs.moveDocument(resolver, node.uri, source, target) ?: throw IOException(path)
                try {
                    if (Docs.getDocumentId(moved) != childDocumentId(Docs.getDocumentId(target), original)) throw IOException(path)
                    if (original != name) renameExact(target, moved, name)
                } catch (e: Exception) {
                    runCatching { Docs.moveDocument(resolver, moved, target, source) }.onFailure { e.addSuppressed(it) }
                    throw e
                }
            }
        }
    }

    override fun copy(path: String, newPath: String, overwrite: Boolean) {
        requireSeparateTrees(writablePath(path), writablePath(newPath))
        if (required(path).entry.isDirectory) {
            if (exists(newPath)) throw FileAlreadyExistsException(File(newPath))
            mkdirs(newPath)
            for (entry in listFiles(path)) copy("$path/${entry.name}", "$newPath/${entry.name}", false)
        } else input(path).use { writeStream(newPath, it, overwrite) }
    }
}

internal fun commitTreeReplacement(
    name: String,
    backupName: String,
    replace: () -> Unit,
    restore: () -> Unit,
    cleanup: () -> Unit
) {
    try {
        replace()
    } catch (failure: Exception) {
        try {
            restore()
        } catch (recovery: Exception) {
            failure.addSuppressed(recovery)
            throw IOException("$name: $backupName", failure)
        }
        throw failure
    }
    // 新文件已生效，清理失败不能触发重写或把恢复副本当成临时文件删掉。
    runCatching { cleanup() }
}

internal fun requireSeparateTrees(from: String, to: String) {
    require(from.isNotEmpty() && to.isNotEmpty() && !from.equals(to, ignoreCase = true) &&
        !to.startsWith("$from/", ignoreCase = true) && !from.startsWith("$to/", ignoreCase = true))
}
