package com.aharou.feature.agent.presentation.component

import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import com.aharou.R
import com.aharou.feature.agent.presentation.AgentAttachment
import com.aharou.feature.workspace.domain.FileAccessProvider
import java.io.File
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun rememberSuggestionArtifactOpener(
    fileAccess: FileAccessProvider,
    isOwner: (String, String) -> Boolean,
): (String, String, String) -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val opener = rememberAttachmentOpener(context, fileAccess, scope)
    val owner by rememberUpdatedState(isOwner)
    return { session, workspace, relative ->
        scope.launch {
            if (!owner(session, workspace)) return@launch
            val attachment = withContext(Dispatchers.IO) {
                val file = resolveSuggestionArtifact(workspace, relative) ?: return@withContext null
                val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase(Locale.ROOT))
                    ?: "application/octet-stream"
                AgentAttachment(file.name, "~/workspace/$relative", file.path, mime, file.length(), mime.startsWith("image/"))
            }
            if (!owner(session, workspace)) return@launch
            if (attachment != null) opener.open(attachment)
            else Toast.makeText(context, R.string.chat_open_file_missing, Toast.LENGTH_SHORT).show()
        }
    }
}

internal fun resolveSuggestionArtifact(workspace: String, relative: String): File? {
    if (!File(workspace).isAbsolute || relative.isBlank() || File(relative).isAbsolute) return null
    if (relative.split('/').any { it.isEmpty() || it == "." || it == ".." }) return null
    return runCatching {
        val root = File(workspace).canonicalFile
        File(root, relative).canonicalFile.takeIf { it.isFile && it.toPath().startsWith(root.toPath()) }
    }.getOrNull()
}
