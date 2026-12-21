package com.xscan.imaging

import android.graphics.Bitmap
import android.util.Log
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Rect
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 页面顶部曲面/凹面校正（非平面 dewarp）。
 *
 * 平面透视变换只能把四个角拉平；纸张顶部卷曲时，页面上方的文字行仍会呈弧形，
 * 视觉上像“顶部凹进去”。本类在增强后的页面上检测最上方两条文字行的中心线，
 * 分别拟合二次曲线，用两行的弧高比估计弯曲随 y 的衰减位置，然后对整页做
 * 非均匀纵向重映射，把上方文字行拉直。源图（未加滤镜）与增强图使用同一映射。
 *
 * 检测失败、弧度过小或内存不足时返回 null，调用方保持原图，不影响保存。
 */
object PageBowDewarper {

    private const val ANALYSIS_WIDTH = 1000
    private const val MASK_THRESHOLD = 169.0
    private const val STRIP_WIDTH = 50
    private const val STRIP_STEP = 25
    private const val TOP_REGION_RATIO = 0.28
    private const val PEAK_MIN_DISTANCE = 28
    private const val PEAK_MIN_HEIGHT = 1.5f
    private const val SMOOTH_RADIUS = 10
    private const val SMOOTH_SIGMA = 4.0
    private const val MIN_FIT_POINTS = 5
    private const val MIN_ARC_AMPLITUDE = 2.0
    private const val MAX_FIT_ROUNDS = 5
    private const val MAX_WEIGHT = 1.2
    private const val DEWARP_ITERATIONS = 3
    private const val TOP_LINE_MIN_COVERAGE = 0.60f
    private const val SECOND_LINE_MIN_COVERAGE = 0.55f
    private const val COVERAGE_RADIUS = 8
    private const val TAG = "PageBowDewarper"

    private data class Sample(val x: Double, val y: Double)

    private data class Quad(
        val center: Double,
        val scale: Double,
        val c0: Double,
        val c1: Double,
        val c2: Double
    ) {
        fun eval(x: Double): Double {
            val t = (x - center) / scale
            return c0 + c1 * t + c2 * t * t
        }
    }

    private data class CurveStats(val mean: Double, val amplitude: Double)

    private data class BowModel(
        val topCurve: Quad,
        val topMean: Double,
        val yZero: Double
    )

    /**
     * 对同一页面的增强图和源图应用相同的顶部曲面校正。
     * 返回 Pair(校正后的源图, 校正后的增强图)；未检测到明显弯曲时返回 null。
     */
    fun dewarpPair(enhanced: Bitmap, source: Bitmap): Pair<Bitmap, Bitmap>? {
        if (enhanced.width < 100 || enhanced.height < 100) return null
        var sourceOut: Bitmap? = null
        var enhancedOut: Bitmap? = null
        return try {
            val model = detectModel(enhanced) ?: return null
            enhancedOut = warp(enhanced, model) ?: return null
            sourceOut = warp(source, model)
            if (sourceOut == null) {
                enhancedOut.recycle()
                return null
            }
            Pair(sourceOut, enhancedOut)
        } catch (e: Throwable) {
            sourceOut?.recycle()
            enhancedOut?.recycle()
            null
        }
    }

    /** 在增强图上检测顶部两条文字行并建立纵向曲面模型 */
    private fun detectModel(enhanced: Bitmap): BowModel? {
        val rgba = Mat()
        val gray = Mat()
        val small = Mat()
        val mask = Mat()
        val maskF = Mat()
        val rowSums = Mat()
        try {
            Utils.bitmapToMat(enhanced, rgba)
            Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
            val sw = ANALYSIS_WIDTH
            val sh = max(1, (gray.rows().toDouble() * sw / gray.cols()).roundToInt())
            Imgproc.resize(
                gray, small, Size(sw.toDouble(), sh.toDouble()),
                0.0, 0.0, Imgproc.INTER_AREA
            )
            Imgproc.threshold(
                small, mask, MASK_THRESHOLD, 255.0, Imgproc.THRESH_BINARY_INV
            )
            val maskBytes = ByteArray(sw * sh)
            mask.get(0, 0, maskBytes)
            mask.convertTo(maskF, CvType.CV_32F, 1.0 / 255.0)

            val topPoints = ArrayList<Sample>()
            val secondPoints = ArrayList<Sample>()
            val startX = (sw * 0.10).roundToInt()
            val endX = (sw * 0.90).roundToInt()
            val topLimit = (sh * TOP_REGION_RATIO).roundToInt()
            val profile = FloatArray(sh)

            var x0 = startX
            while (x0 + STRIP_WIDTH <= endX) {
                val roi = Mat(maskF, Rect(x0, 0, STRIP_WIDTH, sh))
                try {
                    Core.reduce(roi, rowSums, 1, Core.REDUCE_SUM, CvType.CV_32F)
                    rowSums.get(0, 0, profile)
                } finally {
                    roi.release()
                }
                val peaks = findPeaks(
                    smoothProfile(profile, SMOOTH_RADIUS, SMOOTH_SIGMA),
                    PEAK_MIN_DISTANCE,
                    PEAK_MIN_HEIGHT
                ).filter { it < topLimit }
                if (peaks.isNotEmpty()) {
                    topPoints.add(Sample((x0 + STRIP_WIDTH / 2).toDouble(), peaks[0].toDouble()))
                }
                if (peaks.size >= 2) {
                    secondPoints.add(
                        Sample((x0 + STRIP_WIDTH / 2).toDouble(), peaks[1].toDouble())
                    )
                }
                x0 += STRIP_STEP
            }

            val topFit = robustFit(topPoints) ?: return null
            if (topFit.second.size < MIN_FIT_POINTS) return null
            val topXMin = topFit.second.minOf { it.x }
            val topXMax = topFit.second.maxOf { it.x }
            if (topXMax - topXMin < sw * 0.20) return null
            val topStats = curveStats(topFit.first, topXMin, topXMax)
            val topCoverage = inkCoverage(
                topFit.first, topXMin, topXMax, maskBytes, sw, sh
            )
            Log.d(
                TAG,
                "top inliers=${topFit.second.size} span=${(topXMax - topXMin).roundToInt()} " +
                    "amp=${"%.1f".format(topStats.amplitude)} coverage=${"%.2f".format(topCoverage)}"
            )
            if (topStats.amplitude < MIN_ARC_AMPLITUDE) return null
            // 顶部“每列最高峰”在居中短标题页上会跳到正文不同行，拟合出假弧线。
            // 真正的同一行文字沿拟合曲线应有连续的墨迹覆盖；不满足则放弃校正。
            if (topCoverage < TOP_LINE_MIN_COVERAGE) return null

            var secondMean = topStats.mean + sh * 0.04
            var w2 = 0.75
            val secondFit = robustFit(secondPoints)
            if (secondFit != null && secondFit.second.size >= MIN_FIT_POINTS) {
                val secondStats = curveStats(secondFit.first, topXMin, topXMax)
                val secondCoverage = inkCoverage(
                    secondFit.first, topXMin, topXMax, maskBytes, sw, sh
                )
                Log.d(
                    TAG,
                    "second inliers=${secondFit.second.size} " +
                        "amp=${"%.1f".format(secondStats.amplitude)} " +
                        "coverage=${"%.2f".format(secondCoverage)}"
                )
                val separation = secondStats.mean - topStats.mean
                if (separation > sh * 0.01 &&
                    secondStats.amplitude <= topStats.amplitude * 1.25 &&
                    secondCoverage >= SECOND_LINE_MIN_COVERAGE
                ) {
                    secondMean = secondStats.mean
                    w2 = (secondStats.amplitude / topStats.amplitude)
                        .coerceIn(0.05, 0.95)
                }
            }
            var yZero = (secondMean - w2 * topStats.mean) / (1.0 - w2)
            val minYZero = secondMean + sh * 0.02
            val maxYZero = sh * 1.6
            if (!yZero.isFinite()) yZero = maxYZero
            yZero = yZero.coerceIn(minYZero, maxYZero)
            return BowModel(topFit.first, topStats.mean, yZero)
        } finally {
            rgba.release()
            gray.release()
            small.release()
            mask.release()
            maskF.release()
            rowSums.release()
        }
    }

    /**
     * 检查拟合曲线附近是否存在连续的墨迹：对每个 x 取曲线 y，向上/下各 COVERAGE_RADIUS
     * 像素、左右各 1 像素内是否出现文字像素，返回有墨迹的列占比。
     */
    private fun inkCoverage(
        fit: Quad,
        xMin: Double,
        xMax: Double,
        mask: ByteArray,
        w: Int,
        h: Int
    ): Float {
        val x0 = ceil(xMin).toInt().coerceIn(0, w - 1)
        val x1 = floor(xMax).toInt().coerceIn(x0, w - 1)
        if (x1 - x0 < 10) return 0f
        var covered = 0
        var total = 0
        for (x in x0..x1) {
            val y = fit.eval(x.toDouble()).roundToInt()
            val y0 = max(0, y - COVERAGE_RADIUS)
            val y1 = min(h - 1, y + COVERAGE_RADIUS)
            var found = false
            for (yy in y0..y1) {
                val row = yy * w
                for (xx in max(0, x - 1)..min(w - 1, x + 1)) {
                    if (mask[row + xx].toInt() != 0) {
                        found = true
                        break
                    }
                }
                if (found) break
            }
            if (found) covered++
            total++
        }
        return if (total == 0) 0f else covered.toFloat() / total
    }

    /** 一维高斯平滑，零填充，等价于 numpy.convolve(kernel, profile, 'same') */
    private fun smoothProfile(profile: FloatArray, radius: Int, sigma: Double): FloatArray {
        val kernel = FloatArray(radius * 2 + 1)
        var sum = 0.0
        for (i in kernel.indices) {
            val d = (i - radius) / sigma
            val v = exp(-0.5 * d * d)
            kernel[i] = v.toFloat()
            sum += v
        }
        for (i in kernel.indices) kernel[i] = (kernel[i] / sum).toFloat()
        val out = FloatArray(profile.size)
        for (i in profile.indices) {
            var acc = 0.0
            for (k in kernel.indices) {
                val j = i + k - radius
                if (j >= 0 && j < profile.size) acc += profile[j] * kernel[k]
            }
            out[i] = acc.toFloat()
        }
        return out
    }

    /** 局部极大值 + 按高度排序的非极大值抑制（等价于简单的 find_peaks(distance, height)） */
    private fun findPeaks(profile: FloatArray, minDistance: Int, minHeight: Float): List<Int> {
        val candidates = ArrayList<Int>()
        for (i in 1 until profile.size - 1) {
            if (profile[i] >= profile[i - 1] &&
                profile[i] >= profile[i + 1] &&
                profile[i] >= minHeight
            ) {
                candidates.add(i)
            }
        }
        candidates.sortWith(compareByDescending<Int> { profile[it] }.thenBy { it })
        val chosen = ArrayList<Int>()
        for (i in candidates) {
            if (chosen.none { abs(it - i) < minDistance }) chosen.add(i)
        }
        chosen.sort()
        return chosen
    }

    /** 最小二乘二次拟合、迭代剔除离群点，返回拟合曲线和内点 */
    private fun robustFit(samples: List<Sample>): Pair<Quad, List<Sample>>? {
        if (samples.size < MIN_FIT_POINTS) return null
        val keep = BooleanArray(samples.size) { true }
        var quad: Quad? = null
        for (round in 0 until MAX_FIT_ROUNDS) {
            val active = samples.filterIndexed { i, _ -> keep[i] }
            if (active.size < MIN_FIT_POINTS) return null
            val q = fitQuadratic(active) ?: return null
            quad = q
            val residuals = DoubleArray(samples.size) {
                samples[it].y - q.eval(samples[it].x)
            }
            val activeResiduals = residuals.filterIndexed { i, _ -> keep[i] }
            val median = median(activeResiduals)
            val mad = median(activeResiduals.map { abs(it - median) })
            val threshold = max(4.0, 2.5 * 1.4826 * mad)
            val newKeep = BooleanArray(samples.size) {
                abs(residuals[it] - median) < threshold
            }
            if (newKeep.count { it } < MIN_FIT_POINTS) return null
            if (newKeep.contentEquals(keep)) {
                System.arraycopy(newKeep, 0, keep, 0, keep.size)
                break
            }
            System.arraycopy(newKeep, 0, keep, 0, keep.size)
        }
        val q = quad ?: return null
        val inliers = samples.filterIndexed { i, _ -> keep[i] }
        if (inliers.size < MIN_FIT_POINTS) return null
        return Pair(q, inliers)
    }

    private fun fitQuadratic(samples: List<Sample>): Quad? {
        if (samples.size < 3) return null
        var minX = samples[0].x
        var maxX = samples[0].x
        var sumX = 0.0
        for (s in samples) {
            minX = minOf(minX, s.x)
            maxX = maxOf(maxX, s.x)
            sumX += s.x
        }
        val center = sumX / samples.size
        val scale = max(1.0, (maxX - minX) * 0.5)
        var n = 0.0
        var st = 0.0
        var st2 = 0.0
        var st3 = 0.0
        var st4 = 0.0
        var sy = 0.0
        var sty = 0.0
        var st2y = 0.0
        for (s in samples) {
            val t = (s.x - center) / scale
            val t2 = t * t
            n += 1.0
            st += t
            st2 += t2
            st3 += t2 * t
            st4 += t2 * t2
            sy += s.y
            sty += t * s.y
            st2y += t2 * s.y
        }
        val m = arrayOf(
            doubleArrayOf(n, st, st2),
            doubleArrayOf(st, st2, st3),
            doubleArrayOf(st2, st3, st4)
        )
        val b = doubleArrayOf(sy, sty, st2y)
        val sol = solve3x3(m, b) ?: return null
        return Quad(center, scale, sol[0], sol[1], sol[2])
    }

    private fun solve3x3(a: Array<DoubleArray>, b: DoubleArray): DoubleArray? {
        val m = Array(3) { DoubleArray(4) }
        for (i in 0..2) {
            for (j in 0..2) m[i][j] = a[i][j]
            m[i][3] = b[i]
        }
        for (col in 0..2) {
            var pivot = col
            for (row in col + 1..2) {
                if (abs(m[row][col]) > abs(m[pivot][col])) pivot = row
            }
            if (abs(m[pivot][col]) < 1e-12) return null
            if (pivot != col) {
                val tmp = m[pivot]
                m[pivot] = m[col]
                m[col] = tmp
            }
            val diag = m[col][col]
            for (j in col..3) m[col][j] /= diag
            for (row in 0..2) {
                if (row == col) continue
                val factor = m[row][col]
                if (factor != 0.0) {
                    for (j in col..3) m[row][j] -= factor * m[col][j]
                }
            }
        }
        return doubleArrayOf(m[0][3], m[1][3], m[2][3])
    }

    private fun curveStats(quad: Quad, xMin: Double, xMax: Double): CurveStats {
        val steps = 200
        var sum = 0.0
        var minV = Double.MAX_VALUE
        var maxV = -Double.MAX_VALUE
        for (i in 0..steps) {
            val x = xMin + (xMax - xMin) * i / steps
            val y = quad.eval(x)
            sum += y
            if (y < minV) minV = y
            if (y > maxV) maxV = y
        }
        return CurveStats(sum / (steps + 1), maxV - minV)
    }

    private fun median(values: List<Double>): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 0) {
            (sorted[mid - 1] + sorted[mid]) * 0.5
        } else {
            sorted[mid]
        }
    }

    /** 生成非均匀纵向映射并应用到一张位图上 */
    private fun warp(bitmap: Bitmap, model: BowModel): Bitmap? {
        var mapX: Mat? = null
        var mapY: Mat? = null
        val src = Mat()
        val dst = Mat()
        try {
            val w = bitmap.width
            val h = bitmap.height
            val scale = ANALYSIS_WIDTH.toDouble() / w
            mapX = Mat(h, w, CvType.CV_32FC1)
            mapY = Mat(h, w, CvType.CV_32FC1)
            val xRow = FloatArray(w) { it.toFloat() }
            val arcs = FloatArray(w)
            for (x in 0 until w) {
                arcs[x] = (model.topCurve.eval(x * scale) - model.topMean).toFloat()
            }
            val denominator = model.yZero - model.topMean
            if (abs(denominator) < 1e-6) return null
            val yRow = FloatArray(w)
            for (y in 0 until h) {
                mapX.put(y, 0, xRow)
                val yOutSmall = y * scale
                for (x in 0 until w) {
                    var ySrcSmall = yOutSmall
                    repeat(DEWARP_ITERATIONS) {
                        val weight = ((model.yZero - ySrcSmall) / denominator)
                            .coerceIn(0.0, MAX_WEIGHT)
                        ySrcSmall = yOutSmall + arcs[x] * weight
                    }
                    yRow[x] = (ySrcSmall / scale).toFloat().coerceIn(0f, (h - 1).toFloat())
                }
                mapY.put(y, 0, yRow)
            }
            Utils.bitmapToMat(bitmap, src)
            val border = if (src.channels() == 4) {
                Scalar(255.0, 255.0, 255.0, 255.0)
            } else {
                Scalar(255.0, 255.0, 255.0)
            }
            Imgproc.remap(
                src, dst, mapX, mapY, Imgproc.INTER_CUBIC,
                Core.BORDER_CONSTANT, border
            )
            val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            Utils.matToBitmap(dst, out)
            return out
        } catch (e: Throwable) {
            return null
        } finally {
            mapX?.release()
            mapY?.release()
            src.release()
            dst.release()
        }
    }
}
