package com.xscan.imaging

import android.graphics.Bitmap
import android.graphics.Matrix
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Point
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 页面文字方向检测与旋转。
 *
 * 方向检测方法（0.5.26 重写）：对拉平后的页面做自适应阈值并去掉长横/长竖线
 * （表格框线、页边框），裁到文字内容外接框；然后分别在 0° 与顺时针 90° 两个
 * 方向上，于 ±8° 内搜索最佳行投影跳变能量，比较两者判定是否需要旋转 90°。
 * 该方法对桌面背景、光照和页面小角度倾斜不敏感。
 */
object PageOrientation {

    private const val ANALYSIS_MAX_DIM = 900

    // ---------- 文字方向（0°/90°）判定参数 ----------
    private const val ORIENT_ANALYSIS_MAX_DIM = 800
    private const val ORIENT_MIN_INK_PIXELS = 300
    private const val ORIENT_MASK_BLOCK = 41
    private const val ORIENT_MASK_C = 10.0
    private const val ORIENT_LINE_MIN_KERNEL = 30.0
    private const val ORIENT_LINE_KERNEL_DIVISOR = 6.0
    private const val ORIENT_MAX_ANGLE = 8.0
    private const val ORIENT_COARSE_STEP = 1.0
    private const val ORIENT_FINE_STEP = 0.2
    private const val ORIENT_FINE_RADIUS = 0.8

    /** 投影曲线平滑窗口（在 900px 分析尺寸下约等于 2-3 个字符高度） */
    private const val PROFILE_SMOOTH_WINDOW = 9

    /**
     * 竖向文字判定阈值：把页面顺时针旋转 90° 后，最佳行投影能量必须至少是
     * 原方向最佳行投影能量的 1.5 倍才判定为需要旋正。
     * 该比较对页面小角度倾斜不敏感（两个方向都在 ±8° 内搜索最佳行投影），
     * 实测竖拍横排页面比值约 0.2–0.6，真正的侧拍页面约 2.5–6.7，
     * 稀疏表格页约 0.6，不再误判。
     */
    private const val VERTICAL_TEXT_MIN_ENERGY_RATIO = 1.5

    // ---------- 小角度倾斜（页面水平）校正参数 ----------
    private const val SKEW_MAX_ANGLE = 6.0
    private const val SKEW_COARSE_STEP = 1.0
    private const val SKEW_FINE_STEP = 0.2
    private const val SKEW_FINE_RADIUS = 0.8
    // 小于 0.5° 的倾斜肉眼几乎不可察觉，跳过旋转避免重采样让文字发虚/失真
    private const val SKEW_MIN_ANGLE = 0.5
    private const val SKEW_MIN_INK_PIXELS = 300

    /**
     * 判断图片中的文字是否需要顺时针旋转 90° 才能横排。
     *
     * 做法：先对页面内容做自适应阈值二值化，去掉长横/长竖线（页边框、表格线），
     * 裁到文字外接框；然后分别对原方向和顺时针 90° 方向，在 ±8° 内搜索
     * 「最佳行投影跳变能量」（对残余倾斜不敏感）。若旋转 90° 后的最佳行投影
     * 能量显著更大（≥1.5 倍），说明当前文字是侧向的，需要顺时针旋转 90°。
     *
     * 与旧版「整图行能量 vs 列能量」相比，本方法不受页面小角度倾斜、桌面背景
     * 与光照干扰，且长线去除核按图像尺寸 1/6 设置，不会误删文字笔画。
     * 注意：0° 与 180° 的倒置仍无法通过投影区分。
     */
    fun isVerticalText(bitmap: Bitmap): Boolean {
        if (bitmap.width <= 0 || bitmap.height <= 0) return false
        val longSide = max(bitmap.width, bitmap.height)
        val scale = if (longSide > ORIENT_ANALYSIS_MAX_DIM) {
            ORIENT_ANALYSIS_MAX_DIM.toDouble() / longSide
        } else {
            1.0
        }
        val scaled = if (scale < 1.0) {
            Bitmap.createScaledBitmap(
                bitmap,
                (bitmap.width * scale).roundToInt().coerceAtLeast(1),
                (bitmap.height * scale).roundToInt().coerceAtLeast(1),
                true
            )
        } else {
            bitmap
        }

        val rgba = Mat()
        val gray = Mat()
        val binary = Mat()
        val hLines = Mat()
        val vLines = Mat()
        val longLines = Mat()
        val text = Mat()
        val rotated90 = Mat()
        var content: Mat? = null
        var hKernel: Mat? = null
        var vKernel: Mat? = null
        try {
            Utils.bitmapToMat(scaled, rgba)
            Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
            val minSide = min(gray.rows(), gray.cols())
            val block = min(
                ORIENT_MASK_BLOCK,
                if (minSide % 2 == 0) minSide - 1 else minSide
            ).coerceAtLeast(3)
            Imgproc.adaptiveThreshold(
                gray, binary, 255.0,
                Imgproc.ADAPTIVE_THRESH_GAUSSIAN_C,
                Imgproc.THRESH_BINARY_INV,
                block,
                ORIENT_MASK_C
            )
            val w = binary.cols()
            val h = binary.rows()
            hKernel = Imgproc.getStructuringElement(
                Imgproc.MORPH_RECT,
                Size(max(ORIENT_LINE_MIN_KERNEL, w / ORIENT_LINE_KERNEL_DIVISOR), 1.0)
            )
            vKernel = Imgproc.getStructuringElement(
                Imgproc.MORPH_RECT,
                Size(1.0, max(ORIENT_LINE_MIN_KERNEL, h / ORIENT_LINE_KERNEL_DIVISOR))
            )
            Imgproc.morphologyEx(binary, hLines, Imgproc.MORPH_OPEN, hKernel)
            Imgproc.morphologyEx(binary, vLines, Imgproc.MORPH_OPEN, vKernel)
            Core.add(hLines, vLines, longLines)
            Core.subtract(binary, longLines, text)

            val data = ByteArray(h * w)
            text.get(0, 0, data)
            var minX = w
            var minY = h
            var maxX = -1
            var maxY = -1
            var inkCount = 0
            for (y in 0 until h) {
                val base = y * w
                for (x in 0 until w) {
                    if (data[base + x].toInt() != 0) {
                        inkCount++
                        if (x < minX) minX = x
                        if (x > maxX) maxX = x
                        if (y < minY) minY = y
                        if (y > maxY) maxY = y
                    }
                }
            }
            if (inkCount < ORIENT_MIN_INK_PIXELS || maxX <= minX || maxY <= minY) {
                return false
            }
            val pad = (max(w, h) * 0.015).toInt()
            val x0 = maxOf(0, minX - pad)
            val y0 = maxOf(0, minY - pad)
            val x1 = minOf(w, maxX + pad + 1)
            val y1 = minOf(h, maxY + pad + 1)
            content = text.submat(y0, y1, x0, x1).clone()

            Core.rotate(content, rotated90, Core.ROTATE_90_CLOCKWISE)
            val energy0 = bestRowProjectionEnergy(content)
            val energy90 = bestRowProjectionEnergy(rotated90)
            return energy0 > 0.0 &&
                energy90 > energy0 * VERTICAL_TEXT_MIN_ENERGY_RATIO
        } catch (e: Exception) {
            return false
        } finally {
            rgba.release()
            gray.release()
            binary.release()
            hLines.release()
            vLines.release()
            longLines.release()
            text.release()
            rotated90.release()
            content?.release()
            hKernel?.release()
            vKernel?.release()
            if (scaled !== bitmap) scaled.recycle()
        }
    }

    /**
     * 在 ±[ORIENT_MAX_ANGLE]° 内搜索使行投影跳变能量最大的角度，
     * 返回该最大能量（用于 0°/90° 方向比较，对残余倾斜不敏感）。
     */
    private fun bestRowProjectionEnergy(content: Mat): Double {
        val cw = content.cols()
        val ch = content.rows()
        if (cw < 2 || ch < 2) return 0.0

        fun evaluate(angle: Double): Double {
            val rot = Mat()
            val rowSum = Mat()
            val matrix = Imgproc.getRotationMatrix2D(
                Point(cw / 2.0, ch / 2.0), angle, 1.0
            )
            try {
                Imgproc.warpAffine(
                    content, rot, matrix, Size(cw.toDouble(), ch.toDouble()),
                    Imgproc.INTER_NEAREST, Core.BORDER_CONSTANT, Scalar(0.0)
                )
                Core.reduce(rot, rowSum, 1, Core.REDUCE_SUM, CvType.CV_64F)
                val sums = DoubleArray(ch)
                rowSum.get(0, 0, sums)
                return energy(smooth(sums, PROFILE_SMOOTH_WINDOW))
            } finally {
                matrix.release()
                rot.release()
                rowSum.release()
            }
        }

        var bestScore = -1.0
        var bestAngle = 0.0
        var a = -ORIENT_MAX_ANGLE
        while (a <= ORIENT_MAX_ANGLE + 1e-6) {
            val s = evaluate(a)
            if (s > bestScore) {
                bestScore = s
                bestAngle = a
            }
            a += ORIENT_COARSE_STEP
        }
        val center = bestAngle
        var b = center - ORIENT_FINE_RADIUS
        while (b <= center + ORIENT_FINE_RADIUS + 1e-6) {
            val s = evaluate(b)
            if (s > bestScore) {
                bestScore = s
                bestAngle = b
            }
            b += ORIENT_FINE_STEP
        }
        return bestScore
    }

    /** 投影曲线滑动平均平滑（边界取有效值平均） */
    private fun smooth(values: DoubleArray, window: Int): DoubleArray {
        val radius = window / 2
        return DoubleArray(values.size) { i ->
            var sum = 0.0
            var count = 0
            val from = maxOf(0, i - radius)
            val to = minOf(values.size - 1, i + radius)
            for (j in from..to) {
                sum += values[j]
                count++
            }
            if (count > 0) sum / count else 0.0
        }
    }

    /** 相邻投影值差分的平方和（衡量投影的跳变强度） */
    private fun energy(values: DoubleArray): Double {
        var e = 0.0
        for (i in 1 until values.size) {
            val d = values[i] - values[i - 1]
            e += d * d
        }
        return e
    }

    /**
     * 估算页面残余倾斜，返回让文字行恢复水平需要施加的旋转角度
     * （OpenCV 约定：正值为逆时针，单位度）。
     *
     * 做法：先按短边/40 的高斯估计背景光照并相除（与增强滤镜一致，抑制强反光与
     * 阴影对二值化的干扰），再做 Otsu 二值化并裁到内容外接框；随后按候选角度旋转
     * （±6° 粗搜 + 0.2° 细搜），计算行投影平滑后的跳变能量
     * （文字行 + 行间距），能量最大即文字行最水平。无法可靠判断（内容太少）时返回 0。
     */
    fun detectSkewAngle(bitmap: Bitmap): Double {
        if (bitmap.width <= 0 || bitmap.height <= 0) return 0.0
        val longSide = max(bitmap.width, bitmap.height)
        val scale = if (longSide > ANALYSIS_MAX_DIM) {
            ANALYSIS_MAX_DIM.toDouble() / longSide
        } else {
            1.0
        }
        val scaled = if (scale < 1.0) {
            Bitmap.createScaledBitmap(
                bitmap,
                (bitmap.width * scale).roundToInt().coerceAtLeast(1),
                (bitmap.height * scale).roundToInt().coerceAtLeast(1),
                true
            )
        } else {
            bitmap
        }
        val rgba = Mat()
        val gray = Mat()
        val binary = Mat()
        var cropped: Mat? = null
        try {
            Utils.bitmapToMat(scaled, rgba)
            Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
            // 先做与增强一致的大尺度光照归一化，再去 Otsu 二值化。
            // 原始矫正图常有强反光/阴影，直接 Otsu 会让纸张亮暗边界主导二值图，
            // 导致倾斜检测被带偏（实测同一页：直接 Otsu 得到 -1.0°，归一化后得到 +2.0°）。
            val bg = Mat()
            val normalized = Mat()
            try {
                val sigma = max(gray.rows(), gray.cols()) / 40.0
                Imgproc.GaussianBlur(gray, bg, Size(0.0, 0.0), sigma)
                Core.add(bg, Scalar(1.0), bg)
                Core.divide(gray, bg, normalized, 255.0)
                Imgproc.threshold(
                    normalized, binary, 0.0, 255.0,
                    Imgproc.THRESH_BINARY_INV + Imgproc.THRESH_OTSU
                )
            } finally {
                bg.release()
                normalized.release()
            }
            val w = binary.cols()
            val h = binary.rows()
            if (w < 20 || h < 20) return 0.0
            val data = ByteArray(w * h)
            binary.get(0, 0, data)
            var minX = w
            var minY = h
            var maxX = -1
            var maxY = -1
            var inkCount = 0
            for (y in 0 until h) {
                val base = y * w
                for (x in 0 until w) {
                    if (data[base + x].toInt() != 0) {
                        inkCount++
                        if (x < minX) minX = x
                        if (x > maxX) maxX = x
                        if (y < minY) minY = y
                        if (y > maxY) maxY = y
                    }
                }
            }
            if (inkCount < SKEW_MIN_INK_PIXELS || maxX <= minX || maxY <= minY) return 0.0

            // 裁到文字内容区域（留 2% 边距），去掉空白页边对投影变化的干扰
            val pad = (max(w, h) * 0.02).toInt()
            val x0 = maxOf(0, minX - pad)
            val y0 = maxOf(0, minY - pad)
            val x1 = minOf(w, maxX + pad + 1)
            val y1 = minOf(h, maxY + pad + 1)
            val content = binary.submat(y0, y1, x0, x1).clone()
            cropped = content

            fun evaluate(angle: Double): Double {
                val cw = content.cols()
                val ch = content.rows()
                val rot = Mat()
                val rowSum = Mat()
                val m = Imgproc.getRotationMatrix2D(
                    Point(cw / 2.0, ch / 2.0), angle, 1.0
                )
                try {
                    Imgproc.warpAffine(
                        content, rot, m, Size(cw.toDouble(), ch.toDouble()),
                        Imgproc.INTER_NEAREST, Core.BORDER_CONSTANT, Scalar(0.0)
                    )
                    Core.reduce(rot, rowSum, 1, Core.REDUCE_SUM, CvType.CV_64F)
                    val sums = DoubleArray(ch)
                    rowSum.get(0, 0, sums)
                    return energy(smooth(sums, PROFILE_SMOOTH_WINDOW))
                } finally {
                    m.release()
                    rot.release()
                    rowSum.release()
                }
            }

            var bestScore = -1.0
            var bestAngle = 0.0
            // 粗搜 ±6°，步长 1°
            var a = -SKEW_MAX_ANGLE
            while (a <= SKEW_MAX_ANGLE + 1e-6) {
                val s = evaluate(a)
                if (s > bestScore) {
                    bestScore = s
                    bestAngle = a
                }
                a += SKEW_COARSE_STEP
            }
            // 细搜 0.2°
            val center = bestAngle
            var b = center - SKEW_FINE_RADIUS
            while (b <= center + SKEW_FINE_RADIUS + 1e-6) {
                val s = evaluate(b)
                if (s > bestScore) {
                    bestScore = s
                    bestAngle = b
                }
                b += SKEW_FINE_STEP
            }
            return if (abs(bestAngle) < SKEW_MIN_ANGLE) 0.0 else bestAngle
        } catch (e: Exception) {
            return 0.0
        } finally {
            rgba.release()
            gray.release()
            binary.release()
            cropped?.release()
            if (scaled !== bitmap) scaled.recycle()
        }
    }

    /**
     * 页面小角度水平校正：自动检测残余倾斜并旋转拉直（保留原尺寸，四周补白）。
     * 倾斜小于 0.2° 时直接返回原对象；否则返回新 Bitmap，调用方负责回收原图。
     */
    fun deskew(bitmap: Bitmap): Bitmap {
        return deskew(bitmap, detectSkewAngle(bitmap))
    }

    /**
     * 用指定角度对页面做小角度水平校正。源图与增强图必须使用同一个角度
     * （增强图检测、两张图共用），否则两者的几何位置会不一致。
     */
    fun deskew(bitmap: Bitmap, angle: Double): Bitmap {
        if (abs(angle) < SKEW_MIN_ANGLE) return bitmap
        val src = Mat()
        val dst = Mat()
        var matrix: Mat? = null
        try {
            Utils.bitmapToMat(bitmap, src)
            matrix = Imgproc.getRotationMatrix2D(
                Point(src.cols() / 2.0, src.rows() / 2.0), angle, 1.0
            )
            val border = if (src.channels() == 4) {
                Scalar(255.0, 255.0, 255.0, 255.0)
            } else {
                Scalar(255.0)
            }
            Imgproc.warpAffine(
                src, dst, matrix, src.size(),
                Imgproc.INTER_CUBIC, Core.BORDER_CONSTANT, border
            )
            val out = Bitmap.createBitmap(dst.cols(), dst.rows(), Bitmap.Config.ARGB_8888)
            Utils.matToBitmap(dst, out)
            return out
        } finally {
            matrix?.release()
            src.release()
            dst.release()
        }
    }

    /**
     * 顺时针旋转 Bitmap 的副本（0/90/180/270 度）。
     * 角度为 0 时直接返回原对象；不回收传入的 bitmap，由调用方负责。
     */
    fun rotateCopy(bitmap: Bitmap, degrees: Int): Bitmap {
        val d = ((degrees % 360) + 360) % 360
        if (d == 0) return bitmap
        val matrix = Matrix().apply { postRotate(d.toFloat()) }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }
}
