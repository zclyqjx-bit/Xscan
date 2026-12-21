package com.xscan.ui.crop

import android.graphics.Bitmap
import android.util.Log
import android.widget.Toast
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.xscan.imaging.DocumentDetector
import com.xscan.imaging.ImageEnhancer
import com.xscan.imaging.PageBowDewarper
import com.xscan.imaging.PageMarginDewarper
import com.xscan.imaging.PageOrientation
import com.xscan.imaging.PageSurfaceDewarper
import com.xscan.imaging.PerspectiveCorrector
import com.xscan.imaging.ScanFilter
import com.xscan.util.ImageStorage
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.opencv.core.Point
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/** 角点手柄判定半径（屏幕像素） */
private const val TOUCH_RADIUS = 72f

/**
 * 裁剪矫正页面：
 * 自动检测文档边缘 -> 显示检测四边形 -> 四角可拖动微调 ->
 * 确认矫正后直接应用默认「增强」滤镜并保存本页（不再进入滤镜结果页）。
 * @param autoRotateText 是否按文字方向自动旋转 90°：仅导入图片启用；
 *                       相机照片保持拍摄方向，避免竖拍页面被误判成横向
 */
@Composable
fun CropScreen(
    imagePath: String,
    onRetake: () -> Unit,
    onDone: (savedPath: String, sourcePath: String, filter: ScanFilter) -> Unit,
    retakeLabel: String = "重拍",
    fullFrameOnFail: Boolean = false,
    autoRotateText: Boolean = true
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var bitmap by remember { mutableStateOf<Bitmap?>(null) }
    var corners by remember { mutableStateOf<List<Offset>?>(null) }
    var autoDetected by remember { mutableStateOf(false) }
    /** 加载时是否因文字方向为竖向而自动顺时针旋转了 90° */
    var autoRotated by remember { mutableStateOf(false) }
    var processing by remember { mutableStateOf(false) }
    var dragIndex by remember { mutableStateOf(-1) }
    var dragPosition by remember { mutableStateOf<Offset?>(null) }

    // 检测逻辑提取为局部函数，「重新检测」按钮可复用（必须先于调用点声明）
    suspend fun runDetection(bmp: Bitmap) {
        val pts = withContext(Dispatchers.Default) { DocumentDetector.detect(bmp) }
        corners = when {
            pts != null -> pts.map { Offset(it.x.toFloat(), it.y.toFloat()) }
            // 导入的图片（尤其是微信/相册里已裁好的页面）检测失败时默认用整张图，
            // 避免默认内缩裁剪框切掉标题/页边内容
            fullFrameOnFail -> listOf(
                Offset(0f, 0f),
                Offset(bmp.width.toFloat(), 0f),
                Offset(bmp.width.toFloat(), bmp.height.toFloat()),
                Offset(0f, bmp.height.toFloat())
            )
            else -> DocumentDetector.defaultCorners(bmp.width, bmp.height)
                .map { Offset(it.x.toFloat(), it.y.toFloat()) }
        }
        autoDetected = pts != null
    }

    // 加载图片（降采样到 2000px）→ 导入图片先检测文档并做透视拉平，再判断拉平后页面内容的方向
    // → 需要时顺时针旋转 90° 后重新检测；横排页面直接复用初次检测结果。
    LaunchedEffect(imagePath) {
        val decoded = withContext(Dispatchers.Default) {
            ImageStorage.decodeSampledBitmap(imagePath, maxDim = 2000)
        }
        autoRotated = false
        var work = decoded
        var initialPoints: List<Point>? = null
        var rotated = false
        if (decoded != null && autoRotateText) {
            val needRotate = withContext(Dispatchers.Default) {
                val pts = DocumentDetector.detect(decoded)
                initialPoints = pts
                var pagePreview: Bitmap? = null
                try {
                    if (pts != null) {
                        pagePreview = try {
                            PerspectiveCorrector.warp(decoded, pts)
                        } catch (e: OutOfMemoryError) {
                            null
                        } catch (e: Exception) {
                            null
                        }
                    }
                    // 方向判断基于拉平后的页面内容，避免桌面/阴影/背景干扰；
                    // 检测失败时退回对整图判断
                    PageOrientation.isVerticalText(pagePreview ?: decoded)
                } finally {
                    if (pagePreview != null && pagePreview !== decoded) pagePreview.recycle()
                }
            }
            if (needRotate) {
                val rotatedBmp = withContext(Dispatchers.Default) {
                    PageOrientation.rotateCopy(decoded, 90)
                }
                if (rotatedBmp !== decoded) {
                    decoded.recycle()
                    work = rotatedBmp
                    autoRotated = true
                    rotated = true
                }
            }
        }
        bitmap = work
        if (work != null) {
            val pts = initialPoints
            if (!rotated && pts != null) {
                // 方向无需旋转：直接复用初次检测结果，避免重复检测
                corners = pts.map { Offset(it.x.toFloat(), it.y.toFloat()) }
                autoDetected = true
            } else {
                runDetection(work)
            }
        }
    }


    Column(modifier = Modifier.fillMaxSize()) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .background(Color.Black)
        ) {
            val bmp = bitmap
            val pts = corners
            if (bmp != null && pts != null) {
                val cw = constraints.maxWidth.toFloat()
                val ch = constraints.maxHeight.toFloat()
                val bw = bmp.width.toFloat()
                val bh = bmp.height.toFloat()

                // 图片按 Fit 居中显示
                val scale = min(cw / bw, ch / bh)
                val imgW = bw * scale
                val imgH = bh * scale
                val offX = (cw - imgW) / 2f
                val offY = (ch - imgH) / 2f

                fun screenToImage(p: Offset): Offset =
                    Offset((p.x - offX) / scale, (p.y - offY) / scale)

                fun imageToScreen(p: Offset): Offset =
                    Offset(p.x * scale + offX, p.y * scale + offY)

                // 手势回调需要最新状态
                val cornersState = rememberUpdatedState(pts)
                val dragIndexState = rememberUpdatedState(dragIndex)

                Canvas(
                    modifier = Modifier
                        .fillMaxSize()
                        .pointerInput(Unit) {
                            detectDragGestures(
                                onDragStart = { pos ->
                                    // 找按下位置最近的角点
                                    val list = cornersState.value
                                    var best = -1
                                    var bestDist = TOUCH_RADIUS
                                    list.forEachIndexed { i, c ->
                                        val d = (imageToScreen(c) - pos).getDistance()
                                        if (d <= bestDist) {
                                            bestDist = d
                                            best = i
                                        }
                                    }
                                    dragIndex = best
                                    dragPosition = pos
                                },
                                onDrag = { change, _ ->
                                    val idx = dragIndexState.value
                                    val list = cornersState.value
                                    if (idx >= 0) {
                                        val imgPos = screenToImage(change.position)
                                        corners = list.toMutableList().also {
                                            it[idx] = Offset(
                                                imgPos.x.coerceIn(0f, bw),
                                                imgPos.y.coerceIn(0f, bh)
                                            )
                                        }
                                    }
                                    dragPosition = change.position
                                },
                                onDragEnd = {
                                    dragIndex = -1
                                    dragPosition = null
                                },
                                onDragCancel = {
                                    dragIndex = -1
                                    dragPosition = null
                                }
                            )
                        }
                ) {
                    // 原图
                    drawImage(
                        image = bmp.asImageBitmap(),
                        dstOffset = IntOffset(offX.roundToInt(), offY.roundToInt()),
                        dstSize = IntSize(imgW.roundToInt(), imgH.roundToInt())
                    )
                    // 检测四边形
                    val path = Path().apply {
                        moveTo(imageToScreen(pts[0]).x, imageToScreen(pts[0]).y)
                        lineTo(imageToScreen(pts[1]).x, imageToScreen(pts[1]).y)
                        lineTo(imageToScreen(pts[2]).x, imageToScreen(pts[2]).y)
                        lineTo(imageToScreen(pts[3]).x, imageToScreen(pts[3]).y)
                        close()
                    }
                    drawPath(path, Color(0xFF4CAF50), style = Stroke(width = 5f))
                    // 四个角点手柄（拖动中的角点高亮为黄色）
                    pts.forEachIndexed { i, c ->
                        val s = imageToScreen(c)
                        val ringColor = if (i == dragIndex) Color(0xFFFFEB3B) else Color(0xFF4CAF50)
                        drawCircle(Color.White, radius = 30f, center = s)
                        drawCircle(ringColor, radius = 26f, center = s)
                        drawCircle(Color.White, radius = 12f, center = s)
                    }

                    // 拖动中的放大镜：局部 3 倍放大 + 十字准星，帮助精确对准纸张角
                    val dragPos = dragPosition
                    if (dragIndex >= 0 && dragPos != null) {
                        val zoom = 3f
                        val winPx = 180.dp.toPx()
                        // 窗口位置：默认在手指上方，越界则移到下方/侧边
                        var winLeft = dragPos.x - winPx / 2
                        var winTop = dragPos.y - winPx - 32.dp.toPx()
                        if (winTop < 0f) winTop = dragPos.y + 32.dp.toPx()
                        winLeft = winLeft.coerceIn(0f, (cw - winPx).coerceAtLeast(0f))
                        winTop = winTop.coerceIn(0f, (ch - winPx).coerceAtLeast(0f))
                        // 源区域（工作图坐标）
                        val imgPt = screenToImage(dragPos)
                        val srcR = winPx / zoom / 2
                        val srcSide = (srcR * 2).toInt()
                        val srcLeft = (imgPt.x - srcR).toInt().coerceIn(0, bmp.width - srcSide)
                        val srcTop = (imgPt.y - srcR).toInt().coerceIn(0, bmp.height - srcSide)
                        // 放大镜背景 + 局部放大图
                        drawRect(
                            Color.Black,
                            topLeft = Offset(winLeft, winTop),
                            size = Size(winPx, winPx)
                        )
                        drawImage(
                            image = bmp.asImageBitmap(),
                            srcOffset = IntOffset(srcLeft, srcTop),
                            srcSize = IntSize(srcSide, srcSide),
                            dstOffset = IntOffset(winLeft.toInt(), winTop.toInt()),
                            dstSize = IntSize(winPx.toInt(), winPx.toInt())
                        )
                        // 边框 + 十字准星
                        drawRect(
                            Color(0xFF4CAF50),
                            topLeft = Offset(winLeft, winTop),
                            size = Size(winPx, winPx),
                            style = Stroke(width = 4f)
                        )
                        val cxLine = winLeft + winPx / 2
                        val cyLine = winTop + winPx / 2
                        drawLine(Color(0xFFFF5252), Offset(cxLine - 14f, cyLine), Offset(cxLine + 14f, cyLine), 2f)
                        drawLine(Color(0xFFFF5252), Offset(cxLine, cyLine - 14f), Offset(cxLine, cyLine + 14f), 2f)
                    }
                }

                // 检测状态提示
                Text(
                    text = when {
                        autoDetected && autoRotated ->
                            "已自动校正页面方向并检测到边缘，可拖动角点微调"
                        autoDetected -> "已自动检测到文档边缘，可拖动角点微调"
                        fullFrameOnFail && autoRotated ->
                            "未检测到文档边缘：已用整张图片并自动旋转方向，可微调"
                        fullFrameOnFail ->
                            "未检测到文档边缘：已使用整张图片，可拖动角点微调"
                        autoRotated ->
                            "未检测到文档边缘（已自动旋转方向）：请拖动四角框选文档"
                        else -> "未检测到文档边缘：请拖动四角框选文档"
                    },
                    color = if (autoDetected) Color(0xFF4CAF50) else Color(0xFFFF5252),
                    modifier = Modifier
                        .padding(16.dp)
                        .background(Color.Black.copy(alpha = 0.5f))
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                )

                // 处理中遮罩
                if (processing) {
                    CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
                }
            } else {
                CircularProgressIndicator(modifier = Modifier.padding(24.dp))
            }
        }

        // 底部操作栏
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            OutlinedButton(
                onClick = onRetake,
                modifier = Modifier.weight(1f),
                enabled = !processing
            ) {
                Text(retakeLabel)
            }
            OutlinedButton(
                onClick = {
                    val bmp = bitmap ?: return@OutlinedButton
                    scope.launch { runDetection(bmp) }
                },
                modifier = Modifier.weight(1f),
                enabled = !processing && bitmap != null
            ) {
                Text("重新检测")
            }
            Button(
                onClick = {
                    val bmp = bitmap ?: return@Button
                    val list = corners ?: return@Button
                    processing = true
                    scope.launch {
                        val saved = withContext(Dispatchers.Default) {
                            val warped = try {
                                // 高清矫正：用原图（不降采样）做透视变换，
                                // 角点按 原图/工作图 比例映射，输出高清结果
                                val full = ImageStorage.decodeFullBitmap(imagePath)
                                if (full != null) {
                                    // 工作图若已自动旋转 90°，全分辨率原图也同步旋转，
                                    // 这样显示坐标系下的角点可直接按比例映射到全图
                                    var source = full
                                    if (autoRotated) {
                                        val rotatedFull = PageOrientation.rotateCopy(full, 90)
                                        if (rotatedFull !== full) {
                                            full.recycle()
                                            source = rotatedFull
                                        }
                                    }
                                    val sx = source.width.toDouble() / bmp.width
                                    val sy = source.height.toDouble() / bmp.height
                                    val mapped = list.map {
                                        Point(it.x.toDouble() * sx, it.y.toDouble() * sy)
                                    }
                                    val out = PerspectiveCorrector.warp(source, mapped)
                                    if (out != source) source.recycle()
                                    out
                                } else {
                                    PerspectiveCorrector.warp(
                                        bmp,
                                        list.map { Point(it.x.toDouble(), it.y.toDouble()) }
                                    )
                                }
                            } catch (e: OutOfMemoryError) {
                                // 内存不足兜底：退回工作图矫正
                                PerspectiveCorrector.warp(
                                    bmp,
                                    list.map { Point(it.x.toDouble(), it.y.toDouble()) }
                                )
                            }
                            // 页面水平修正：自动检测并拉直残余小角度倾斜
                            val deskewed = try {
                                PageOrientation.deskew(warped)
                            } catch (e: OutOfMemoryError) {
                                warped
                            } catch (e: Exception) {
                                warped
                            }
                            var filtered: Bitmap? = null
                            var preview: Bitmap? = null
                            var result: Triple<String, String, ScanFilter>? = null
                            // 页面排序时间：导入图为原图拍摄/生成时间（导入时写入文件修改时间），
                            // 相机图为拍摄时间；同一时间戳多页时自动 +1ms 保持顺序
                            val sourceTime = File(imagePath).lastModified()
                            val baseTime = if (sourceTime > 0L) sourceTime else System.currentTimeMillis()
                            val pageTimestamp = ImageStorage.uniqueProcessedTimestamp(context, baseTime)
                            try {
                                // 先保存未加滤镜的矫正图作为源图
                                val sourceFile = ImageStorage.newProcessedFile(
                                    context,
                                    timestampMs = pageTimestamp
                                )
                                if (ImageStorage.saveJpeg(deskewed, sourceFile, quality = 92)) {
                                    // 默认应用「增强」滤镜；全分辨率处理 OOM 时退回预览分辨率
                                    filtered = try {
                                        ImageEnhancer.apply(deskewed, ScanFilter.ENHANCE)
                                    } catch (e: OutOfMemoryError) {
                                        null
                                    } catch (e: Exception) {
                                        null
                                    }
                                    if (filtered == null) {
                                        preview = ImageStorage.decodeSampledBitmap(
                                            sourceFile.absolutePath, maxDim = 1600
                                        )
                                        val previewBitmap = preview
                                        if (previewBitmap != null) {
                                            filtered = try {
                                                ImageEnhancer.apply(
                                                    previewBitmap,
                                                    ScanFilter.ENHANCE
                                                )
                                            } catch (e: OutOfMemoryError) {
                                                null
                                            } catch (e: Exception) {
                                                null
                                            }
                                        }
                                    }
                                    val filteredBitmap = filtered
                                    if (filteredBitmap != null) {
                                        // 整页曲面校正 + 顶部曲面校正 + 左右边距拉直：
                                        // 均用增强图检测，同一几何映射同时应用到源图和增强图
                                        var finalFiltered = filteredBitmap
                                        var finalSource = deskewed
                                        var surfaceResult: Pair<Bitmap, Bitmap>? = null
                                        var bowResult: Pair<Bitmap, Bitmap>? = null
                                        var marginResult: Pair<Bitmap, Bitmap>? = null
                                        var deskewResult: Pair<Bitmap, Bitmap>? = null
                                        try {
                                            if (filteredBitmap.width == deskewed.width &&
                                                filteredBitmap.height == deskewed.height
                                            ) {
                                                // 整页任意位置（上/中/下及侧边）的卷曲
                                                surfaceResult = try {
                                                    PageSurfaceDewarper.dewarpPair(
                                                        context, filteredBitmap, deskewed
                                                    )
                                                } catch (e: OutOfMemoryError) {
                                                    null
                                                } catch (e: Exception) {
                                                    null
                                                }
                                                if (surfaceResult != null) {
                                                    finalSource = surfaceResult.first
                                                    finalFiltered = surfaceResult.second
                                                }
                                                bowResult = try {
                                                    PageBowDewarper.dewarpPair(
                                                        finalFiltered, finalSource
                                                    )
                                                } catch (e: OutOfMemoryError) {
                                                    null
                                                } catch (e: Exception) {
                                                    null
                                                }
                                                if (bowResult != null) {
                                                    finalSource = bowResult.first
                                                    finalFiltered = bowResult.second
                                                }
                                                marginResult = try {
                                                    PageMarginDewarper.dewarpPair(
                                                        finalFiltered, finalSource
                                                    )
                                                } catch (e: OutOfMemoryError) {
                                                    null
                                                } catch (e: Exception) {
                                                    null
                                                }
                                                if (marginResult != null) {
                                                    finalSource = marginResult.first
                                                    finalFiltered = marginResult.second
                                                }
                                                // 曲面/边距校正后再做一次最终水平校正：
                                                // 整页去弯和顶部弧线校正可能留下整体轻微倾斜
                                                if (surfaceResult != null ||
                                                    bowResult != null ||
                                                    marginResult != null
                                                ) {
                                                    var rotatedFiltered: Bitmap? = null
                                                    var rotatedSource: Bitmap? = null
                                                    try {
                                                        val angle =
                                                            PageOrientation.detectSkewAngle(
                                                                finalFiltered
                                                            )
                                                        if (abs(angle) >= 0.5) {
                                                            val newFiltered =
                                                                PageOrientation.deskew(
                                                                    finalFiltered, angle
                                                                )
                                                            val newSource =
                                                                PageOrientation.deskew(
                                                                    finalSource, angle
                                                                )
                                                            if (newFiltered !== finalFiltered &&
                                                                newSource !== finalSource
                                                            ) {
                                                                rotatedFiltered = newFiltered
                                                                rotatedSource = newSource
                                                                deskewResult = Pair(
                                                                    newSource, newFiltered
                                                                )
                                                                finalSource = newSource
                                                                finalFiltered = newFiltered
                                                                Log.d(
                                                                    "CropScreen",
                                                                    "final deskew angle=$angle"
                                                                )
                                                            } else {
                                                                if (newFiltered !== finalFiltered) {
                                                                    newFiltered.recycle()
                                                                }
                                                                if (newSource !== finalSource) {
                                                                    newSource.recycle()
                                                                }
                                                            }
                                                        }
                                                    } catch (e: OutOfMemoryError) {
                                                        rotatedFiltered?.recycle()
                                                        rotatedSource?.recycle()
                                                        Log.w(
                                                            "CropScreen",
                                                            "final deskew skipped: out of memory"
                                                        )
                                                    } catch (e: Exception) {
                                                        rotatedFiltered?.recycle()
                                                        rotatedSource?.recycle()
                                                        Log.w(
                                                            "CropScreen",
                                                            "final deskew skipped: ${e.message}"
                                                        )
                                                    }
                                                }
                                            }
                                            var sourceSaved = true
                                            if (surfaceResult != null ||
                                                bowResult != null ||
                                                marginResult != null ||
                                                deskewResult != null
                                            ) {
                                                sourceSaved = ImageStorage.saveJpeg(
                                                    finalSource, sourceFile, quality = 92
                                                )
                                            }
                                            if (sourceSaved) {
                                                val imageFile = ImageStorage.newProcessedFile(
                                                    context,
                                                    ScanFilter.ENHANCE.key,
                                                    timestampMs = pageTimestamp
                                                )
                                                if (ImageStorage.saveJpeg(
                                                        finalFiltered,
                                                        imageFile,
                                                        quality = 95
                                                    )
                                                ) {
                                                    result = Triple(
                                                        imageFile.absolutePath,
                                                        sourceFile.absolutePath,
                                                        ScanFilter.ENHANCE
                                                    )
                                                }
                                            }
                                        } finally {
                                            surfaceResult?.first?.recycle()
                                            surfaceResult?.second?.recycle()
                                            bowResult?.first?.recycle()
                                            bowResult?.second?.recycle()
                                            marginResult?.first?.recycle()
                                            marginResult?.second?.recycle()
                                            deskewResult?.first?.recycle()
                                            deskewResult?.second?.recycle()
                                        }
                                    }
                                }
                            } finally {
                                val fb = filtered
                                val pb = preview
                                if (fb != null && fb !== deskewed && fb !== pb) fb.recycle()
                                if (pb != null && pb !== deskewed) pb.recycle()
                                if (deskewed !== warped) deskewed.recycle()
                                warped.recycle()
                            }
                            result
                        }
                        processing = false
                        if (saved != null) {
                            onDone(saved.first, saved.second, saved.third)
                        } else {
                            Toast.makeText(context, "保存失败，请重试", Toast.LENGTH_LONG).show()
                        }
                    }
                },
                modifier = Modifier.weight(1f),
                enabled = !processing && bitmap != null && corners != null
            ) {
                Text(if (processing) "处理中..." else "确认矫正")
            }
        }
    }
}
