package com.xscan.imaging

import android.graphics.Bitmap
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 左右页边距拉直（横向非均匀重映射）。
 *
 * 顶部拉平后，纸张的横向弯曲/扭转仍会让左右页边距随高度漂移：
 * 上方文字与下方正文的左、右基准边不在同一条竖线上。本类在增强页上按行投影
 * 切分文字行，提取每一行左右端点；只用“全宽行”作为基准边采样（缩进行和短行
 * 不会污染基准边），按高度分箱取包络并鲁棒拟合左右两条二次曲线。最后按行做
 * 横向重映射，把左右基准边拉直到标准扫描边距，缩进行保留缩进。
 *
 * 检测失败或曲线异常时返回 null，页面保持原样。
 */
object PageMarginDewarper {

    private const val ANALYSIS_WIDTH = 1000
    private const val MASK_THRESHOLD = 169.0
    private const val ROW_ACTIVE_RATIO = 0.012
    private const val MIN_LINE_HEIGHT = 8
    private const val MAX_LINE_HEIGHT = 40
    private const val X_SCAN_MIN_RATIO = 0.06
    private const val X_SCAN_MAX_RATIO = 0.95
    private const val MIN_FULL_LINE_WIDTH_RATIO = 55.0
    private const val MIN_FULL_LINES = 6
    private const val Y_BIN_COUNT = 20
    private const val MIN_ENVELOPE_POINTS = 4
    private const val MIN_Y_SPAN = 25.0
    private const val MAX_FIT_ROUNDS = 6
    private const val FIT_MIN_THRESHOLD = 0.5
    private const val FIT_MIN_LOWER = 2.0

    /** 标准扫描左右边距（占页面宽度比例）；参考样张约 14.4% / 16.2% */
    private const val TARGET_LEFT_MARGIN = 0.145
    private const val TARGET_RIGHT_MARGIN = 0.160

    private data class Sample(val x: Double, val y: Double)

    private data class LineInfo(
        val yPct: Double,
        val leftPct: Double,
        val rightPct: Double
    )

    private data class Quadratic(
        val center: Double,
        val scale: Double,
        val c0: Double,
        val c1: Double,
        val c2: Double
    ) {
        fun eval(v: Double): Double {
            val t = (v - center) / scale
            return c0 + c1 * t + c2 * t * t
        }
    }

    private data class MarginModel(
        val left: Quadratic,
        val right: Quadratic,
        val yMin: Double,
        val yMax: Double
    )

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

    private fun detectModel(enhanced: Bitmap): MarginModel? {
        val rgba = Mat()
        val gray = Mat()
        val small = Mat()
        val mask = Mat()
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
            val bytes = ByteArray(sw * sh)
            mask.get(0, 0, bytes)

            // 行投影，切分文字行
            val profile = FloatArray(sh)
            for (y in 0 until sh) {
                var count = 0
                val base = y * sw
                for (x in 0 until sw) {
                    if (bytes[base + x].toInt() != 0) count++
                }
                profile[y] = count.toFloat()
            }
            val smoothed = boxSmooth(profile, 5)
            val activeThreshold = sw * ROW_ACTIVE_RATIO
            val bands = ArrayList<Pair<Int, Int>>()
            var bandStart = -1
            for (y in 0 until sh) {
                val active = smoothed[y] > activeThreshold
                if (active && bandStart < 0) bandStart = y
                if (!active && bandStart >= 0) {
                    val h = y - bandStart
                    if (h in MIN_LINE_HEIGHT..MAX_LINE_HEIGHT) {
                        bands.add(Pair(bandStart, y))
                    }
                    bandStart = -1
                }
            }
            if (bandStart >= 0) {
                val h = sh - bandStart
                if (h in MIN_LINE_HEIGHT..MAX_LINE_HEIGHT) {
                    bands.add(Pair(bandStart, sh))
                }
            }
            if (bands.isEmpty()) return null

            val xMin = (sw * X_SCAN_MIN_RATIO).roundToInt()
            val xMax = (sw * X_SCAN_MAX_RATIO).roundToInt()
            val fullLines = ArrayList<LineInfo>()
            val colCounts = IntArray(sw)
            for ((y0, y1) in bands) {
                java.util.Arrays.fill(colCounts, 0)
                val base = y0 * sw
                for (y in y0 until y1) {
                    val rowBase = base + (y - y0) * sw
                    for (x in xMin until xMax) {
                        if (bytes[rowBase + x].toInt() != 0) colCounts[x]++
                    }
                }
                val minCount = max(2.0, (y1 - y0) * 0.12)
                var first = -1
                var last = -1
                for (x in xMin until xMax) {
                    if (colCounts[x] > minCount) {
                        if (first < 0) first = x
                        last = x
                    }
                }
                if (first < 0 || last <= first) continue
                val widthPct = (last - first) * 100.0 / sw
                if (widthPct < MIN_FULL_LINE_WIDTH_RATIO) continue
                fullLines.add(
                    LineInfo(
                        yPct = ((y0 + y1) * 0.5) * 100.0 / sh,
                        leftPct = first * 100.0 / sw,
                        rightPct = (sw - last) * 100.0 / sw
                    )
                )
            }
            if (fullLines.size < MIN_FULL_LINES) return null
            val yMin = fullLines.minOf { it.yPct }
            val yMax = fullLines.maxOf { it.yPct }
            if (yMax - yMin < MIN_Y_SPAN) return null

            // 按高度分箱，取全宽行的包络点（左边界最小、右边界最小）
            val envLeft = ArrayList<Sample>()
            val envRight = ArrayList<Sample>()
            for (b in 0 until Y_BIN_COUNT) {
                val binStart = b * 100.0 / Y_BIN_COUNT
                val binEnd = (b + 1) * 100.0 / Y_BIN_COUNT
                val inBin = fullLines.filter { it.yPct >= binStart && it.yPct < binEnd }
                if (inBin.isEmpty()) continue
                val yAvg = inBin.map { it.yPct }.average()
                envLeft.add(Sample(yAvg, inBin.minOf { it.leftPct }))
                envRight.add(Sample(yAvg, inBin.minOf { it.rightPct }))
            }
            if (envLeft.size < MIN_ENVELOPE_POINTS ||
                envRight.size < MIN_ENVELOPE_POINTS
            ) return null

            val left = fitLowerEnvelope(envLeft) ?: return null
            val right = fitLowerEnvelope(envRight) ?: return null
            if (!marginPlausible(left, yMin, yMax) ||
                !marginPlausible(right, yMin, yMax)
            ) return null
            // 左右曲线不能交叉、内容宽度需合理
            for (i in 0..10) {
                val y = yMin + (yMax - yMin) * i / 10.0
                val l = left.eval(y) / 100.0
                val r = right.eval(y) / 100.0
                if (l + r > 0.85 || 1.0 - l - r < 0.30) return null
            }
            return MarginModel(left, right, yMin, yMax)
        } finally {
            rgba.release()
            gray.release()
            small.release()
            mask.release()
        }
    }

    private fun marginPlausible(q: Quadratic, yMin: Double, yMax: Double): Boolean {
        for (i in 0..4) {
            val y = yMin + (yMax - yMin) * i / 4.0
            val v = q.eval(y) / 100.0
            if (v < 0.015 || v > 0.45) return false
        }
        return true
    }

    private fun boxSmooth(values: FloatArray, window: Int): FloatArray {
        val out = FloatArray(values.size)
        val half = window / 2
        for (i in values.indices) {
            var sum = 0.0
            var count = 0
            for (k in i - half..i + half) {
                if (k in values.indices) {
                    sum += values[k]
                    count++
                }
            }
            out[i] = (sum / count).toFloat()
        }
        return out
    }

    /** 下包络拟合：允许缩进行/短行造成的高残差，但剔除离群低点 */
    private fun fitLowerEnvelope(samples: List<Sample>): Quadratic? {
        if (samples.size < MIN_ENVELOPE_POINTS) return null
        val keep = BooleanArray(samples.size) { true }
        var last: Quadratic? = null
        for (round in 0 until MAX_FIT_ROUNDS) {
            val active = samples.filterIndexed { i, _ -> keep[i] }
            if (active.size < MIN_ENVELOPE_POINTS) return null
            val q = fitQuadratic(active) ?: return null
            last = q
            val residuals = samples.map { it.y - q.eval(it.x) }
            val activeResiduals = residuals.filterIndexed { i, _ -> keep[i] }
            val median = median(activeResiduals)
            val mad = median(activeResiduals.map { abs(it - median) })
            val upper = max(FIT_MIN_THRESHOLD, 2.5 * 1.4826 * mad)
            val lower = max(FIT_MIN_LOWER, 5.0 * 1.4826 * mad)
            val newKeep = BooleanArray(samples.size) {
                keep[it] &&
                    residuals[it] <= median + upper &&
                    residuals[it] >= -lower
            }
            if (newKeep.count { it } < MIN_ENVELOPE_POINTS) return null
            if (newKeep.contentEquals(keep)) break
            System.arraycopy(newKeep, 0, keep, 0, keep.size)
        }
        val q = last ?: return null
        val inliers = samples.filterIndexed { i, _ -> keep[i] }
        if (inliers.size < MIN_ENVELOPE_POINTS) return null
        return q
    }

    private fun fitQuadratic(samples: List<Sample>): Quadratic? {
        if (samples.size < 3) return null
        var minV = samples[0].x
        var maxV = samples[0].x
        var sum = 0.0
        for (s in samples) {
            minV = min(minV, s.x)
            maxV = max(maxV, s.x)
            sum += s.x
        }
        val center = sum / samples.size
        val scale = max(1.0, (maxV - minV) * 0.5)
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
        return Quadratic(center, scale, sol[0], sol[1], sol[2])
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

    /** 仅做横向重映射，y 不变 */
    private fun warp(bitmap: Bitmap, model: MarginModel): Bitmap? {
        var mapX: Mat? = null
        var mapY: Mat? = null
        val src = Mat()
        val dst = Mat()
        try {
            val w = bitmap.width
            val h = bitmap.height
            val mx = Mat(h, w, CvType.CV_32FC1)
            val my = Mat(h, w, CvType.CV_32FC1)
            mapX = mx
            mapY = my
            val leftTarget = TARGET_LEFT_MARGIN * w
            val rightTarget = (1.0 - TARGET_RIGHT_MARGIN) * w
            val targetWidth = rightTarget - leftTarget
            if (targetWidth <= 1.0) return null
            val mapXRow = FloatArray(w)
            val mapYRow = FloatArray(w)
            for (y in 0 until h) {
                val yPct = (y * 100.0 / (h - 1)).coerceIn(model.yMin, model.yMax)
                val leftFrac = model.left.eval(yPct) / 100.0
                val rightFrac = model.right.eval(yPct) / 100.0
                val sourceLeft = leftFrac * w
                val sourceRight = (1.0 - rightFrac) * w
                val scale = (sourceRight - sourceLeft) / targetWidth
                for (x in 0 until w) {
                    mapXRow[x] = (sourceLeft + (x - leftTarget) * scale).toFloat()
                    mapYRow[x] = y.toFloat()
                }
                mx.put(y, 0, mapXRow)
                my.put(y, 0, mapYRow)
            }
            Utils.bitmapToMat(bitmap, src)
            val border = if (src.channels() == 4) {
                Scalar(255.0, 255.0, 255.0, 255.0)
            } else {
                Scalar(255.0, 255.0, 255.0)
            }
            Imgproc.remap(
                src, dst, mx, my, Imgproc.INTER_CUBIC,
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
