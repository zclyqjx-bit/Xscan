package com.xscan.ui.camera

import android.graphics.PointF
import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.widget.Toast
import java.util.concurrent.TimeUnit
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.xscan.imaging.LiveDocumentDetector
import com.xscan.util.ImageStorage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.min

/**
 * 相机拍摄页（连续拍摄模式）：
 * - CameraX 预览 + 实时取景分析：每秒多次检测纸张四角，直接在预览上画出纸张边界
 * - 多帧稳定判定 + 清晰度/亮度/覆盖面积校验，稳定后自动拍照（可在顶部切换自动/手动）
 * - 手动快门始终可用；点按对焦、双指缩放、闪光灯开关
 * - 拍到的原图继续交给裁剪页处理并加入当前文档
 */
@Composable
fun CameraScreen(
    onImageCaptured: (String) -> Unit,
    onBack: () -> Unit,
    onFinish: () -> Unit,
    pageCount: Int
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val imageCapture = remember {
        ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
            .build()
    }
    val cameraRef = remember { AtomicReference<Camera?>(null) }
    val providerRef = remember { AtomicReference<ProcessCameraProvider?>(null) }
    val previewRef = remember { AtomicReference<PreviewView?>(null) }
    val zoomRef = remember { AtomicReference(0f) }
    val captureLock = remember { AtomicBoolean(false) }
    val disposed = remember { AtomicBoolean(false) }

    var cameraReady by remember { mutableStateOf(false) }
    var hasFlash by remember { mutableStateOf(false) }
    var torchOn by remember { mutableStateOf(false) }
    var autoCapture by remember { mutableStateOf(CameraScanSettings.autoCapture) }
    var capturing by remember { mutableStateOf(false) }
    var liveCorners by remember { mutableStateOf<List<PointF>?>(null) }
    var ready by remember { mutableStateOf(false) }
    var stabilityProgress by remember { mutableStateOf(0f) }
    var statusText by remember { mutableStateOf("正在启动相机…") }

    val currentOnImageCaptured = rememberUpdatedState(onImageCaptured)
    val currentCapturing = rememberUpdatedState(capturing)
    val currentAutoCapture = rememberUpdatedState(autoCapture)

    fun captureNow(corners: List<PointF>?) {
        if (!captureLock.compareAndSet(false, true)) return
        capturing = true
        statusText = "正在拍摄…"
        if (corners != null) CameraScanSettings.lastCapturedCorners = corners
        val file: File = ImageStorage.newOriginalFile(context)
        val options = ImageCapture.OutputFileOptions.Builder(file).build()
        try {
            imageCapture.takePicture(
                options,
                ContextCompat.getMainExecutor(context),
                object : ImageCapture.OnImageSavedCallback {
                    override fun onImageSaved(outputFileResults: ImageCapture.OutputFileResults) {
                        currentOnImageCaptured.value(file.absolutePath)
                    }

                    override fun onError(exception: ImageCaptureException) {
                        file.delete()
                        captureLock.set(false)
                        capturing = false
                        statusText = "拍摄失败，请重试"
                        Toast.makeText(
                            context,
                            "拍照失败: ${exception.message}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            )
        } catch (e: Exception) {
            file.delete()
            captureLock.set(false)
            capturing = false
            statusText = "拍摄失败，请重试"
            Toast.makeText(context, "拍照失败: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    fun toggleTorch() {
        val camera = cameraRef.get() ?: return
        val next = !torchOn
        try {
            camera.cameraControl.enableTorch(next)
            torchOn = next
        } catch (e: Exception) {
            Toast.makeText(context, "无法切换闪光灯", Toast.LENGTH_SHORT).show()
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            disposed.set(true)
            cameraRef.set(null)
            previewRef.set(null)
            providerRef.get()?.unbindAll()
            providerRef.set(null)
        }
    }

    LaunchedEffect(cameraReady) {
        if (!cameraReady) return@LaunchedEffect
        var lastValid: List<PointF>? = null
        var stableFrames = 0
        var lostFrames = 0
        var noDocumentSince = 0L
        val previousCaptured = if (pageCount > 0) {
            CameraScanSettings.lastCapturedCorners
        } else {
            null
        }
        var sceneChanged = previousCaptured == null
        var cooldownUntil = SystemClock.elapsedRealtime() + 1200L
        var loggedPreviewSize = false

        while (isActive) {
            if (currentCapturing.value) {
                delay(80)
                continue
            }
            val pv = previewRef.get()
            if (pv == null || pv.width == 0 || pv.height == 0) {
                delay(120)
                continue
            }
            val frame = try {
                pv.bitmap
            } catch (t: Throwable) {
                null
            }
            if (frame == null) {
                delay(120)
                continue
            }
            if (!loggedPreviewSize) {
                loggedPreviewSize = true
                Log.d(
                    "XscanCamera",
                    "preview=${pv.width}x${pv.height} analysisBitmap=${frame.width}x${frame.height}"
                )
            }
            val result = try {
                withContext(Dispatchers.Default) {
                    LiveDocumentDetector.analyze(frame)
                }
            } catch (t: Throwable) {
                LiveDocumentDetector.Result(null, 0f, 0f, 0f)
            }
            frame.recycle()

            val corners = result.corners
            val now = SystemClock.elapsedRealtime()
            if (corners != null) {
                lostFrames = 0
                noDocumentSince = 0L
                CameraScanSettings.lastDetectedCorners = corners
                if (!sceneChanged && previousCaptured != null &&
                    LiveDocumentDetector.maxCornerDistance(corners, previousCaptured) >
                    SCENE_CHANGE_DELTA
                ) {
                    sceneChanged = true
                }

                val marginsOk = corners.all {
                    it.x >= EDGE_MARGIN &&
                        it.x <= 1f - EDGE_MARGIN &&
                        it.y >= EDGE_MARGIN &&
                        it.y <= 1f - EDGE_MARGIN
                }
                val qualityOk = marginsOk &&
                    result.coverage in MIN_COVERAGE..MAX_COVERAGE &&
                    result.blurScore >= MIN_SHARPNESS &&
                    result.brightness in MIN_BRIGHTNESS..MAX_BRIGHTNESS

                if (qualityOk) {
                    val previous = lastValid
                    if (previous == null) {
                        stableFrames = 1
                    } else if (LiveDocumentDetector.maxCornerDistance(corners, previous) <=
                        STABILITY_DELTA
                    ) {
                        stableFrames = min(stableFrames + 1, REQUIRED_STABLE_FRAMES)
                    } else {
                        stableFrames = 1
                    }
                } else {
                    stableFrames = 0
                }
                lastValid = corners

                val shown = liveCorners?.let { smoothCorners(it, corners) } ?: corners
                liveCorners = shown
                ready = qualityOk

                val auto = currentAutoCapture.value
                stabilityProgress = if (auto && qualityOk) {
                    stableFrames.toFloat() / REQUIRED_STABLE_FRAMES.toFloat()
                } else {
                    0f
                }
                statusText = when {
                    !qualityOk -> qualityMessage(result, corners)
                    auto && !sceneChanged -> "请移开当前页或更换页面"
                    !auto -> "已识别，可点击快门"
                    stableFrames >= REQUIRED_STABLE_FRAMES && now >= cooldownUntil ->
                        "已稳定，正在自动拍摄…"
                    else -> "已识别，保持稳定…"
                }

                if (auto && qualityOk && sceneChanged && stableFrames >= REQUIRED_STABLE_FRAMES &&
                    now >= cooldownUntil && !currentCapturing.value
                ) {
                    captureNow(corners)
                }
            } else {
                lostFrames++
                if (lostFrames == 1) noDocumentSince = now
                if (noDocumentSince > 0L &&
                    now - noDocumentSince >= REARM_ABSENCE_MS
                ) {
                    sceneChanged = true
                }
                stableFrames = 0
                lastValid = null
                liveCorners = null
                ready = false
                stabilityProgress = 0f
                statusText = noDocumentMessage(result.brightness, result.blurScore)
            }

            delay(ANALYSIS_INTERVAL_MS)
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                val previewView = PreviewView(ctx)
                previewView.scaleType = PreviewView.ScaleType.FILL_CENTER
                previewRef.set(previewView)
                val cameraProviderFuture = ProcessCameraProvider.getInstance(ctx)
                cameraProviderFuture.addListener({
                    if (disposed.get()) return@addListener
                    try {
                        val cameraProvider = cameraProviderFuture.get()
                        providerRef.set(cameraProvider)
                        val preview = Preview.Builder().build().also {
                            it.setSurfaceProvider(previewView.surfaceProvider)
                        }
                        cameraProvider.unbindAll()
                        val camera = cameraProvider.bindToLifecycle(
                            lifecycleOwner,
                            CameraSelector.DEFAULT_BACK_CAMERA,
                            preview,
                            imageCapture
                        )
                        cameraRef.set(camera)
                        hasFlash = camera.cameraInfo.hasFlashUnit()
                        statusText = "将文档放入画面，保持四边可见"
                        cameraReady = true
                        // 启动时先对画面中心做一次 AF/AE，缩短首次对焦等待
                        previewView.post {
                            try {
                                if (previewView.width > 0 && previewView.height > 0) {
                                    val point = previewView.meteringPointFactory.createPoint(
                                        previewView.width / 2f,
                                        previewView.height / 2f
                                    )
                                    val action = FocusMeteringAction.Builder(
                                        point,
                                        FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE
                                    ).setAutoCancelDuration(2, TimeUnit.SECONDS).build()
                                    camera.cameraControl.startFocusAndMetering(action)
                                }
                            } catch (e: Exception) {
                                // 个别设备不支持自动对焦时忽略
                            }
                        }
                    } catch (e: Exception) {
                        statusText = "相机启动失败"
                        Toast.makeText(ctx, "相机启动失败: ${e.message}", Toast.LENGTH_LONG).show()
                    }
                }, ContextCompat.getMainExecutor(ctx))

                val scaleDetector = ScaleGestureDetector(
                    ctx,
                    object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                        override fun onScale(detector: ScaleGestureDetector): Boolean {
                            val camera = cameraRef.get() ?: return false
                            val nextZoom = (zoomRef.get() +
                                (detector.scaleFactor - 1f) * 0.5f).coerceIn(0f, 1f)
                            zoomRef.set(nextZoom)
                            try {
                                camera.cameraControl.setLinearZoom(nextZoom)
                            } catch (e: Exception) {
                                // 个别设备不支持线性缩放时忽略
                            }
                            return true
                        }
                    }
                )

                previewView.setOnTouchListener { _, event ->
                    scaleDetector.onTouchEvent(event)
                    if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                        val camera = cameraRef.get()
                        if (camera != null) {
                            try {
                                val point = previewView.meteringPointFactory
                                    .createPoint(event.x, event.y)
                                val action = FocusMeteringAction.Builder(
                                    point,
                                    FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE
                                ).build()
                                camera.cameraControl.startFocusAndMetering(action)
                            } catch (e: Exception) {
                                // 个别设备不支持点触对焦时忽略
                            }
                        }
                    }
                    true
                }
                previewView
            }
        )

        // 实时纸张边界叠加层
        Canvas(modifier = Modifier.fillMaxSize()) {
            val corners = liveCorners
            if (corners != null && corners.size == 4) {
                val points = corners.map {
                    Offset(it.x * size.width, it.y * size.height)
                }
                val quad = Path().apply {
                    moveTo(points[0].x, points[0].y)
                    lineTo(points[1].x, points[1].y)
                    lineTo(points[2].x, points[2].y)
                    lineTo(points[3].x, points[3].y)
                    close()
                }
                val dim = Path().apply {
                    fillType = PathFillType.EvenOdd
                    addRect(Rect(0f, 0f, size.width, size.height))
                    addPath(quad)
                }
                drawPath(dim, Color.Black.copy(alpha = 0.28f))
                val edgeColor = if (ready) Color(0xFF4CAF50) else Color(0xFFFFC107)
                drawPath(
                    quad,
                    color = edgeColor,
                    style = Stroke(width = 3.dp.toPx(), cap = StrokeCap.Round)
                )
                for (p in points) {
                    drawCircle(Color.White, radius = 6.dp.toPx(), center = p)
                    drawCircle(edgeColor, radius = 4.dp.toPx(), center = p)
                }
            }
        }

        // 顶部工具栏
        Row(
            modifier = Modifier
                .align(Alignment.TopStart)
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            CameraPill(text = "返回", onClick = onBack)
            Spacer(modifier = Modifier.weight(1f))
            if (hasFlash) {
                CameraPill(
                    text = if (torchOn) "闪光 开" else "闪光 关",
                    active = torchOn,
                    onClick = { toggleTorch() }
                )
                Spacer(modifier = Modifier.width(8.dp))
            }
            CameraPill(
                text = if (autoCapture) "自动" else "手动",
                active = autoCapture,
                onClick = {
                    autoCapture = !autoCapture
                    CameraScanSettings.autoCapture = autoCapture
                }
            )
        }

        Text(
            text = statusText,
            color = Color.White,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 64.dp)
                .background(Color.Black.copy(alpha = 0.45f), RoundedCornerShape(16.dp))
                .padding(horizontal = 14.dp, vertical = 7.dp)
        )

        // 已拍页数
        Text(
            text = "已拍 $pageCount 页",
            color = Color.White,
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(start = 20.dp, bottom = 82.dp)
                .background(Color.Black.copy(alpha = 0.5f), RoundedCornerShape(16.dp))
                .padding(horizontal = 12.dp, vertical = 6.dp)
        )

        // 结束连续拍摄
        Button(
            onClick = onFinish,
            enabled = !capturing,
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(end = 20.dp, bottom = 74.dp)
        ) {
            Text("完成")
        }

        // 快门 + 稳定进度环
        Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 48.dp)
                .size(88.dp)
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val stroke = 5.dp.toPx()
                val radius = (size.minDimension - stroke) / 2f
                drawCircle(
                    color = Color.White.copy(alpha = 0.35f),
                    radius = radius,
                    style = Stroke(stroke)
                )
                if (stabilityProgress > 0f) {
                    drawArc(
                        color = Color(0xFF4CAF50),
                        startAngle = -90f,
                        sweepAngle = 360f * stabilityProgress.coerceIn(0f, 1f),
                        useCenter = false,
                        style = Stroke(stroke, cap = StrokeCap.Round)
                    )
                }
            }
            Box(
                modifier = Modifier
                    .align(Alignment.Center)
                    .size(66.dp)
                    .clip(CircleShape)
                    .background(Color.White.copy(alpha = if (capturing) 0.45f else 0.92f))
                    .clickable(enabled = !capturing) {
                        captureNow(liveCorners ?: CameraScanSettings.lastDetectedCorners)
                    }
            )
        }
    }
}

@Composable
private fun CameraPill(
    text: String,
    onClick: () -> Unit,
    active: Boolean = false
) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(18.dp))
            .background(
                if (active) Color(0xFF4CAF50).copy(alpha = 0.92f)
                else Color.Black.copy(alpha = 0.48f)
            )
            .clickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 7.dp)
    ) {
        Text(text = text, color = Color.White)
    }
}

private object CameraScanSettings {
    var autoCapture: Boolean = true
    var lastCapturedCorners: List<PointF>? = null
    var lastDetectedCorners: List<PointF>? = null
}

private const val MIN_COVERAGE = 0.14f
private const val MAX_COVERAGE = 0.96f
private const val MIN_BRIGHTNESS = 40f
private const val MAX_BRIGHTNESS = 230f
private const val MIN_SHARPNESS = 35f
private const val EDGE_MARGIN = 0.015f
private const val STABILITY_DELTA = 0.012f
private const val SCENE_CHANGE_DELTA = 0.06f
private const val REQUIRED_STABLE_FRAMES = 4
private const val ANALYSIS_INTERVAL_MS = 160L
private const val REARM_ABSENCE_MS = 1000L

private fun noDocumentMessage(brightness: Float, blurScore: Float): String {
    return when {
        brightness < MIN_BRIGHTNESS -> "光线不足，请靠近光源"
        brightness > MAX_BRIGHTNESS -> "光线过强，请避开直射"
        blurScore < MIN_SHARPNESS -> "对焦中，请保持稳定"
        else -> "将文档放入画面，保持四边可见"
    }
}

private fun qualityMessage(
    result: LiveDocumentDetector.Result,
    corners: List<PointF>
): String {
    val marginsOk = corners.all {
        it.x >= EDGE_MARGIN &&
            it.x <= 1f - EDGE_MARGIN &&
            it.y >= EDGE_MARGIN &&
            it.y <= 1f - EDGE_MARGIN
    }
    if (!marginsOk) return "请留出文档四边，避免贴边"
    if (result.coverage < MIN_COVERAGE) return "靠近文档一些"
    if (result.coverage > MAX_COVERAGE) return "离文档远一些"
    if (result.brightness < MIN_BRIGHTNESS) return "光线不足，请靠近光源"
    if (result.brightness > MAX_BRIGHTNESS) return "光线过强，请避开直射"
    if (result.blurScore < MIN_SHARPNESS) return "对焦中，请保持稳定"
    return "调整文档位置"
}

/** 仅用于叠加层显示，避免边界在检测帧之间抖动；自动拍摄判定始终使用原始角点 */
private fun smoothCorners(previous: List<PointF>, current: List<PointF>): List<PointF> {
    if (previous.size != current.size) return current
    val alpha = 0.55f
    return current.mapIndexed { index, p ->
        val old = previous[index]
        PointF(
            old.x + (p.x - old.x) * alpha,
            old.y + (p.y - old.y) * alpha
        )
    }
}
