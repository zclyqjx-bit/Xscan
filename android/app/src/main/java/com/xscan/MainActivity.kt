package com.xscan

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import com.xscan.data.PageEntity
import com.xscan.data.ScanRepository
import com.xscan.data.XscanDatabase
import com.xscan.ui.camera.CameraScreen
import com.xscan.ui.crop.CropScreen
import com.xscan.ui.detail.DocumentDetailRoute
import com.xscan.ui.detail.PageViewerScreen
import com.xscan.ui.home.HomeScreen
import com.xscan.util.ImageImporter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 应用内页面状态机。
 * 连续拍摄流程：首页文档列表 -> 相机（连续拍摄）-> 拍照后直接进入裁剪页
 * （确认后直接应用默认「增强」滤镜并保存本页，回到相机继续拍）-> 相机点「完成」-> 文档详情。
 * 导入流程：首页/分享 intent 选择图片 -> 裁剪（确认后直接增强保存）-> 依次保存为新文档 -> 文档详情。
 * 文档详情可继续添加多页 / 预览 / 删除 / 导出分享 PDF / 存相册 / 分享图片。
 */
sealed interface Screen {
    data object Home : Screen
    data class Camera(val documentId: Long?) : Screen
    data class Crop(
        val imagePath: String,
        val documentId: Long?,
        val fromImport: Boolean = false
    ) : Screen

    data class DocumentDetail(val documentId: Long) : Screen
    data class PageView(
        val documentId: Long,
        val pageId: Long,
        val imagePath: String
    ) : Screen
}

class MainActivity : ComponentActivity() {

    /** 从其他应用分享进来的图片 URI（微信、相册、文件管理器等） */
    private val sharedImageUris = mutableStateOf<List<Uri>>(emptyList())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleShareIntent(intent)
        enableEdgeToEdge()
        setContent {
            MaterialTheme {
                XscanApp(sharedImageUrisState = sharedImageUris)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShareIntent(intent)
    }

    private fun handleShareIntent(intent: Intent?) {
        val uris = extractSharedImageUris(intent)
        if (uris.isNotEmpty()) {
            sharedImageUris.value = uris
        }
    }

    private fun extractSharedImageUris(intent: Intent?): List<Uri> {
        if (intent == null) return emptyList()
        val type = intent.type
        return when (intent.action) {
            Intent.ACTION_SEND -> {
                if (type != null && !type.startsWith("image/")) return emptyList()
                val uri = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                if (uri != null) listOf(uri) else emptyList()
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                if (type != null && !type.startsWith("image/")) return emptyList()
                val uris = IntentCompat.getParcelableArrayListExtra(
                    intent, Intent.EXTRA_STREAM, Uri::class.java
                )
                uris ?: emptyList()
            }
            else -> emptyList()
        }
    }
}

@Composable
fun XscanApp(sharedImageUrisState: MutableState<List<Uri>>? = null) {
    val context = LocalContext.current
    val repository = remember {
        ScanRepository(XscanDatabase.get(context).documentDao())
    }
    val scope = rememberCoroutineScope()
    var screen by remember { mutableStateOf<Screen>(Screen.Home) }

    // 导入队列：多张图片依次走 裁剪 -> 滤镜 -> 保存，保存完最后一张进入文档详情
    var pendingImports by remember { mutableStateOf<List<String>>(emptyList()) }
    var showWeChatImportGuide by remember { mutableStateOf(false) }

    // 相机权限状态
    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasCameraPermission = granted
        if (!granted) {
            Toast.makeText(context, "需要相机权限才能拍照", Toast.LENGTH_LONG).show()
        }
    }

    /** 继续处理导入队列：有下一张 -> 裁剪页；没有 -> 文档详情（无文档则回首页） */
    fun continueImportQueue(documentId: Long?) {
        val next = pendingImports.firstOrNull()
        if (next != null) {
            pendingImports = pendingImports.drop(1)
            screen = Screen.Crop(next, documentId, fromImport = true)
        } else {
            screen = if (documentId != null) {
                Screen.DocumentDetail(documentId)
            } else {
                Screen.Home
            }
        }
    }

    /** 把选中的图片 URI 复制到私有目录，然后逐张进入裁剪/滤镜流程 */
    fun importUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        scope.launch {
            val paths = withContext(Dispatchers.IO) {
                ImageImporter.copyUrisToLocal(context, uris)
            }
            if (paths.isEmpty()) {
                Toast.makeText(context, "导入图片失败，请重试", Toast.LENGTH_LONG).show()
            } else {
                pendingImports = paths.drop(1)
                screen = Screen.Crop(paths.first(), documentId = null, fromImport = true)
            }
        }
    }

    // 系统照片选择器（Android 13+ 原生；旧系统自动回退到文档选择器），无需存储权限，可多选
    val photoPickerLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(20)
    ) { uris ->
        if (uris.isNotEmpty()) importUris(uris)
    }

    fun launchPhotoPicker() {
        photoPickerLauncher.launch(
            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
        )
    }

    // 接收来自微信/相册等应用分享进来的图片（ACTION_SEND / ACTION_SEND_MULTIPLE）
    LaunchedEffect(sharedImageUrisState?.value) {
        val shared = sharedImageUrisState?.value.orEmpty()
        if (shared.isNotEmpty()) {
            sharedImageUrisState?.value = emptyList()
            importUris(shared)
        }
    }

    BackHandler(enabled = screen !is Screen.Home) {
        val current = screen
        when (current) {
            is Screen.Home -> {}
            is Screen.Camera -> screen = if (current.documentId != null) {
                Screen.DocumentDetail(current.documentId)
            } else {
                Screen.Home
            }
            is Screen.Crop -> if (current.fromImport) {
                continueImportQueue(current.documentId)
            } else {
                // 拍照流程已无预览页：裁剪页返回直接回到相机
                screen = Screen.Camera(current.documentId)
            }
            is Screen.DocumentDetail -> screen = Screen.Home
            is Screen.PageView -> screen = Screen.DocumentDetail(current.documentId)
        }
    }

    Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            when (val current = screen) {
                is Screen.Home -> {
                    val documentsFlow = remember { repository.observeDocuments() }
                    val documents by documentsFlow.collectAsState(initial = emptyList())
                    HomeScreen(
                        documents = documents,
                        onOpenDocument = { id -> screen = Screen.DocumentDetail(id) },
                        onNewScan = { screen = Screen.Camera(documentId = null) },
                        onImportGallery = { launchPhotoPicker() },
                        onImportWeChat = { showWeChatImportGuide = true }
                    )
                }

                is Screen.Camera -> {
                    if (hasCameraPermission) {
                        val cameraDocumentId = current.documentId
                        val pagesFlow = remember(cameraDocumentId) {
                            if (cameraDocumentId == null) {
                                flowOf(emptyList<PageEntity>())
                            } else {
                                repository.observePages(cameraDocumentId)
                            }
                        }
                        val cameraPages by pagesFlow.collectAsState(initial = emptyList())
                        CameraScreen(
                            pageCount = cameraPages.size,
                            onImageCaptured = { path ->
                                // 拍照后不再经过预览页，直接进入裁剪页确认
                                screen = Screen.Crop(path, cameraDocumentId, fromImport = false)
                            },
                            onBack = {
                                screen = if (cameraDocumentId != null) {
                                    Screen.DocumentDetail(cameraDocumentId)
                                } else {
                                    Screen.Home
                                }
                            },
                            onFinish = {
                                // 连续拍摄结束：有页面进入文档详情，无页面回首页
                                screen = if (cameraDocumentId != null && cameraPages.isNotEmpty()) {
                                    Screen.DocumentDetail(cameraDocumentId)
                                } else {
                                    Screen.Home
                                }
                            }
                        )
                    } else {
                        PermissionRequest(
                            onRequest = {
                                permissionLauncher.launch(Manifest.permission.CAMERA)
                            },
                            onBack = {
                                screen = if (current.documentId != null) {
                                    Screen.DocumentDetail(current.documentId)
                                } else {
                                    Screen.Home
                                }
                            }
                        )
                    }
                }

                is Screen.Crop -> CropScreen(
                    imagePath = current.imagePath,
                    retakeLabel = if (current.fromImport) "跳过" else "重拍",
                    fullFrameOnFail = current.fromImport,
                    // 仅导入图片允许按文字方向自动旋转；相机照片保持竖拍方向
                    autoRotateText = current.fromImport,
                    onRetake = {
                        if (current.fromImport) {
                            continueImportQueue(current.documentId)
                        } else {
                            screen = Screen.Camera(current.documentId)
                        }
                    },
                    onDone = { savedPath, sourcePath, filter ->
                        val documentId = current.documentId
                        val fromImport = current.fromImport
                        scope.launch {
                            val targetDocId = withContext(Dispatchers.IO) {
                                try {
                                    repository.addPage(
                                        documentId = documentId,
                                        imagePath = savedPath,
                                        sourcePath = sourcePath,
                                        filterKey = filter.key
                                    )
                                } catch (e: Exception) {
                                    null
                                }
                            }
                            if (targetDocId != null) {
                                if (fromImport) {
                                    // 导入流程：继续下一张导入图片，全部完成后进入文档详情
                                    continueImportQueue(targetDocId)
                                } else {
                                    // 连续拍摄：确认裁剪并保存后直接回到相机继续拍下一页
                                    screen = Screen.Camera(targetDocId)
                                }
                            } else {
                                Toast.makeText(
                                    context,
                                    "保存到文档失败，请重试",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    }
                )

                is Screen.DocumentDetail -> DocumentDetailRoute(
                    repository = repository,
                    documentId = current.documentId,
                    onBack = { screen = Screen.Home },
                    onAddPage = { screen = Screen.Camera(current.documentId) },
                    onOpenPage = { page ->
                        screen = Screen.PageView(
                            documentId = current.documentId,
                            pageId = page.id,
                            imagePath = page.imagePath
                        )
                    },
                    onDocumentDeleted = { screen = Screen.Home }
                )

                is Screen.PageView -> PageViewerScreen(
                    imagePath = current.imagePath,
                    onBack = { screen = Screen.DocumentDetail(current.documentId) },
                    onDelete = {
                        val pageId = current.pageId
                        val documentId = current.documentId
                        scope.launch {
                            withContext(Dispatchers.IO) {
                                runCatching { repository.deletePageById(pageId) }
                            }
                            screen = Screen.DocumentDetail(documentId)
                        }
                    }
                )
            }
        }
    }

    if (showWeChatImportGuide) {
        AlertDialog(
            onDismissRequest = { showWeChatImportGuide = false },
            title = { Text("从微信导入图片") },
            text = {
                Text(
                    "方式一：在微信中长按图片 → 保存到手机，然后点击下方「选择微信图片」，" +
                        "在系统相册中选中刚保存的图片。\n\n" +
                        "方式二：在微信中使用「分享 / 用其他应用打开」并选择 Xscan，可直接导入处理。"
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    showWeChatImportGuide = false
                    launchPhotoPicker()
                }) {
                    Text("选择微信图片")
                }
            },
            dismissButton = {
                TextButton(onClick = { showWeChatImportGuide = false }) {
                    Text("取消")
                }
            }
        )
    }
}

@Composable
private fun PermissionRequest(onRequest: () -> Unit, onBack: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = "需要相机权限来拍摄文档",
            modifier = Modifier.padding(top = 200.dp, bottom = 24.dp)
        )
        Button(onClick = onRequest) {
            Text("授予权限")
        }
        TextButton(onClick = onBack) {
            Text("返回首页")
        }
    }
}
