package com.xscan.imaging

import android.graphics.Bitmap
import android.graphics.PointF
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfDouble
import org.opencv.imgproc.Imgproc
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 相机实时取景分析：
 * - 把一帧预览缩到适合实时处理的分辨率（最长边 640）
 * - 复用 [DocumentDetector] 的多档边缘检测/四边形评分查找纸张四角（不内缩）
 * - 输出归一化四角（0..1）以及覆盖面积、清晰度、亮度，供叠加层和自动拍摄判定使用
 *
 * 预览取的是 PreviewView 当前显示位图，因此角点天然落在与叠加层相同的视口坐标系中。
 */
object LiveDocumentDetector {

    private const val MAX_ANALYSIS_DIM = 640

    data class Result(
        /** 归一化纸张四角，顺序 [左上, 右上, 右下, 左下]；未检测到时为 null */
        val corners: List<PointF>?,
        /** 纸张四边形占整个预览画面的面积比例 */
        val coverage: Float,
        /** 清晰度（灰度 Laplacian 方差；数值越大越清晰） */
        val blurScore: Float,
        /** 全画面平均亮度（0..255） */
        val brightness: Float
    )

    fun analyze(frame: Bitmap): Result {
        val frameW = frame.width
        val frameH = frame.height
        if (frameW <= 0 || frameH <= 0) {
            return Result(null, 0f, 0f, 0f)
        }
        val scale = min(
            1.0,
            MAX_ANALYSIS_DIM.toDouble() / max(frameW, frameH).toDouble()
        )
        val small = if (scale < 1.0) {
            Bitmap.createScaledBitmap(
                frame,
                max(1, (frameW * scale).roundToInt()),
                max(1, (frameH * scale).roundToInt()),
                true
            )
        } else {
            frame
        }
        try {
            val rawCorners = DocumentDetector.detectPreview(small)
            val corners = rawCorners?.map {
                PointF(
                    (it.x / small.width).toFloat().coerceIn(0f, 1f),
                    (it.y / small.height).toFloat().coerceIn(0f, 1f)
                )
            }?.takeIf { it.size == 4 }
            val coverage = if (corners != null) polygonArea(corners) else 0f

            val metrics = measureQuality(small)
            return Result(
                corners = corners,
                coverage = coverage,
                blurScore = metrics.first,
                brightness = metrics.second
            )
        } finally {
            if (small !== frame) small.recycle()
        }
    }

    private fun measureQuality(bitmap: Bitmap): Pair<Float, Float> {
        val rgba = Mat()
        val gray = Mat()
        val laplacian = Mat()
        val mean = MatOfDouble()
        val std = MatOfDouble()
        try {
            Utils.bitmapToMat(bitmap, rgba)
            Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
            val brightness = Core.mean(gray).`val`[0].toFloat()
            Imgproc.Laplacian(gray, laplacian, CvType.CV_64F)
            Core.meanStdDev(laplacian, mean, std)
            val stdValue = std.toArray()[0]
            val blur = (stdValue * stdValue).toFloat()
            return Pair(blur, brightness)
        } catch (e: Throwable) {
            return Pair(0f, 0f)
        } finally {
            rgba.release()
            gray.release()
            laplacian.release()
            mean.release()
            std.release()
        }
    }

    private fun polygonArea(points: List<PointF>): Float {
        if (points.size != 4) return 0f
        var sum = 0.0
        for (i in points.indices) {
            val a = points[i]
            val b = points[(i + 1) % points.size]
            sum += a.x.toDouble() * b.y - b.x.toDouble() * a.y
        }
        return (kotlin.math.abs(sum) * 0.5).toFloat()
    }

    /** 两个归一化四边形的最大角点位移（画面归一化单位） */
    fun maxCornerDistance(a: List<PointF>, b: List<PointF>): Float {
        if (a.size != b.size) return Float.MAX_VALUE
        var worst = 0f
        for (i in a.indices) {
            val dx = (a[i].x - b[i].x).toDouble()
            val dy = (a[i].y - b[i].y).toDouble()
            worst = max(worst, hypot(dx, dy).toFloat())
        }
        return worst
    }
}
