package com.aharou.feature.sandbox

import com.aharou.R
import com.aharou.core.ui.MinisTextButton
import com.aharou.core.util.FileLogger
import com.aharou.core.util.readFileHead
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Print
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal const val MAX_TEXT_PREVIEW_BYTES = 512_000 // 500 KB

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FilePreviewScreen(
    item: FileItem,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    // T-android-preview-title-toggle-path: tap the title to swap between
    // file name and absolute path. Mirrors the iOS preview's tap-to-toggle
    // behavior so the user can read the source location without leaving
    // the preview. Long paths use TextOverflow.Ellipsis (the TopAppBar
    // title slot is single-line by spec).
    var showFullPath by remember(item.file) { mutableStateOf(false) }

    // T144: SAF Save-As for non-image files (image keeps T142 MediaStore).
    val mimeType = remember(item.file) {
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(
            item.file.extension.lowercase(),
        ) ?: "application/octet-stream"
    }
    val saveAsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument(mimeType),
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch(Dispatchers.IO) {
            val ok = try {
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    item.file.inputStream().use { it.copyTo(out) }
                }
                true
            } catch (e: Exception) {
                FileLogger.w("FilePreview", "Save-As failed: ${e.message}")
                false
            }
            withContext(Dispatchers.Main) {
                Toast.makeText(
                    context,
                    context.getString(if (ok) R.string.file_saved_toast else R.string.file_save_failed_toast),
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    // T-imgswipe-4f446d83: image files take the swipe-able gallery route
    // (siblings from the same directory) instead of the in-place
    // ImagePreview column. Gallery owns its own close / save / share /
    // copy chrome, so we skip the Scaffold + TopAppBar entirely.
    if (item.isImageFile) {
        val galleryState = remember(item.file.absolutePath) {
            collectImageGallery(item.file)
        }
        ImageGalleryViewer(
            items = galleryState.first,
            startIndex = galleryState.second,
            onDismiss = onBack,
        )
        return
    }

    // T279: mirror FileBrowserScreen — vanilla Scaffold + vanilla TopAppBar.
    // Earlier attempts (custom containerColor, contentWindowInsets=0,
    // windowInsets=statusBars on TopAppBar, body windowInsetsPadding +
    // background, DisposableEffect setting statusBarColor / isAppearanceLight)
    // all left visible gray bands above the bar / below the gesture bar
    // because they fought the Activity's edge-to-edge transparent-scrim
    // setup instead of cooperating with it. The "Browse Chat Files" screen
    // (FileBrowserScreen) renders correctly with zero overrides; do the same.
    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = if (showFullPath) item.file.absolutePath else item.name,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.clickable { showFullPath = !showFullPath },
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.common_back))
                    }
                },
                actions = {
                    // T142: Share works for any file — FileProvider URI +
                    // ACTION_SEND + FLAG_GRANT_READ_URI_PERMISSION. iOS parity.
                    IconButton(onClick = { shareFile(context, item) }) {
                        Icon(Icons.Default.Share, contentDescription = stringResource(R.string.filepreview_share))
                    }
                    // Print: HTML renders via WebView; markdown / plain text /
                    // json / csv print their raw text wrapped in a WebView so we
                    // reuse the single createPrintDocumentAdapter path (Android
                    // has no UISimpleTextPrintFormatter equivalent). Image files
                    // take the gallery route above and never reach this bar.
                    if (item.isHtmlFile || item.isMarkdownFile || item.isTextFile ||
                        item.isJsonFile || item.isCsvFile
                    ) {
                        IconButton(onClick = { printFile(context, item) }) {
                            Icon(Icons.Default.Print, contentDescription = stringResource(R.string.action_print))
                        }
                    }
                    if (item.isImageFile) {
                        // T142 image → MediaStore Save to Gallery.
                        IconButton(onClick = {
                            scope.launch {
                                val ok = saveImageToGallery(context, item.file)
                                Toast.makeText(
                                    context,
                                    context.getString(if (ok) R.string.image_saved_to_album_toast else R.string.image_save_failed_toast),
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                        }) {
                            Icon(Icons.Default.Download, contentDescription = stringResource(R.string.filepreview_save_to_gallery))
                        }
                    } else {
                        // T144 non-image → SAF Save-As (user picks location).
                        IconButton(onClick = { saveAsLauncher.launch(item.name) }) {
                            Icon(Icons.Default.Download, contentDescription = stringResource(R.string.filepreview_save_as))
                        }
                    }
                },
            )
        },
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            // Order matters: markdown / html before generic text — both are
            // technically text but warrant richer renderers.
            when {
                item.isMarkdownFile -> MarkdownPreview(item)
                item.isHtmlFile -> HtmlPreview(item)
                item.isImageFile -> ImagePreview(item)
                item.isAudioFile -> AudioPreview(item)
                item.isVideoFile -> VideoPreview(item)
                item.isPdfFile -> PdfPreview(item)
                item.isCsvFile -> CsvPreview(item)
                item.isJsonFile -> JsonPreview(item)
                // [T-android-apk-preview] BEFORE isArchiveFile — an APK is a
                // ZIP, and the generic archive branch would win and dump its
                // entry list.
                item.isApkFile -> ApkPreview(item)
                item.isArchiveFile -> ArchivePreview(item)
                item.isOfficeFile -> OfficeOpenExternal(item)
                item.isTextFile -> TextPreview(item)
                else -> FileInfoView(item)
            }
        }
    }
}

// ==================== Image Preview ====================

@Composable
private fun ImagePreview(item: FileItem) {
    var bitmap by remember { mutableStateOf<Bitmap?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val ctx = LocalContext.current

    LaunchedEffect(item.file) {
        withContext(Dispatchers.IO) {
            try {
                val bmp = BitmapFactory.decodeFile(item.file.absolutePath)
                if (bmp != null) {
                    bitmap = bmp
                } else {
                    error = ctx.getString(R.string.filepreview_image_decode_error)
                }
            } catch (e: Exception) {
                error = e.message ?: ctx.getString(R.string.filepreview_image_load_error)
            }
        }
    }

    when {
        error != null -> {
            Box(
                modifier = Modifier.fillMaxSize(),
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
                        error!!,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }

        bitmap != null -> {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState()),
            ) {
                Image(
                    bitmap = bitmap!!.asImageBitmap(),
                    contentDescription = item.name,
                    modifier = Modifier.fillMaxWidth(),
                    contentScale = ContentScale.FillWidth,
                )
                Spacer(modifier = Modifier.height(8.dp))
                // Image info
                Text(
                    text = "${bitmap!!.width} x ${bitmap!!.height} px  |  ${item.formattedSize}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
        }

        else -> {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                Text(stringResource(R.string.filepreview_loading), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

// ==================== Text/Code Preview ====================

@Composable
private fun TextPreview(item: FileItem) {
    var content by remember { mutableStateOf<String?>(null) }
    var truncated by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val readErrorText = stringResource(R.string.filepreview_error_read)

    LaunchedEffect(item.file) {
        withContext(Dispatchers.IO) {
            try {
                val bytes = readFileHead(item.file, MAX_TEXT_PREVIEW_BYTES)
                truncated = bytes.size > MAX_TEXT_PREVIEW_BYTES
                content = String(bytes, 0, if (truncated) MAX_TEXT_PREVIEW_BYTES else bytes.size, Charsets.UTF_8)
            } catch (e: Exception) {
                error = readErrorText
            }
        }
    }

    when {
        error != null -> {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                Text(error!!, color = MaterialTheme.colorScheme.error)
            }
        }

        content != null -> {
            Column(
                modifier = Modifier.fillMaxSize(),
            ) {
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
                            text = content!!,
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

        else -> {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                Text(stringResource(R.string.filepreview_loading), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

// ==================== Markdown Preview ====================

@Composable
private fun MarkdownPreview(item: FileItem) {
    var content by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val readErrorText = stringResource(R.string.filepreview_error_read)

    LaunchedEffect(item.file) {
        withContext(Dispatchers.IO) {
            try {
                val bytes = readFileHead(item.file, MAX_TEXT_PREVIEW_BYTES)
                val cap = if (bytes.size > MAX_TEXT_PREVIEW_BYTES) MAX_TEXT_PREVIEW_BYTES else bytes.size
                content = String(bytes, 0, cap, Charsets.UTF_8)
            } catch (e: Exception) {
                error = readErrorText
                FileLogger.w("FilePreview", "markdown read failed for ${item.name}: ${e.message}")
            }
        }
    }

    when {
        error != null -> Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(error!!, color = MaterialTheme.colorScheme.error)
        }
        content != null -> com.aharou.feature.agent.presentation.component.MarkdownContent(
            // [Aharou] 用融合版既有 MarkdownContent 替代 原版 的 MarkdownDocument（同为懒加载块渲染）。
            text = content!!,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            lazyScroll = true,
        )
        else -> Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("Loading...", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

// ==================== HTML Preview (WebView) ====================

@Composable
private fun HtmlPreview(item: FileItem) {
    // 内联与 CSP 都在 [BundledHtmlView] 里，聊天里的附件预览走同一个组件，避免安全开关两处漂移。
    BundledHtmlView(file = item.file, modifier = Modifier.fillMaxSize())
}

// ==================== Audio Preview ====================

@Composable
private fun AudioPreview(item: FileItem) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.Top,
    ) {
        InlineAudioPlayer(filePath = item.file.absolutePath)
        Spacer(modifier = Modifier.height(12.dp))
        Text(
            text = item.formattedSize,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

// ==================== Video Preview ====================

@Composable
private fun VideoPreview(item: FileItem) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
    ) {
        InlineVideoPlayer(filePath = item.file.absolutePath)
        Spacer(modifier = Modifier.height(12.dp))
        Text(
            text = item.formattedSize,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

// ==================== PDF (native PdfRenderer) ====================

/**
 * T144: in-app PDF viewer via Android's stock [PdfRenderer]. Each page is
 * rendered to a Bitmap once, scaled to the page's natural aspect at the
 * card width, and shown in a LazyColumn so 100-page PDFs don't OOM.
 * Capped at 50 pages — full doc available via Save-As / external open.
 */
@Composable
private fun PdfPreview(item: FileItem) {
    var pages by remember(item.file) { mutableStateOf<List<Bitmap>?>(null) }
    var error by remember(item.file) { mutableStateOf<String?>(null) }

    LaunchedEffect(item.file) {
        withContext(Dispatchers.IO) {
            try {
                ParcelFileDescriptor.open(item.file, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                    PdfRenderer(pfd).use { renderer ->
                        val out = ArrayList<Bitmap>(renderer.pageCount)
                        val limit = minOf(renderer.pageCount, 50)
                        for (i in 0 until limit) {
                            renderer.openPage(i).use { page ->
                                val targetW = 1600
                                val targetH = (targetW.toFloat() * page.height / page.width).toInt()
                                val bmp = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
                                bmp.eraseColor(android.graphics.Color.WHITE)
                                page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                out.add(bmp)
                            }
                        }
                        pages = out
                    }
                }
            } catch (e: Exception) {
                FileLogger.w("FilePreview", "PdfRenderer failed for ${item.name}: ${e.message}")
                error = e.message ?: "Failed to render PDF"
            }
        }
    }

    when {
        error != null -> PdfOpenExternalFallback(item, error!!)
        pages == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(stringResource(R.string.filepreview_loading_pdf), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        pages!!.isEmpty() -> PdfOpenExternalFallback(item, stringResource(R.string.filepreview_pdf_empty))
        else -> {
            val rendered = pages!!
            LazyColumn(
                modifier = Modifier.fillMaxSize().padding(8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                items(rendered.size) { idx ->
                    Image(
                        bitmap = rendered[idx].asImageBitmap(),
                        contentDescription = stringResource(R.string.filepreview_page_n, idx + 1),
                        modifier = Modifier.fillMaxWidth(),
                        contentScale = ContentScale.FillWidth,
                    )
                }
            }
        }
    }
}

@Composable
private fun PdfOpenExternalFallback(item: FileItem, reason: String) {
    val context = LocalContext.current
    // T149: same regression as Office — fallback page now reuses the shared
    // metadata block under the placeholder so an unrenderable PDF still shows
    // file basics rather than just a button.
    Column(
        modifier = Modifier
            .fillMaxSize()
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
                stringResource(R.string.filepreview_pdf_render_failed, reason),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(16.dp))
            MinisTextButton(onClick = { openExternally(context, item, "application/pdf") }) {
                Text(stringResource(R.string.filepreview_open_externally))
            }
        }
        FileMetadataBlock(item)
    }
}

/**
 * Build the swipe-able gallery's (items, startIndex) for a tapped image
 * file: enumerate all image siblings in its parent directory (sorted by
 * name, case-insensitive), find the tapped one's index, and wrap them as
 * [ImageGalleryItem]. Non-image files are
 * filtered by extension here — matches [FileItem.isImageFile].
 *
 * Falls back to a 1-item list (just the tapped file) when the parent dir
 * can't be listed.
 */
private val IMAGE_GALLERY_EXTENSIONS =
    setOf("png", "jpg", "jpeg", "gif", "bmp", "webp", "ico")

private fun collectImageGallery(
    file: java.io.File,
): Pair<List<ImageGalleryItem>, Int> {
    val parent = file.parentFile
    val siblings = parent?.listFiles()
        ?.filter {
            it.isFile && it.extension.lowercase() in IMAGE_GALLERY_EXTENSIONS
        }
        ?.sortedBy { it.name.lowercase() }
        .orEmpty()
    val list = if (siblings.isEmpty()) listOf(file) else siblings
    val startIdx = list.indexOfFirst { it.absolutePath == file.absolutePath }
        .coerceAtLeast(0)
    val items = list.map {
        ImageGalleryItem(
            model = it,
            caption = it.name,
        )
    }
    return items to startIdx
}
