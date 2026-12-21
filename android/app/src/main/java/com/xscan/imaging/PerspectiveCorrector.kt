package com.xscan.imaging

import android.graphics.Bitmap
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * 透视矫正：把斜拍的文档四边形"拉平"成正面矩形。
 *
 * 输出宽高比不再直接取图像中对边的长度（斜拍会明显偏宽），
 * 而是假设相机主摄焦距 f = 0.7 * max(宽, 高)（约 24mm 等效），
 * 由四角几何 + 相机内参反推纸张真实宽高比，得到接近 A4 的平整页面。
 */
object PerspectiveCorrector {

    /** 相机主摄焦距假设：f = ASSUMED_FOCAL_RATIO * max(图像宽, 高) */
    private const val ASSUMED_FOCAL_RATIO = 0.7
    private const val MIN_DOC_ASPECT = 0.2
    private const val MAX_DOC_ASPECT = 5.0

    // 常见纸张竖版宽高比：A4/A5/B5(1:√2)、Letter、Legal
    private val STANDARD_PORTRAIT_ASPECTS = doubleArrayOf(
        1.0 / sqrt(2.0),
        0.7727,
        0.6071
    )

    // 焦距假设估算值在标准纸张比例 5% 以内时吸附到标准比例，
    // 避免斜拍透视估算把 A4 纸张拉宽 3-4%（参考样张约 0.706，Xscan 原为 0.733）
    private const val ASPECT_SNAP_TOLERANCE = 0.05

    /**
     * @param corners 角点顺序 [左上, 右上, 右下, 左下]（图像坐标系）
     * @return 矫正后的 Bitmap（输出宽高比按相机几何估算，输出尺寸取较大的垂直边为高）
     */
    fun warp(bitmap: Bitmap, corners: List<Point>): Bitmap {
        require(corners.size == 4) { "需要 4 个角点" }

        val src = Mat()
        Utils.bitmapToMat(bitmap, src)
        try {
            val (tl, tr, br, bl) = corners
            val outH = max(dist(bl, tl), dist(br, tr)).toInt().coerceAtLeast(10)
            val aspect = estimateAspect(corners, bitmap.width, bitmap.height)
            val outW = if (aspect != null) {
                (outH * aspect).roundToInt().coerceAtLeast(10)
            } else {
                // 估算失败时退回：对边最大长度
                max(dist(tl, tr), dist(bl, br)).toInt().coerceAtLeast(10)
            }

            val srcPts = MatOfPoint2f(*corners.toTypedArray())
            val dstPts = MatOfPoint2f(
                Point(0.0, 0.0),
                Point(outW - 1.0, 0.0),
                Point(outW - 1.0, outH - 1.0),
                Point(0.0, outH - 1.0)
            )
            val transform = Imgproc.getPerspectiveTransform(srcPts, dstPts)
            val result = Mat()
            try {
                // BORDER_REPLICATE：角点正好落在原图边界（导入图片整图兜底裁剪）时，
                // 最右列/最下行采样到边界外会补黑边，复制边缘像素即可避免右边、下边的 1px 黑框线
                Imgproc.warpPerspective(
                    src,
                    result,
                    transform,
                    Size(outW.toDouble(), outH.toDouble()),
                    Imgproc.INTER_CUBIC,
                    Core.BORDER_REPLICATE,
                    Scalar(0.0)
                )
                val out = Bitmap.createBitmap(result.cols(), result.rows(), Bitmap.Config.ARGB_8888)
                Utils.matToBitmap(result, out)
                return out
            } finally {
                transform.release()
                result.release()
                srcPts.release()
                dstPts.release()
            }
        } finally {
            src.release()
        }
    }

    /**
     * 由纸张四角 + 相机内参假设估算纸张真实宽高比（宽/高）。
     * 单位正方形 -> 四角得到单应矩阵 H；K^-1 H 的前两列范数之比即真实宽高比。
     * 假设主点在图像中心、无倾斜（零 skew）。估算失败返回 null。
     */
    private fun estimateAspect(corners: List<Point>, imgW: Int, imgH: Int): Double? {
        val srcPts = MatOfPoint2f(
            Point(0.0, 0.0),
            Point(1.0, 0.0),
            Point(1.0, 1.0),
            Point(0.0, 1.0)
        )
        val dstPts = MatOfPoint2f(*corners.toTypedArray())
        val homography = Imgproc.getPerspectiveTransform(srcPts, dstPts)
        try {
            val h = DoubleArray(9)
            homography.get(0, 0, h)
            val f = ASSUMED_FOCAL_RATIO * max(imgW, imgH)
            if (f <= 1e-6) return null
            val cx = imgW / 2.0
            val cy = imgH / 2.0

            // K = [[f,0,cx],[0,f,cy],[0,0,1]]，K^-1 * H 的前两列
            val c1x = (h[0] - cx * h[6]) / f
            val c1y = (h[3] - cy * h[6]) / f
            val c1z = h[6]
            val c2x = (h[1] - cx * h[7]) / f
            val c2y = (h[4] - cy * h[7]) / f
            val c2z = h[7]
            val n1 = sqrt(c1x * c1x + c1y * c1y + c1z * c1z)
            val n2 = sqrt(c2x * c2x + c2y * c2y + c2z * c2z)
            if (n1 < 1e-9 || n2 < 1e-9) return null
            val aspect = n1 / n2
            return if (aspect in MIN_DOC_ASPECT..MAX_DOC_ASPECT) {
                snapToStandardAspect(aspect)
            } else {
                null
            }
        } finally {
            homography.release()
            srcPts.release()
            dstPts.release()
        }
    }

    /** 估算宽高比接近常见纸张比例时吸附到标准比例（A4/Letter/Legal），横版保持横版 */
    private fun snapToStandardAspect(aspect: Double): Double {
        val landscape = aspect > 1.0
        val portrait = if (landscape) 1.0 / aspect else aspect
        var best = portrait
        var bestDiff = ASPECT_SNAP_TOLERANCE
        for (candidate in STANDARD_PORTRAIT_ASPECTS) {
            val diff = abs(portrait - candidate) / candidate
            if (diff <= bestDiff) {
                bestDiff = diff
                best = candidate
            }
        }
        return if (landscape) 1.0 / best else best
    }

    private fun dist(a: Point, b: Point): Double = hypot(a.x - b.x, a.y - b.y)
}
