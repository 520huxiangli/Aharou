package com.aharou.feature.sandbox

import com.aharou.R
import com.aharou.core.ui.MinisTextButton
import com.aharou.core.util.FileLogger
import com.aharou.core.util.readFileHead
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.print.PageRange
import android.print.PrintAttributes
import android.print.PrintDocumentAdapter
import android.print.PrintManager
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.rememberScrollableState
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.overscroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.filled.Android
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.OutputStream

// ==================== CSV / TSV ====================

@Composable
internal fun CsvPreview(item: FileItem) {
    var rows by remember(item.file) { mutableStateOf<List<List<String>>?>(null) }
    var truncated by remember(item.file) { mutableStateOf(false) }
    var error by remember(item.file) { mutableStateOf<String?>(null) }

    LaunchedEffect(item.file) {
        withContext(Dispatchers.IO) {
            try {
                val sep = if (item.file.extension.equals("tsv", true)) '\t' else ','
                val parsed = mutableListOf<List<String>>()
                item.file.bufferedReader(Charsets.UTF_8).use { br ->
                    var read = 0
                    var line: String?
                    while (br.readLine().also { line = it } != null) {
                        if (read >= 200) { truncated = true; break }
                        parsed.add(parseCsvLine(line!!, sep))
                        read++
                    }
                }
                rows = parsed
            } catch (e: Exception) {
                error = e.message ?: "Failed to parse CSV"
            }
        }
    }

    when {
        error != null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(error!!, color = MaterialTheme.colorScheme.error)
        }
        rows == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(stringResource(R.string.filepreview_loading), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        else -> {
            val table = rows!!
            Column(Modifier.fillMaxSize()) {
                if (truncated) {
                    Text(
                        text = "Showing first 200 rows of ${item.formattedSize}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    )
                    HorizontalDivider()
                }
                LazyColumn(modifier = Modifier.fillMaxSize().horizontalScroll(rememberScrollState())) {
                    items(table.size) { rowIdx ->
                        val cols = table[rowIdx]
                        Row(modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
                            cols.forEach { cell ->
                                Text(
                                    text = cell,
                                    style = MaterialTheme.typography.bodySmall.copy(
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 12.sp,
                                        fontWeight = if (rowIdx == 0) FontWeight.Bold else FontWeight.Normal,
                                    ),
                                    modifier = Modifier.padding(end = 16.dp).width(140.dp),
                                    maxLines = 1,
                                )
                            }
                        }
                        if (rowIdx == 0) HorizontalDivider()
                    }
                }
            }
        }
    }
}

private fun parseCsvLine(line: String, sep: Char): List<String> {
    val out = mutableListOf<String>()
    val cur = StringBuilder()
    var inQuotes = false
    var i = 0
    while (i < line.length) {
        val c = line[i]
        when {
            inQuotes && c == '"' && i + 1 < line.length && line[i + 1] == '"' -> {
                cur.append('"'); i += 2; continue
            }
            c == '"' -> inQuotes = !inQuotes
            c == sep && !inQuotes -> { out.add(cur.toString()); cur.clear() }
            else -> cur.append(c)
        }
        i++
    }
    out.add(cur.toString())
    return out
}

// ==================== JSON pretty-print ====================

@Composable
internal fun JsonPreview(item: FileItem) {
    var pretty by remember(item.file) { mutableStateOf<String?>(null) }
    var truncated by remember(item.file) { mutableStateOf(false) }
    var error by remember(item.file) { mutableStateOf<String?>(null) }
    val readErrorText = stringResource(R.string.filepreview_error_read)

    LaunchedEffect(item.file) {
        withContext(Dispatchers.IO) {
            try {
                val bytes = readFileHead(item.file, MAX_TEXT_PREVIEW_BYTES)
                val cap = if (bytes.size > MAX_TEXT_PREVIEW_BYTES) {
                    truncated = true; MAX_TEXT_PREVIEW_BYTES
                } else bytes.size
                val raw = String(bytes, 0, cap, Charsets.UTF_8)
                pretty = try {
                    when (raw.trimStart().firstOrNull()) {
                        '{' -> org.json.JSONObject(raw).toString(2)
                        '[' -> org.json.JSONArray(raw).toString(2)
                        else -> raw
                    }
                } catch (_: Exception) { raw }
            } catch (e: Exception) {
                error = readErrorText
            }
        }
    }

    when {
        error != null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(error!!, color = MaterialTheme.colorScheme.error)
        }
        pretty == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(stringResource(R.string.filepreview_loading), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        else -> Column(Modifier.fillMaxSize()) {
            if (truncated) {
                Text(
                    text = "Showing first ${MAX_TEXT_PREVIEW_BYTES / 1000} KB of ${item.formattedSize}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                )
                HorizontalDivider()
            }
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState()),
            ) {
                Box(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                ) {
                    Text(
                        text = pretty!!,
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                            lineHeight = 18.sp,
                        ),
                        softWrap = false,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }
        }
    }
}

// ==================== APK ====================

/**
 * [T-android-apk-preview] Package card for an .apk, instead of the ZIP entry
 * list the generic archive renderer used to show.
 *
 * An APK *is* a ZIP, so it fell into [ArchivePreview] and rendered 282 rows of
 * `META-INF/androidx.*.version` — accurate and useless. Someone who taps an APK
 * in a chat wants to know what app it is and then install it, so this shows the
 * package identity (icon, label, version, package name, min/target SDK) and
 * puts "Install" front and centre.
 *
 * Metadata is read with [PackageManager.getPackageArchiveInfo], which parses the
 * manifest WITHOUT installing anything. Its `applicationInfo` comes back with
 * `sourceDir`/`publicSourceDir` unset — they must be pointed at the file by hand
 * or `loadIcon`/`loadLabel` resolve against the wrong package and return this
 * app's own icon.
 *
 * Parsing can fail (a corrupt download, or an .xapk which is a ZIP OF apks and
 * has no manifest of its own). That is not an error state worth blocking on:
 * the file still exists and can still be opened or shared, so the card falls
 * back to filename + size and keeps the actions live.
 */
@Composable
internal fun ApkPreview(item: FileItem) {
    val context = LocalContext.current
    data class ApkInfo(
        val label: String?,
        val packageName: String?,
        val versionName: String?,
        val versionCode: Long?,
        val minSdk: Int?,
        val targetSdk: Int?,
        val icon: android.graphics.drawable.Drawable?,
    )

    var info by remember(item.file) { mutableStateOf<ApkInfo?>(null) }
    var parsed by remember(item.file) { mutableStateOf(false) }

    LaunchedEffect(item.file) {
        withContext(Dispatchers.IO) {
            val result = try {
                val pm = context.packageManager
                val pkg = pm.getPackageArchiveInfo(item.file.absolutePath, 0)
                if (pkg == null) {
                    null
                } else {
                    // Without these the icon/label lookups resolve against the
                    // HOST package and silently return Minis' own assets.
                    pkg.applicationInfo?.let { app ->
                        app.sourceDir = item.file.absolutePath
                        app.publicSourceDir = item.file.absolutePath
                    }
                    ApkInfo(
                        label = pkg.applicationInfo?.let { runCatching { pm.getApplicationLabel(it).toString() }.getOrNull() },
                        packageName = pkg.packageName,
                        versionName = pkg.versionName,
                        versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                            pkg.longVersionCode
                        } else {
                            @Suppress("DEPRECATION") pkg.versionCode.toLong()
                        },
                        minSdk = pkg.applicationInfo?.minSdkVersion,
                        targetSdk = pkg.applicationInfo?.targetSdkVersion,
                        icon = pkg.applicationInfo?.let { runCatching { pm.getApplicationIcon(it) }.getOrNull() },
                    )
                }
            } catch (e: Exception) {
                FileLogger.w("FilePreview", "APK parse failed: ${e.message}")
                null
            }
            info = result
            parsed = true
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            val icon = info?.icon
            if (icon != null) {
                Image(
                    painter = BitmapPainter(
                        icon.toBitmap().asImageBitmap(),
                    ),
                    contentDescription = null,
                    modifier = Modifier.size(72.dp),
                )
            } else {
                Icon(
                    Icons.Default.Android,
                    contentDescription = null,
                    modifier = Modifier.size(72.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
            }
            Spacer(Modifier.height(16.dp))
            Text(
                // Falls back to the filename when the manifest could not be
                // read — still the most useful thing we can name it.
                text = info?.label ?: item.name,
                style = MaterialTheme.typography.titleMedium,
                textAlign = TextAlign.Center,
            )
            info?.packageName?.let { pkg ->
                Spacer(Modifier.height(4.dp))
                Text(
                    text = pkg,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
            val version = info?.versionName
            if (version != null) {
                Spacer(Modifier.height(2.dp))
                val code = info?.versionCode
                Text(
                    text = if (code != null) "$version ($code)" else version,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(6.dp))
            Text(
                text = item.formattedSize,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (parsed && info == null) {
                // Say so rather than showing a bare filename and letting the
                // user wonder whether the file is broken.
                Spacer(Modifier.height(8.dp))
                Text(
                    text = stringResource(R.string.filepreview_apk_unreadable),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
            Spacer(Modifier.height(24.dp))
            // ACTION_VIEW on an application/vnd.android.package-archive URI is
            // what reaches the system installer. It is offered even when the
            // manifest failed to parse: the installer does its own, stricter
            // validation and will report a bad package better than we can.
            MinisTextButton(onClick = {
                openExternally(context, item, "application/vnd.android.package-archive")
            }) {
                Text(stringResource(R.string.filepreview_apk_install))
            }
        }
        FileMetadataBlock(item)
    }
}

// ==================== Archive (ZIP/JAR/APK) ====================

@Composable
internal fun ArchivePreview(item: FileItem) {
    data class Entry(val name: String, val size: Long, val isDir: Boolean)
    var entries by remember(item.file) { mutableStateOf<List<Entry>?>(null) }
    var error by remember(item.file) { mutableStateOf<String?>(null) }

    LaunchedEffect(item.file) {
        withContext(Dispatchers.IO) {
            try {
                val out = mutableListOf<Entry>()
                java.util.zip.ZipFile(item.file).use { zf ->
                    val it = zf.entries()
                    while (it.hasMoreElements()) {
                        val e = it.nextElement()
                        out.add(Entry(e.name, e.size, e.isDirectory))
                        if (out.size >= 2000) break
                    }
                }
                entries = out.sortedBy { it.name }
            } catch (e: Exception) {
                error = e.message ?: "Failed to read archive"
            }
        }
    }

    when {
        error != null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(error!!, color = MaterialTheme.colorScheme.error)
        }
        entries == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(stringResource(R.string.filepreview_loading_archive), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        else -> {
            val list = entries!!
            Column(Modifier.fillMaxSize()) {
                Text(
                    text = "${list.size} entries  •  ${item.formattedSize}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
                HorizontalDivider()
                LazyColumn(Modifier.fillMaxSize()) {
                    items(list.size) { i ->
                        val e = list[i]
                        ListItem(
                            headlineContent = {
                                Text(
                                    e.name,
                                    style = MaterialTheme.typography.bodySmall.copy(
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 12.sp,
                                    ),
                                    maxLines = 1,
                                )
                            },
                            supportingContent = if (e.isDir) null else {
                                { Text(android.text.format.Formatter.formatFileSize(null, e.size)) }
                            },
                        )
                        HorizontalDivider()
                    }
                }
            }
        }
    }
}

// ==================== Office (xlsx/docx/pptx → external) ====================

@Composable
internal fun OfficeOpenExternal(item: FileItem) {
    val context = LocalContext.current
    // T149: was full-screen-centered placeholder + button only — restored
    // metadata block beneath. Top half = preview hint + Open externally,
    // bottom = Name/Size/Type/Modified/Path so the user always sees the
    // basic file info that existed pre-T144.
    // T164: outer scrollable wrapper pumps overscroll deltas into our
    // IosBounceOverscrollEffect — `Modifier.verticalScroll` doesn't
    // expose an overscrollEffect slot, so we mirror the
    // AlwaysStretchOverscrollBox trick (wrap with a noop scrollable
    // that consumes 0 deltas, pipe the same effect through both
    // Modifier.scrollable's overscrollEffect param and Modifier.overscroll
    // for the visual rubber-band). The inner verticalScroll still owns
    // the actual scroll position; only the over-edge component gets
    // routed through the spring bounce.
    val bounce = rememberIosBounceOverscrollEffect()
    val noopState = rememberScrollableState { 0f }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .clipToBounds()
            .scrollable(
                state = noopState,
                orientation = Orientation.Vertical,
                overscrollEffect = bounce,
            )
            .overscroll(bounce)
            .verticalScroll(rememberScrollState()),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Icon(
                Icons.AutoMirrored.Filled.InsertDriveFile,
                contentDescription = null,
                modifier = Modifier.size(64.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(16.dp))
            Text(
                stringResource(R.string.filepreview_office_subtitle),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(16.dp))
            MinisTextButton(onClick = {
                val mime = MimeTypeMap.getSingleton()
                    .getMimeTypeFromExtension(item.file.extension.lowercase())
                    ?: "application/octet-stream"
                openExternally(context, item, mime)
            }) {
                Text(stringResource(R.string.filepreview_open_externally))
            }
        }
        FileMetadataBlock(item)
    }
}

internal fun openExternally(context: Context, item: FileItem, mime: String) {
    try {
        val authority = "${context.packageName}.fileprovider"
        val uri = FileProvider.getUriForFile(context, authority, item.file)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(Intent.createChooser(intent, "Open with…"))
    } catch (e: Exception) {
        FileLogger.w("FilePreview", "openExternally failed: ${e.message}")
        Toast.makeText(context, "No app available to open this file.", Toast.LENGTH_SHORT).show()
    }
}

// ==================== File Info (fallback for unsupported types) ====================

@Composable
internal fun FileInfoView(item: FileItem) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
    ) {
        // Icon header
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 32.dp),
            contentAlignment = Alignment.Center,
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(
                    Icons.AutoMirrored.Filled.InsertDriveFile,
                    contentDescription = null,
                    modifier = Modifier.size(48.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    "Preview not available",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        FileMetadataBlock(item)
    }
}

/**
 * T149: shared metadata list — Name / Size / Type / Modified / Path (+ symlink
 * target). Pre-T142 this lived inline in FileInfoView; T144 only wired it for
 * the unknown-type fallback, so Office/PDF-fallback regressed to "just a
 * button". Extracted so any preview path that doesn't render bytes inline can
 * still surface the basics.
 */
@Composable
internal fun FileMetadataBlock(item: FileItem) {
    HorizontalDivider()
    val attrs = remember(item) { buildFileAttributes(item) }
    attrs.forEach { (key, value) ->
        ListItem(
            headlineContent = { Text(value) },
            overlineContent = { Text(key) },
        )
    }
}

private fun buildFileAttributes(item: FileItem): List<Pair<String, String>> {
    val attrs = mutableListOf<Pair<String, String>>()
    attrs.add("Name" to item.name)
    attrs.add("Size" to item.formattedSize)

    val ext = item.file.extension
    if (ext.isNotEmpty()) {
        attrs.add("Type" to ext.uppercase())
    }

    val modified = item.file.lastModified()
    if (modified > 0) {
        attrs.add("Modified" to FileBrowserViewModel.formatDate(modified))
    }

    attrs.add("Path" to item.file.absolutePath)

    if (item.isSymlink) {
        try {
            val target = java.nio.file.Files.readSymbolicLink(item.file.toPath())
            attrs.add("Link Target" to target.toString())
        } catch (_: Exception) { }
    }

    return attrs
}

// ==================== Share / Save helpers (T142) ====================

/**
 * Share any file via the system share sheet. Mirrors iOS UIActivityViewController.
 * Uses our FileProvider authority so the receiving app can read the bytes,
 * with FLAG_GRANT_READ_URI_PERMISSION attached so the grant follows the chooser
 * pick (the chooser itself launches a separate activity that wouldn't otherwise
 * be in the granted set).
 */
internal fun shareFile(context: Context, item: FileItem) {
    try {
        val authority = "${context.packageName}.fileprovider"
        val uri = FileProvider.getUriForFile(context, authority, item.file)
        val mime = MimeTypeMap.getSingleton()
            .getMimeTypeFromExtension(item.file.extension.lowercase())
            ?: "*/*"
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, context.getString(R.string.file_share_chooser_title)))
    } catch (e: Exception) {
        FileLogger.w("FilePreview", "share failed for ${item.name}: ${e.message}")
        Toast.makeText(context, context.getString(R.string.file_share_failed_toast, e.message ?: ""), Toast.LENGTH_SHORT).show()
    }
}

/**
 * Print a previewable file via the Android print framework. HTML loads
 * directly; text-based files (markdown / plain text / json / csv) are wrapped
 * in an HTML `<pre>` block so a single `WebView.createPrintDocumentAdapter`
 * path covers every case. Mirrors iOS where every preview surface funnels
 * through one print controller.
 *
 * The off-screen WebView is built on the application context — it has to outlive
 * the Activity that started the print — and is destroyed by
 * [ReleasingPrintAdapter] once the print job ends; a failure before the job is
 * dispatched destroys it directly.
 */
internal fun printFile(context: Context, item: FileItem) {
    val appContext = context.applicationContext
    val webView = WebView(appContext).apply {
        settings.javaScriptEnabled = false
        settings.allowFileAccess = true
    }
    webView.webViewClient = object : WebViewClient() {
        override fun onPageFinished(view: WebView, url: String) {
            try {
                val printManager =
                    appContext.getSystemService(Context.PRINT_SERVICE) as PrintManager
                val jobName = "${appContext.getString(R.string.app_name)} - ${item.name}"
                val adapter = ReleasingPrintAdapter(
                    view.createPrintDocumentAdapter(jobName),
                    webView,
                )
                printManager.print(
                    jobName,
                    adapter,
                    PrintAttributes.Builder().build(),
                )
            } catch (e: Exception) {
                FileLogger.w("FilePreview", "print failed for ${item.name}: ${e.message}")
                Toast.makeText(appContext, appContext.getString(R.string.file_print_failed_toast, e.message ?: ""), Toast.LENGTH_SHORT).show()
                webView.destroy()
            }
        }
    }
    try {
        if (item.isHtmlFile) {
            webView.loadUrl("file://${item.file.absolutePath}")
        } else {
            val raw = readFileHead(item.file, MAX_TEXT_PREVIEW_BYTES).let { bytes ->
                val cap = if (bytes.size > MAX_TEXT_PREVIEW_BYTES) MAX_TEXT_PREVIEW_BYTES else bytes.size
                String(bytes, 0, cap, Charsets.UTF_8)
            }
            val html = buildString {
                append("<html><head><meta charset=\"utf-8\">")
                append("<style>body{font-family:monospace;font-size:12px;white-space:pre-wrap;word-wrap:break-word;}</style>")
                append("</head><body><pre>")
                append(escapeHtml(raw))
                append("</pre></body></html>")
            }
            webView.loadDataWithBaseURL(null, html, "text/html", "utf-8", null)
        }
    } catch (e: Exception) {
        FileLogger.w("FilePreview", "print failed for ${item.name}: ${e.message}")
        Toast.makeText(appContext, appContext.getString(R.string.file_print_failed_toast, e.message ?: ""), Toast.LENGTH_SHORT).show()
        webView.destroy()
    }
}

/**
 * Forwards onLayout/onWrite to the WebView's own adapter and destroys the
 * off-screen WebView in [PrintDocumentAdapter.onFinish] — the job's guaranteed
 * last call, fired for printed, cancelled and failed jobs alike. Mirrors the
 * platform sample (development/samples/ApiDemos PrintHtmlOffScreen), which
 * releases its WebView the same way: the print framework drives the adapter, and
 * the view is expensive to keep around.
 */
private class ReleasingPrintAdapter(
    private val delegate: PrintDocumentAdapter,
    private val webView: WebView,
) : PrintDocumentAdapter() {
    override fun onLayout(
        oldAttributes: PrintAttributes?,
        newAttributes: PrintAttributes,
        cancellationSignal: CancellationSignal?,
        callback: PrintDocumentAdapter.LayoutResultCallback,
        extras: Bundle?,
    ) = delegate.onLayout(oldAttributes, newAttributes, cancellationSignal, callback, extras)

    override fun onWrite(
        pages: Array<out PageRange>?,
        destination: ParcelFileDescriptor,
        cancellationSignal: CancellationSignal?,
        callback: PrintDocumentAdapter.WriteResultCallback,
    ) = delegate.onWrite(pages, destination, cancellationSignal, callback)

    override fun onFinish() {
        delegate.onFinish()
        webView.destroy()
    }
}

private fun escapeHtml(s: String): String =
    s.replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")

/**
 * Save an image file from the rootfs to the user's gallery. Q+ uses
 * MediaStore (scoped storage); pre-Q falls back to public Pictures dir.
 * Mirrors FullscreenImageViewer.saveToGallery so the two save paths stay
 * consistent — read bytes off the source file (which may be a multi-MB
 * PNG/JPEG) on Dispatchers.IO.
 */
internal suspend fun saveImageToGallery(context: Context, src: File): Boolean =
    withContext(Dispatchers.IO) {
        try {
            val ext = src.extension.lowercase().ifEmpty { "png" }
            val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "image/png"
            val filename = "minis_${System.currentTimeMillis()}.$ext"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, filename)
                    put(MediaStore.Images.Media.MIME_TYPE, mime)
                    put(
                        MediaStore.Images.Media.RELATIVE_PATH,
                        Environment.DIRECTORY_PICTURES + "/Minis",
                    )
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
                val uri = context.contentResolver.insert(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values,
                ) ?: return@withContext false
                context.contentResolver.openOutputStream(uri)?.use { out: OutputStream ->
                    src.inputStream().use { it.copyTo(out) }
                }
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                context.contentResolver.update(uri, values, null, null)
            } else {
                @Suppress("DEPRECATION")
                val dir = Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_PICTURES,
                )
                val minisDir = File(dir, "Minis").also { it.mkdirs() }
                val dest = File(minisDir, filename)
                src.inputStream().use { input ->
                    dest.outputStream().use { input.copyTo(it) }
                }
            }
            true
        } catch (e: Exception) {
            FileLogger.w("FilePreview", "saveImageToGallery failed: ${e.message}")
            false
        }
    }

