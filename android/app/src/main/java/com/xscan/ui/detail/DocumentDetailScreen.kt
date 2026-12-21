package com.xscan.ui.detail

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.core.content.FileProvider
import com.xscan.data.DocumentEntity
import com.xscan.data.PageEntity
import com.xscan.data.ScanRepository
import com.xscan.export.GalleryExporter
import com.xscan.export.ImageSharer
import com.xscan.export.PdfExporter
import com.xscan.imaging.ScanFilter
import com.xscan.ocr.OcrEngine
import com.xscan.ui.common.ScanImage
import com.xscan.util.formatDateTime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 文档详情路由：订阅 Room 中的文档与页面数据，并处理重命名/删除弹窗。
 */
@Composable
fun DocumentDetailRoute(
    repository: ScanRepository,
    documentId: Long,
    onBack: () -> Unit,
    onAddPage: () -> Unit,
    onOpenPage: (PageEntity) -> Unit,
    onDocumentDeleted: () -> Unit
) {
    val documentFlow = remember(documentId) { repository.observeDocument(documentId) }
    val pagesFlow = remember(documentId) { repository.observePages(documentId) }
    val document by documentFlow.collectAsState(initial = null)
    val pages by pagesFlow.collectAsState(initial = emptyList())
    val scope = rememberCoroutineScope()

    var showRename by remember { mutableStateOf(false) }
    var confirmDeleteDocument by remember { mutableStateOf(false) }
    var pageToDelete by remember { mutableStateOf<PageEntity?>(null) }
    var pdfBusy by remember { mutableStateOf<String?>(null) }
    var savingImages by remember { mutableStateOf(false) }
    var sharingImages by remember { mutableStateOf(false) }
    var ocrBusy by remember { mutableStateOf(false) }
    var ocrResult by remember { mutableStateOf<String?>(null) }
    val context = LocalContext.current

    val doc = document

    fun exportPdf() {
        val currentDoc = doc ?: return
        if (pages.isEmpty() || pdfBusy != null || savingImages || sharingImages || ocrBusy) return
        val title = currentDoc.title
        val pagesSnapshot = pages
        pdfBusy = "export"
        scope.launch {
            val path = withContext(Dispatchers.IO) {
                val pdf = PdfExporter.generatePdf(
                    context, title, pagesSnapshot, currentDoc.manualOrder
                )
                if (pdf == null) {
                    null
                } else {
                    PdfExporter.exportToDownloads(
                        context,
                        pdf,
                        PdfExporter.buildFileName(title)
                    )
                }
            }
            pdfBusy = null
            Toast.makeText(
                context,
                if (path != null) "已导出到 $path" else "导出 PDF 失败，请重试",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    fun sharePdf() {
        val currentDoc = doc ?: return
        if (pages.isEmpty() || pdfBusy != null || savingImages || sharingImages || ocrBusy) return
        val title = currentDoc.title
        val pagesSnapshot = pages
        pdfBusy = "share"
        scope.launch {
            val pdf = withContext(Dispatchers.IO) {
                PdfExporter.generatePdf(
                    context, title, pagesSnapshot, currentDoc.manualOrder
                )
            }
            pdfBusy = null
            if (pdf == null) {
                Toast.makeText(context, "生成 PDF 失败，请重试", Toast.LENGTH_LONG).show()
                return@launch
            }
            try {
                val uri = FileProvider.getUriForFile(
                    context,
                    "${context.packageName}.fileprovider",
                    pdf
                )
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = "application/pdf"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    putExtra(Intent.EXTRA_SUBJECT, title)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                context.startActivity(Intent.createChooser(intent, "分享 PDF"))
            } catch (e: Exception) {
                Toast.makeText(context, "无法打开分享面板", Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun saveImagesToGallery() {
        val currentDoc = doc ?: return
        if (pages.isEmpty() || pdfBusy != null || savingImages || sharingImages || ocrBusy) return
        val title = currentDoc.title
        val pagesSnapshot = pages
        savingImages = true
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                GalleryExporter.savePagesToGallery(
                    context, title, pagesSnapshot, currentDoc.manualOrder
                )
            }
            savingImages = false
            Toast.makeText(
                context,
                if (result != null) {
                    "已保存 ${result.count} 张图片到相册（${result.location}）"
                } else {
                    "保存图片失败，请重试"
                },
                Toast.LENGTH_LONG
            ).show()
        }
    }

    fun shareImages() {
        val currentDoc = doc ?: return
        if (pages.isEmpty() || pdfBusy != null || savingImages || sharingImages || ocrBusy) return
        val title = currentDoc.title
        val pagesSnapshot = pages
        sharingImages = true
        // sharePageImages 内部会 startActivity，需在主线程调用
        scope.launch {
            val ok = ImageSharer.sharePageImages(
                context, title, pagesSnapshot, currentDoc.manualOrder
            )
            sharingImages = false
            if (!ok) {
                Toast.makeText(
                    context,
                    "无法分享图片，请重试",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    fun recognizeText() {
        val currentDoc = doc ?: return
        if (pages.isEmpty() || pdfBusy != null || savingImages || sharingImages || ocrBusy) return
        val pagesSnapshot = pages
        ocrBusy = true
        scope.launch {
            val output = withContext(Dispatchers.IO) {
                runCatching {
                    OcrEngine.recognizePages(pagesSnapshot, currentDoc.manualOrder)
                }.getOrNull()
            }
            ocrBusy = false
            if (output == null) {
                Toast.makeText(
                    context,
                    "文字识别失败，请重试",
                    Toast.LENGTH_LONG
                ).show()
            } else {
                ocrResult = output.text.ifBlank { "未识别到文字" }
            }
        }
    }

    fun reorderPages(orderedPages: List<PageEntity>) {
        if (pdfBusy != null || savingImages || sharingImages || ocrBusy) return
        val ids = orderedPages.map { it.id }
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching { repository.reorderPages(documentId, ids) }.isSuccess
            }
            if (!ok) {
                Toast.makeText(context, "调整顺序失败，请重试", Toast.LENGTH_SHORT).show()
            }
        }
    }

    if (doc == null) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            CircularProgressIndicator()
        }
    } else {
        DocumentDetailScreen(
            document = doc,
            pages = pages,
            onBack = onBack,
            onAddPage = onAddPage,
            onRename = { showRename = true },
            onDeleteDocument = { confirmDeleteDocument = true },
            onOpenPage = onOpenPage,
            onDeletePage = { pageToDelete = it },
            onExportPdf = { exportPdf() },
            onSharePdf = { sharePdf() },
            pdfBusy = pdfBusy,
            onSaveImages = { saveImagesToGallery() },
            savingImages = savingImages,
            onShareImages = { shareImages() },
            sharingImages = sharingImages,
            onReorderPages = { reorderPages(it) },
            reorderEnabled = pages.size > 1 &&
                pdfBusy == null && !savingImages && !sharingImages && !ocrBusy,
            onRecognizeText = { recognizeText() },
            ocrBusy = ocrBusy
        )
    }

    if (showRename && doc != null) {
        RenameDialog(
            currentTitle = doc.title,
            onDismiss = { showRename = false },
            onConfirm = { newTitle ->
                showRename = false
                scope.launch {
                    withContext(Dispatchers.IO) {
                        runCatching { repository.renameDocument(documentId, newTitle) }
                    }
                }
            }
        )
    }

    if (confirmDeleteDocument) {
        AlertDialog(
            onDismissRequest = { confirmDeleteDocument = false },
            title = { Text("删除文档") },
            text = { Text("将删除该文档及全部 ${pages.size} 页图片，无法恢复。") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDeleteDocument = false
                    scope.launch {
                        withContext(Dispatchers.IO) {
                            runCatching { repository.deleteDocument(documentId) }
                        }
                        onDocumentDeleted()
                    }
                }) {
                    Text("删除", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmDeleteDocument = false }) { Text("取消") }
            }
        )
    }

    val pendingPage = pageToDelete
    if (pendingPage != null) {
        val pageNumber = pages.indexOfFirst { it.id == pendingPage.id } + 1
        AlertDialog(
            onDismissRequest = { pageToDelete = null },
            title = { Text("删除页面") },
            text = { Text("将删除第 $pageNumber 页及其图片文件，无法恢复。") },
            confirmButton = {
                TextButton(onClick = {
                    pageToDelete = null
                    scope.launch {
                        withContext(Dispatchers.IO) {
                            runCatching { repository.deletePage(pendingPage) }
                        }
                    }
                }) {
                    Text("删除", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { pageToDelete = null }) { Text("取消") }
            }
        )
    }

    val ocrText = ocrResult
    if (ocrText != null) {
        OcrResultDialog(
            text = ocrText,
            onDismiss = { ocrResult = null }
        )
    }
}

/** M6 OCR 识别结果弹窗：可滚动选择/复制/分享识别出的文字 */
@Composable
private fun OcrResultDialog(
    text: String,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("文字识别结果") },
        text = {
            SelectionContainer {
                Text(
                    text = text,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 380.dp)
                        .verticalScroll(rememberScrollState())
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                clipboard?.setPrimaryClip(ClipData.newPlainText("Xscan OCR", text))
                Toast.makeText(context, "已复制识别文字", Toast.LENGTH_SHORT).show()
            }) {
                Text("复制文字")
            }
        },
        dismissButton = {
            Row {
                TextButton(onClick = {
                    try {
                        val share = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_TEXT, text)
                        }
                        context.startActivity(Intent.createChooser(share, "分享文字"))
                    } catch (e: Exception) {
                        Toast.makeText(context, "无法打开分享面板", Toast.LENGTH_SHORT).show()
                    }
                }) {
                    Text("分享文字")
                }
                TextButton(onClick = onDismiss) {
                    Text("关闭")
                }
            }
        }
    )
}

@Composable
private fun DocumentDetailScreen(
    document: DocumentEntity,
    pages: List<PageEntity>,
    onBack: () -> Unit,
    onAddPage: () -> Unit,
    onRename: () -> Unit,
    onDeleteDocument: () -> Unit,
    onOpenPage: (PageEntity) -> Unit,
    onDeletePage: (PageEntity) -> Unit,
    onExportPdf: () -> Unit,
    onSharePdf: () -> Unit,
    pdfBusy: String?,
    onSaveImages: () -> Unit,
    savingImages: Boolean,
    onShareImages: () -> Unit,
    sharingImages: Boolean,
    onReorderPages: (List<PageEntity>) -> Unit,
    reorderEnabled: Boolean,
    onRecognizeText: () -> Unit,
    ocrBusy: Boolean
) {
    // 长按拖动排序状态：itemBounds 记录各页面卡片在根布局中的位置
    var draggingPageId by remember { mutableStateOf<Long?>(null) }
    var dragOffset by remember { mutableStateOf(Offset.Zero) }
    var dragStartPointerRoot by remember { mutableStateOf(Offset.Zero) }
    var dragTargetIndex by remember { mutableStateOf(-1) }
    val itemBounds = remember { mutableStateMapOf<Long, Rect>() }

    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 4.dp, end = 8.dp, top = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            TextButton(onClick = onBack) { Text("返回") }
            Text(
                text = document.title,
                style = MaterialTheme.typography.titleLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 4.dp)
            )
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "${pages.size} 页 · 创建于 ${formatDateTime(document.createdAt)}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f)
            )
            TextButton(
                onClick = onRename,
                contentPadding = PaddingValues(horizontal = 8.dp)
            ) {
                Text("重命名")
            }
            TextButton(
                onClick = onDeleteDocument,
                contentPadding = PaddingValues(horizontal = 8.dp)
            ) {
                Text("删除", color = MaterialTheme.colorScheme.error)
            }
        }

        if (pages.size > 1) {
            Text(
                text = if (reorderEnabled) {
                    "长按拖动页面图片可调整顺序"
                } else {
                    "当前操作进行中，暂不可拖动排序"
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, top = 2.dp)
            )
        }

        if (pages.isEmpty()) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("还没有页面", style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = "点击下方「添加页面（拍照）」继续扫描",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        } else {
            LazyVerticalGrid(
                columns = GridCells.Fixed(2),
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentPadding = PaddingValues(12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                itemsIndexed(pages, key = { _, page -> page.id }) { index, page ->
                    val isDragging = draggingPageId == page.id
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .zIndex(if (isDragging) 2f else 0f)
                            .graphicsLayer {
                                translationX = if (isDragging) dragOffset.x else 0f
                                translationY = if (isDragging) dragOffset.y else 0f
                                scaleX = if (isDragging) 1.03f else 1f
                                scaleY = if (isDragging) 1.03f else 1f
                                alpha = if (isDragging) 0.94f else 1f
                            }
                            .onGloballyPositioned { coords ->
                                itemBounds[page.id] = coords.boundsInRoot()
                            }
                            .pointerInput(reorderEnabled, pages) {
                                if (!reorderEnabled) return@pointerInput
                                detectDragGesturesAfterLongPress(
                                    onDragStart = { localStart ->
                                        val bounds = itemBounds[page.id]
                                        if (bounds != null) {
                                            draggingPageId = page.id
                                            dragOffset = Offset.Zero
                                            dragStartPointerRoot = Offset(
                                                bounds.left + localStart.x,
                                                bounds.top + localStart.y
                                            )
                                            dragTargetIndex = pages.indexOfFirst { it.id == page.id }
                                        }
                                    },
                                    onDrag = { change, dragAmount ->
                                        val activeId = draggingPageId
                                        if (activeId != null && activeId == page.id) {
                                            change.consume()
                                            dragOffset += dragAmount
                                            val pointer = dragStartPointerRoot + dragOffset
                                            for (i in pages.indices) {
                                                val candidate = pages[i]
                                                if (candidate.id == page.id) continue
                                                val b = itemBounds[candidate.id] ?: continue
                                                if (pointer.x >= b.left && pointer.x <= b.right &&
                                                    pointer.y >= b.top && pointer.y <= b.bottom
                                                ) {
                                                    dragTargetIndex = i
                                                    break
                                                }
                                            }
                                        }
                                    },
                                    onDragEnd = {
                                        val from = pages.indexOfFirst { it.id == page.id }
                                        val to = dragTargetIndex
                                        draggingPageId = null
                                        dragOffset = Offset.Zero
                                        dragTargetIndex = -1
                                        if (from >= 0 && to in pages.indices && to != from) {
                                            val newOrder = pages.toMutableList()
                                            val moved = newOrder.removeAt(from)
                                            newOrder.add(to, moved)
                                            onReorderPages(newOrder)
                                        }
                                    },
                                    onDragCancel = {
                                        draggingPageId = null
                                        dragOffset = Offset.Zero
                                        dragTargetIndex = -1
                                    }
                                )
                            }
                    ) {
                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onOpenPage(page) }
                        ) {
                            ScanImage(
                                path = page.imagePath,
                                contentDescription = "第 ${index + 1} 页",
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .aspectRatio(0.78f),
                                maxDim = 600,
                                contentScale = ContentScale.Crop
                            )
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "第 ${index + 1} 页 · ${filterLabel(page.filterKey)}",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(start = 4.dp)
                            )
                            TextButton(
                                onClick = { onDeletePage(page) },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                            ) {
                                Text(
                                    text = "删除",
                                    color = MaterialTheme.colorScheme.error,
                                    style = MaterialTheme.typography.labelMedium
                                )
                            }
                        }
                    }
                }
            }
        }

        // M5：PDF 导出 / 分享
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 16.dp, top = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            OutlinedButton(
                onClick = onExportPdf,
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp),
                enabled = pages.isNotEmpty() && pdfBusy == null &&
                    !savingImages && !sharingImages && !ocrBusy
            ) {
                if (pdfBusy == "export") {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp
                    )
                    Spacer(Modifier.width(8.dp))
                    Text("导出中")
                } else {
                    Text("导出 PDF")
                }
            }
            OutlinedButton(
                onClick = onSharePdf,
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp),
                enabled = pages.isNotEmpty() && pdfBusy == null &&
                    !savingImages && !sharingImages && !ocrBusy
            ) {
                if (pdfBusy == "share") {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp
                    )
                    Spacer(Modifier.width(8.dp))
                    Text("生成中")
                } else {
                    Text("分享 PDF")
                }
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 16.dp, top = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            OutlinedButton(
                onClick = onShareImages,
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp),
                enabled = pages.isNotEmpty() && pdfBusy == null &&
                    !savingImages && !sharingImages && !ocrBusy
            ) {
                if (sharingImages) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp
                    )
                    Spacer(Modifier.width(8.dp))
                    Text("分享中")
                } else {
                    Text("分享图片")
                }
            }
            OutlinedButton(
                onClick = onSaveImages,
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp),
                enabled = pages.isNotEmpty() && pdfBusy == null &&
                    !savingImages && !sharingImages && !ocrBusy
            ) {
                if (savingImages) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp
                    )
                    Spacer(Modifier.width(8.dp))
                    Text("保存中")
                } else {
                    Text("保存图片到相册")
                }
            }
        }

        // M6：OCR 文字识别
        OutlinedButton(
            onClick = onRecognizeText,
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 16.dp, top = 10.dp)
                .height(48.dp),
            enabled = pages.isNotEmpty() && pdfBusy == null &&
                !savingImages && !sharingImages && !ocrBusy
        ) {
            if (ocrBusy) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp
                )
                Spacer(Modifier.width(8.dp))
                Text("识别中…")
            } else {
                Text("识别文字（OCR）")
            }
        }

        Button(
            onClick = onAddPage,
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 16.dp)
                .height(52.dp)
        ) {
            Text("添加页面（拍照）", style = MaterialTheme.typography.titleMedium)
        }
    }
}

@Composable
private fun RenameDialog(
    currentTitle: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit
) {
    var text by remember(currentTitle) { mutableStateOf(currentTitle) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("重命名文档") },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                label = { Text("文档名称") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(text) },
                enabled = text.isNotBlank()
            ) {
                Text("确定")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}

/** filterKey -> 显示名；未知 key 原样显示 */
private fun filterLabel(key: String): String =
    ScanFilter.entries.firstOrNull { it.key == key }?.label ?: key
