package com.xscan.imaging

import android.graphics.Bitmap
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.core.MatOfInt
import org.opencv.core.MatOfPoint
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * 文档边缘检测（OpenCV 实现，多特征综合评分版）。
 * 算法流程与 Python 验证脚本 scripts/document_scan.py 完全一致：
 * 缩到检测分辨率 -> 灰度 -> 高斯模糊 -> 多档 Canny（从严格到宽松回退）
 * -> 闭运算 -> 候选四边形评分 + 内外亮度校验 -> 角点精修 -> 角点映射回工作图坐标
 * 常规档位全部失败时再用极低阈值 + 凸包多 epsilon 近似兜底。
 */
object DocumentDetector {

    // 参数与 Python 脚本保持一致，便于两端结果对齐
    private const val MIN_AREA_RATIO = 0.05
    private const val MAX_AREA_RATIO = 0.85
    private const val EPS_RATIO = 0.02
    private const val BLUR_KERNEL = 5.0
    private const val MAX_CANDIDATES = 20

    /**
     * 检测分辨率上限（最长边）：边缘检测在统一的小图上进行，
     * 避免不同照片分辨率导致 Canny 梯度阈值表现不一致。
     */
    private const val DETECT_MAX_DIM = 1600

    /** 文档内部亮度需比周围背景高出的最小灰度差（过滤无文档场景的误检） */
    private const val MIN_DOC_BRIGHTNESS_DIFF = 20.0

    /** Canny 阈值档位 + 闭运算核 */
    private data class CannyLevel(
        val low: Double,
        val high: Double,
        val closeKernel: Double
    )

    /**
     * Canny 阈值档位：从严格到宽松依次尝试，命中即返回。
     * 高阈值抗误检，适用于光照良好的照片；对比度偏低/暗光照片逐级回退到低阈值。
     * 低阈值下边缘碎片更多，需要更大的闭运算核才能把纸张轮廓闭合。
     * 与 Python 脚本 CANNY_LEVELS 保持一致。
     */
    private val CANNY_LEVELS = listOf(
        CannyLevel(75.0, 200.0, 5.0),
        CannyLevel(50.0, 150.0, 5.0),
        CannyLevel(40.0, 120.0, 5.0),
        CannyLevel(25.0, 75.0, 5.0),
        CannyLevel(18.0, 54.0, 13.0),
        CannyLevel(12.0, 36.0, 13.0)
    )

    /**
     * 兜底档位：纸张边缘与强光/杂物粘连、常规档位无法闭合轮廓时使用。
     * 极低阈值下边缘碎片很多，改为 凸包 + 多 epsilon 近似，并过滤贴图像边的背景轮廓。
     * 与 Python 脚本 FALLBACK_LEVELS 保持一致。
     */
    private val FALLBACK_CANNY_LEVELS = listOf(
        CannyLevel(8.0, 24.0, 9.0),
        CannyLevel(5.0, 15.0, 5.0),
        CannyLevel(5.0, 15.0, 9.0),
        CannyLevel(5.0, 15.0, 13.0)
    )

    private val FALLBACK_EPS_LIST = doubleArrayOf(0.01, 0.02, 0.03, 0.04, 0.05, 0.07)

    /**
     * 角点精修：检测到候选四边形后，沿每条边采样法向亮度剖面，
     * 定位 背景->纸张 的真实边界点并鲁棒拟合直线，用相邻直线交点精修四角。
     * 参数与 Python 脚本保持一致。
     */
    private const val REFINE_SEARCH_RADIUS = 56.0       // 法向搜索半径（检测图坐标，随检测分辨率加大）
    private const val REFINE_PROFILE_SAMPLES = 48       // 每条边的采样点数（加密边缘采样）
    private const val REFINE_START_T = 0.08             // 边采样参数范围（更靠近角部，提升四角精度）
    private const val REFINE_END_T = 0.92
    private const val REFINE_MIN_BRIGHTNESS_STEP = 25.0 // 纸张需比背景高出的最小灰度差
    private const val REFINE_LINE_MAX_DEV = 2.0         // 直线拟合的内点距离阈值
    private const val REFINE_MAX_SHIFT_RATIO = 2.5      // 角点最大位移 = 搜索半径 * 该系数
    private const val REFINE_OFFSET_COUNT = 113         // -56..56 共 113 个偏移

    /** 检测结果向内收缩像素数（工作图坐标），去掉纸边抗锯齿/阴影/纸叠边缘。 */
    private const val INSET_PX = 24.0

    /** 检测结果：角点（工作图坐标，默认已内缩）+ 二值边缘图（用于 UI 拖动吸附） */
    data class DetectionResult(
        val corners: List<Point>?,
        val edgesBitmap: Bitmap?,
        /** 实际命中的 Canny 阈值档位，便于调试；未命中时为 null */
        val cannyLevel: Pair<Double, Double>? = null
    )

    /** 检测文档四边形（自动内缩）。失败返回 null */
    fun detect(bitmap: Bitmap): List<Point>? = detectDetailed(bitmap).corners

    /**
     * 实时预览检测：不内缩角点、不生成边缘图，直接返回画面坐标系中的纸张边界。
     * 预览叠加层需要看到真实纸边，因此不应使用检测用的 24px 内缩。
     */
    fun detectPreview(bitmap: Bitmap): List<Point>? {
        return detectDetailed(
            bitmap,
            applyInset = false,
            buildEdgesBitmap = false
        ).corners
    }

    /** 检测并附带二值边缘图（供角点拖动吸附使用） */
    fun detectDetailed(
        bitmap: Bitmap,
        applyInset: Boolean = true,
        buildEdgesBitmap: Boolean = true
    ): DetectionResult {
        val src = Mat()
        Utils.bitmapToMat(bitmap, src)
        val gray = Mat()
        val blur = Mat()
        var detectSrc: Mat? = null
        var lastClosed: Mat? = null
        try {
            val workW = src.cols()
            val workH = src.rows()

            // 1. 缩到统一的检测分辨率（最长边 <= DETECT_MAX_DIM）
            val detectScale = min(1.0, DETECT_MAX_DIM.toDouble() / max(workW, workH))
            val input = if (detectScale < 1.0) {
                val resized = Mat()
                detectSrc = resized
                Imgproc.resize(
                    src,
                    resized,
                    Size((workW * detectScale).toInt().toDouble(), (workH * detectScale).toInt().toDouble()),
                    0.0,
                    0.0,
                    Imgproc.INTER_AREA
                )
                resized
            } else {
                src
            }

            Imgproc.cvtColor(input, gray, Imgproc.COLOR_BGR2GRAY)
            Imgproc.GaussianBlur(gray, blur, Size(BLUR_KERNEL, BLUR_KERNEL), 0.0)

            val imgW = input.cols()
            val imgH = input.rows()
            val imgArea = imgW.toDouble() * imgH.toDouble()

            // 2. 从严格阈值开始尝试，第一个找到有效候选四边形的档位即采用
            var bestCorners: List<Point>? = null
            var matchedLevel: Pair<Double, Double>? = null
            for (level in CANNY_LEVELS) {
                val edges = Mat()
                val closed = Mat()
                val kernel = Imgproc.getStructuringElement(
                    Imgproc.MORPH_RECT,
                    Size(level.closeKernel, level.closeKernel)
                )
                try {
                    Imgproc.Canny(blur, edges, level.low, level.high)
                    // 闭运算：连接断裂的边缘（低阈值档位用更大的核）
                    Imgproc.morphologyEx(edges, closed, Imgproc.MORPH_CLOSE, kernel)
                    if (buildEdgesBitmap) {
                        lastClosed?.release()
                        lastClosed = closed.clone()
                    }

                    val roughCorners = findBestQuad(closed, gray, imgW, imgH, imgArea)
                    if (roughCorners != null) {
                        // 沿纸张边缘重新拟合直线并求交，收紧到真实纸张边界
                        bestCorners = refineQuad(gray, roughCorners)
                        matchedLevel = level.low to level.high
                        break
                    }
                } finally {
                    edges.release()
                    closed.release()
                    kernel.release()
                }
            }

            // 2b. 兜底：极低阈值 + 凸包多 epsilon 近似（处理纸张边缘与强光/杂物粘连）
            if (bestCorners == null) {
                for (level in FALLBACK_CANNY_LEVELS) {
                    val edges = Mat()
                    val closed = Mat()
                    val kernel = Imgproc.getStructuringElement(
                        Imgproc.MORPH_RECT,
                        Size(level.closeKernel, level.closeKernel)
                    )
                    try {
                        Imgproc.Canny(blur, edges, level.low, level.high)
                        Imgproc.morphologyEx(edges, closed, Imgproc.MORPH_CLOSE, kernel)
                        if (buildEdgesBitmap) {
                            lastClosed?.release()
                            lastClosed = closed.clone()
                        }

                        val roughCorners = findBestQuadWithHull(closed, gray, imgW, imgH, imgArea)
                        if (roughCorners != null) {
                            bestCorners = refineQuad(gray, roughCorners)
                            matchedLevel = level.low to level.high
                            break
                        }
                    } finally {
                        edges.release()
                        closed.release()
                        kernel.release()
                    }
                }
            }

            // 3. 角点按比例映射回工作图坐标
            val workCorners = bestCorners?.map {
                Point(it.x / detectScale, it.y / detectScale)
            }

            // 4. 二值边缘图恢复到工作图尺寸（CV_8UC1 -> RGBA Bitmap），供 UI 吸附
            val edgesBmp = if (buildEdgesBitmap) {
                lastClosed?.let { closed ->
                    val edgesAtWork = Mat()
                    try {
                        if (detectScale < 1.0) {
                            Imgproc.resize(
                                closed,
                                edgesAtWork,
                                Size(workW.toDouble(), workH.toDouble()),
                                0.0,
                                0.0,
                                Imgproc.INTER_LINEAR
                            )
                            toEdgesBitmap(edgesAtWork)
                        } else {
                            toEdgesBitmap(closed)
                        }
                    } finally {
                        edgesAtWork.release()
                    }
                }
            } else {
                null
            }

            val finalCorners = if (applyInset) {
                workCorners?.let { insetQuad(it, INSET_PX) }
            } else {
                workCorners
            }
            return DetectionResult(finalCorners, edgesBmp, matchedLevel)
        } finally {
            src.release()
            detectSrc?.release()
            gray.release()
            blur.release()
            lastClosed?.release()
        }
    }

    private fun toEdgesBitmap(edges: Mat): Bitmap {
        val rgba = Mat()
        try {
            Imgproc.cvtColor(edges, rgba, Imgproc.COLOR_GRAY2RGBA)
            val bmp = Bitmap.createBitmap(rgba.cols(), rgba.rows(), Bitmap.Config.ARGB_8888)
            Utils.matToBitmap(rgba, bmp)
            return bmp
        } finally {
            rgba.release()
        }
    }

    /**
     * 在闭运算后的边缘图中寻找候选四边形，按综合评分从高到低
     * 返回第一个通过亮度校验的四边形。
     */
    private fun findBestQuad(
        closedEdges: Mat,
        gray: Mat,
        imgW: Int,
        imgH: Int,
        imgArea: Double
    ): List<Point>? {
        val contours = mutableListOf<MatOfPoint>()
        val hierarchy = Mat()
        try {
            Imgproc.findContours(
                closedEdges, contours, hierarchy,
                Imgproc.RETR_LIST, Imgproc.CHAIN_APPROX_SIMPLE
            )
        } finally {
            hierarchy.release()
        }

        try {
            val sorted = contours
                .map { it to Imgproc.contourArea(it) }
                .sortedByDescending { it.second }
                .take(MAX_CANDIDATES)

            val candidates = mutableListOf<Pair<Double, List<Point>>>()
            for ((contour, area) in sorted) {
                if (area <= imgArea * MIN_AREA_RATIO || area >= imgArea * MAX_AREA_RATIO) continue
                val curve = MatOfPoint2f(*contour.toArray())
                val approx = MatOfPoint2f()
                try {
                    val peri = Imgproc.arcLength(curve, true)
                    Imgproc.approxPolyDP(curve, approx, EPS_RATIO * peri, true)
                    if (approx.total() != 4L) continue

                    val approxPoints = approx.toArray()
                    val convexCurve = MatOfPoint(*approxPoints)
                    val convex = try {
                        Imgproc.isContourConvex(convexCurve)
                    } finally {
                        convexCurve.release()
                    }
                    if (!convex) continue

                    val corners = orderPoints(approxPoints.toList())
                    if (!aspectOk(corners)) continue

                    val score = scoreQuad(corners, imgArea, closedEdges, imgH, imgW)
                    candidates.add(score to corners)
                } finally {
                    curve.release()
                    approx.release()
                }
            }

            candidates.sortByDescending { it.first }
            for ((_, corners) in candidates) {
                if (passesBrightnessCheck(gray, corners)) return corners
            }
            return null
        } finally {
            contours.forEach { it.release() }
        }
    }

    /**
     * 角点精修：沿四条边采样法向亮度剖面，找到 背景->纸张 的边界点，
     * 对每条边做鲁棒直线拟合，相邻边交点即为精修后的纸张角点。
     * 任一边拟合失败或结果不合理时，返回原角点。
     */
    private fun refineQuad(gray: Mat, corners: List<Point>): List<Point> {
        val w = gray.cols()
        val h = gray.rows()
        if (w < 10 || h < 10 || corners.size != 4) return corners

        val buffer = ByteArray(w * h)
        gray.get(0, 0, buffer)

        val c = Array(4) { doubleArrayOf(corners[it].x, corners[it].y) }
        val centerX = c.sumOf { it[0] } / 4.0
        val centerY = c.sumOf { it[1] } / 4.0
        val offsets = DoubleArray(REFINE_OFFSET_COUNT) { -REFINE_SEARCH_RADIUS + it }
        val lines = ArrayList<DoubleArray>(4)

        for (i in 0 until 4) {
            val a = c[i]
            val b = c[(i + 1) % 4]
            val dx = b[0] - a[0]
            val dy = b[1] - a[1]
            val length = hypot(dx, dy)
            if (length < 10.0) return corners

            // 边方向的右手法向（图像坐标系 y 向下）指向四边形内部
            var nx = -dy / length
            var ny = dx / length
            if ((centerX - a[0]) * nx + (centerY - a[1]) * ny < 0) {
                nx = -nx
                ny = -ny
            }

            val boundary = ArrayList<DoubleArray>()
            val count = offsets.size
            for (k in 0 until REFINE_PROFILE_SAMPLES) {
                val t = REFINE_START_T +
                    (REFINE_END_T - REFINE_START_T) * k / (REFINE_PROFILE_SAMPLES - 1)
                val baseX = a[0] + dx * t
                val baseY = a[1] + dy * t
                val profile = DoubleArray(count)
                for (j in 0 until count) {
                    profile[j] = sampleGray(
                        buffer, w, h,
                        baseX + nx * offsets[j],
                        baseY + ny * offsets[j]
                    )
                }
                val outside = (profile[0] + profile[1] + profile[2] + profile[3]) / 4.0
                val inside = (profile[count - 1] + profile[count - 2] +
                    profile[count - 3] + profile[count - 4]) / 4.0
                if (inside - outside < REFINE_MIN_BRIGHTNESS_STEP) continue

                val threshold = outside + 0.5 * (inside - outside)
                var idx = -1
                for (j in 0 until count) {
                    if (profile[j] >= threshold) {
                        idx = j
                        break
                    }
                }
                if (idx <= 1 || idx >= count - 1) continue

                val v0 = profile[idx - 1]
                val v1 = profile[idx]
                val frac = ((threshold - v0) / max(v1 - v0, 1e-6)).coerceIn(0.0, 1.0)
                val o = offsets[idx - 1] + frac * (offsets[idx] - offsets[idx - 1])
                boundary.add(doubleArrayOf(baseX + nx * o, baseY + ny * o))
            }

            val line = fitLineRobust(boundary) ?: return corners
            lines.add(line)
        }

        val refined = Array(4) { doubleArrayOf(0.0, 0.0) }
        val pairs = arrayOf(intArrayOf(3, 0), intArrayOf(0, 1), intArrayOf(1, 2), intArrayOf(2, 3))
        for (k in 0 until 4) {
            val p = intersectLines(lines[pairs[k][0]], lines[pairs[k][1]]) ?: return corners
            refined[k][0] = p[0]
            refined[k][1] = p[1]
        }

        // 校验：角点位移、凸性、面积变化
        for (k in 0 until 4) {
            val shift = hypot(refined[k][0] - c[k][0], refined[k][1] - c[k][1])
            if (shift > REFINE_SEARCH_RADIUS * REFINE_MAX_SHIFT_RATIO) return corners
        }
        if (!isConvexQuad(refined)) return corners
        val area0 = polygonArea(c)
        val area1 = polygonArea(refined)
        if (area0 <= 0.0 || area1 <= 0.0) return corners
        val ratio = area1 / area0
        if (ratio < 0.5 || ratio > 1.5) return corners
        // 精修后四角连线应仍趋向长方形（内角/对边平行/对边等长），
        // 若精修明显破坏了形状则保留原始候选角点
        if (rectangleScore(refined) + 0.10 < rectangleScore(c)) return corners

        return refined.map { Point(it[0], it[1]) }
    }

    /** 双线性采样（坐标越界时夹紧到图像边缘） */
    private fun sampleGray(buffer: ByteArray, w: Int, h: Int, x: Double, y: Double): Double {
        val xc = x.coerceIn(0.0, (w - 1).toDouble())
        val yc = y.coerceIn(0.0, (h - 1).toDouble())
        val x0 = xc.toInt().coerceAtMost(w - 1)
        val y0 = yc.toInt().coerceAtMost(h - 1)
        val x1 = min(x0 + 1, w - 1)
        val y1 = min(y0 + 1, h - 1)
        val wx = xc - x0
        val wy = yc - y0

        val p00 = (buffer[y0 * w + x0].toInt() and 0xFF).toDouble()
        val p01 = (buffer[y0 * w + x1].toInt() and 0xFF).toDouble()
        val p10 = (buffer[y1 * w + x0].toInt() and 0xFF).toDouble()
        val p11 = (buffer[y1 * w + x1].toInt() and 0xFF).toDouble()
        return p00 * (1 - wx) * (1 - wy) +
            p01 * wx * (1 - wy) +
            p10 * (1 - wx) * wy +
            p11 * wx * wy
    }

    /** 迭代剔除离群点后做直线拟合；内点不足返回 null */
    private fun fitLineRobust(points: List<DoubleArray>): DoubleArray? {
        if (points.size < 4) return null
        var pts = points
        var line = fitLinePca(pts) ?: return null
        repeat(3) {
            val a = line[0]
            val b = line[1]
            val c = line[2]
            val inliers = pts.filter { abs(a * it[0] + b * it[1] + c) <= REFINE_LINE_MAX_DEV }
            if (inliers.size < 4 || inliers.size == pts.size) return line
            pts = inliers
            line = fitLinePca(pts) ?: return line
        }
        return line
    }

    /**
     * 用主成分方向拟合直线（等价于总体最小二乘），
     * 返回 [a, b, c] 表示 a*x + b*y + c = 0，且 a²+b²=1。
     */
    private fun fitLinePca(pts: List<DoubleArray>): DoubleArray? {
        if (pts.size < 2) return null
        val n = pts.size
        var sumX = 0.0
        var sumY = 0.0
        for (p in pts) {
            sumX += p[0]
            sumY += p[1]
        }
        val mx = sumX / n
        val my = sumY / n
        var sxx = 0.0
        var sxy = 0.0
        var syy = 0.0
        for (p in pts) {
            val dx = p[0] - mx
            val dy = p[1] - my
            sxx += dx * dx
            sxy += dx * dy
            syy += dy * dy
        }
        val theta = 0.5 * atan2(2.0 * sxy, sxx - syy)
        val vx = cos(theta)
        val vy = sin(theta)
        val a = -vy
        val b = vx
        val c = -(a * mx + b * my)
        return doubleArrayOf(a, b, c)
    }

    /** 两条直线 a*x+b*y+c=0 的交点，平行返回 null */
    private fun intersectLines(l1: DoubleArray, l2: DoubleArray): DoubleArray? {
        val det = l1[0] * l2[1] - l2[0] * l1[1]
        if (abs(det) < 1e-9) return null
        val x = (l1[1] * l2[2] - l2[1] * l1[2]) / det
        val y = (l1[2] * l2[0] - l2[2] * l1[0]) / det
        return doubleArrayOf(x, y)
    }

    private fun isConvexQuad(pts: Array<DoubleArray>): Boolean {
        var sign = 0.0
        for (i in 0 until 4) {
            val p0 = pts[i]
            val p1 = pts[(i + 1) % 4]
            val p2 = pts[(i + 2) % 4]
            val cross = (p1[0] - p0[0]) * (p2[1] - p1[1]) -
                (p1[1] - p0[1]) * (p2[0] - p1[0])
            if (abs(cross) < 1e-6) return false
            if (sign == 0.0) sign = cross else if (sign * cross < 0) return false
        }
        return true
    }

    private fun polygonArea(pts: Array<DoubleArray>): Double {
        var s = 0.0
        for (i in 0 until 4) {
            val x1 = pts[i][0]
            val y1 = pts[i][1]
            val x2 = pts[(i + 1) % 4][0]
            val y2 = pts[(i + 1) % 4][1]
            s += x1 * y2 - x2 * y1
        }
        return abs(s) / 2.0
    }

    /**
     * 兜底候选：对轮廓取凸包后尝试多个 approxPolyDP 系数，
     * 过滤贴图像边缘的背景轮廓，并用亮度/长宽比/综合评分筛选。
     */
    private fun findBestQuadWithHull(
        closedEdges: Mat,
        gray: Mat,
        imgW: Int,
        imgH: Int,
        imgArea: Double
    ): List<Point>? {
        val contours = mutableListOf<MatOfPoint>()
        val hierarchy = Mat()
        try {
            Imgproc.findContours(
                closedEdges, contours, hierarchy,
                Imgproc.RETR_LIST, Imgproc.CHAIN_APPROX_SIMPLE
            )
        } finally {
            hierarchy.release()
        }

        try {
            val sorted = contours
                .map { it to Imgproc.contourArea(it) }
                .sortedByDescending { it.second }
                .take(MAX_CANDIDATES)
            val candidates = mutableListOf<Pair<Double, List<Point>>>()

            for ((contour, area) in sorted) {
                if (area <= imgArea * MIN_AREA_RATIO || area >= imgArea * MAX_AREA_RATIO) continue
                val rect = Imgproc.boundingRect(contour)
                // 贴到图像边缘的轮廓多为背景/整幅画面，跳过
                if (rect.x <= 1 || rect.y <= 1 ||
                    rect.x + rect.width >= imgW - 1 || rect.y + rect.height >= imgH - 1
                ) continue

                val indexMat = MatOfInt()
                val hullPoints: List<Point> = try {
                    Imgproc.convexHull(contour, indexMat)
                    val contourPoints = contour.toArray()
                    indexMat.toArray().map { contourPoints[it] }
                } finally {
                    indexMat.release()
                }
                if (hullPoints.size < 4) continue

                val hullCurve = MatOfPoint2f(*hullPoints.toTypedArray())
                try {
                    val hullPerimeter = Imgproc.arcLength(hullCurve, true)
                    if (hullPerimeter <= 1.0) continue

                    for (eps in FALLBACK_EPS_LIST) {
                        val approx = MatOfPoint2f()
                        try {
                            Imgproc.approxPolyDP(hullCurve, approx, eps * hullPerimeter, true)
                            if (approx.total() != 4L) continue

                            val corners = orderPoints(approx.toArray().toList())
                            if (!isConvexQuad(corners)) continue
                            if (!aspectOk(corners)) break
                            if (!passesBrightnessCheck(gray, corners)) break
                            val score = scoreQuad(corners, imgArea, closedEdges, imgH, imgW)
                            if (score > 0.0) candidates.add(score to corners)
                            break
                        } finally {
                            approx.release()
                        }
                    }
                } finally {
                    hullCurve.release()
                }
            }

            candidates.sortByDescending { it.first }
            return candidates.firstOrNull()?.second
        } finally {
            contours.forEach { it.release() }
        }
    }

    /** 近似多边形是否为凸四边形（按顺序传入 4 个点） */
    private fun isConvexQuad(points: List<Point>): Boolean {
        var sign = 0.0
        for (i in 0 until 4) {
            val p0 = points[i]
            val p1 = points[(i + 1) % 4]
            val p2 = points[(i + 2) % 4]
            val cross = (p1.x - p0.x) * (p2.y - p1.y) -
                (p1.y - p0.y) * (p2.x - p1.x)
            if (abs(cross) < 1e-6) return false
            if (sign == 0.0) sign = cross else if (sign * cross < 0) return false
        }
        return true
    }

    /**
     * 亮度校验：文档区域应比周围一整圈背景明显更亮（白纸 vs 桌面/地面）。
     * 无文档场景（如拍地面）的候选四边形内外亮度接近，会被过滤掉。
     */
    private fun passesBrightnessCheck(gray: Mat, corners: List<Point>): Boolean {
        val mask = Mat.zeros(gray.size(), gray.type())
        val ptsMat = MatOfPoint(*corners.toTypedArray())
        val ringPx = max(9, (min(gray.rows(), gray.cols()) / 30) or 1)
        val ringKernel = Imgproc.getStructuringElement(
            Imgproc.MORPH_RECT,
            Size(ringPx.toDouble(), ringPx.toDouble())
        )
        val dilated = Mat()
        val ring = Mat()
        try {
            Imgproc.fillPoly(mask, listOf(ptsMat), Scalar(255.0))
            val inside = Core.mean(gray, mask).`val`[0]
            Imgproc.dilate(mask, dilated, ringKernel)
            Core.subtract(dilated, mask, ring)
            if (Core.countNonZero(ring) == 0) return false
            val outside = Core.mean(gray, ring).`val`[0]
            return inside - outside >= MIN_DOC_BRIGHTNESS_DIFF
        } finally {
            mask.release()
            ptsMat.release()
            ringKernel.release()
            dilated.release()
            ring.release()
        }
    }

    /** 四边形沿对角线方向向内收缩 px 像素 */
    private fun insetQuad(corners: List<Point>, px: Double): List<Point> {
        val cx = corners.sumOf { it.x } / 4.0
        val cy = corners.sumOf { it.y } / 4.0
        return corners.map { p ->
            val vx = p.x - cx
            val vy = p.y - cy
            val n = hypot(vx, vy)
            if (n <= 1e-6) Point(p.x, p.y)
            else Point(p.x - vx / n * px, p.y - vy / n * px)
        }
    }

    /** 角点排序：[左上, 右上, 右下, 左下] */
    private fun orderPoints(pts: List<Point>): List<Point> {
        val tl = pts.minByOrNull { it.x + it.y }!!   // x+y 最小
        val br = pts.maxByOrNull { it.x + it.y }!!   // x+y 最大
        val tr = pts.minByOrNull { it.y - it.x }!!   // y-x 最小
        val bl = pts.maxByOrNull { it.y - it.x }!!   // y-x 最大
        return listOf(tl, tr, br, bl)
    }

    /** 长宽比合理性检查（文档约 0.4 ~ 2.2） */
    private fun aspectOk(corners: List<Point>): Boolean {
        val (tl, tr, br, bl) = corners
        val w = max(dist(tl, tr), dist(bl, br))
        val h = max(dist(bl, tl), dist(br, tr))
        if (h <= 1e-6) return false
        val ratio = w / h
        return ratio in 0.4..2.2
    }

    /**
     * 长方形倾向评分（0~1，越接近 1 越像长方形）：
     * - 四个内角接近 90°（权重 0.55）
     * - 两组对边趋于平行（权重 0.30）
     * - 对边长度趋于相等（权重 0.15）
     * 允许斜拍产生的轻度透视梯形，但明显惩罚歪斜/不规则四边形。
     */
    private fun rectangleScore(points: List<Point>): Double {
        if (points.size != 4) return 0.0
        val p = Array(4) { doubleArrayOf(points[it].x, points[it].y) }
        return rectangleScore(p)
    }

    private fun rectangleScore(p: Array<DoubleArray>): Double {
        if (p.size != 4) return 0.0
        val angleScores = DoubleArray(4)
        val edges = Array(4) { DoubleArray(2) }
        for (i in 0 until 4) {
            val a = p[(i + 3) % 4]
            val b = p[i]
            val c = p[(i + 1) % 4]
            val v1x = a[0] - b[0]
            val v1y = a[1] - b[1]
            val v2x = c[0] - b[0]
            val v2y = c[1] - b[1]
            val n1 = hypot(v1x, v1y)
            val n2 = hypot(v2x, v2y)
            if (n1 < 1e-6 || n2 < 1e-6) return 0.0
            val cosAng = ((v1x * v2x + v1y * v2y) / (n1 * n2)).coerceIn(-1.0, 1.0)
            val deg = Math.toDegrees(acos(cosAng))
            angleScores[i] = (1.0 - abs(deg - 90.0) / 30.0).coerceAtLeast(0.0)
            edges[i][0] = c[0] - b[0]
            edges[i][1] = c[1] - b[1]
        }
        val pairs = arrayOf(intArrayOf(0, 2), intArrayOf(1, 3))
        val parallelScores = DoubleArray(2)
        val lengthScores = DoubleArray(2)
        for (k in pairs.indices) {
            val e1 = edges[pairs[k][0]]
            val e2 = edges[pairs[k][1]]
            val n1 = hypot(e1[0], e1[1])
            val n2 = hypot(e2[0], e2[1])
            if (n1 < 1e-6 || n2 < 1e-6) return 0.0
            val sinAng = abs(e1[0] * e2[1] - e1[1] * e2[0]) / (n1 * n2)
            parallelScores[k] = (1.0 - sinAng).coerceAtLeast(0.0)
            lengthScores[k] = min(n1, n2) / max(n1, n2)
        }
        return 0.55 * angleScores.average() +
            0.30 * parallelScores.average() +
            0.15 * lengthScores.average()
    }

    /**
     * 候选四边形综合评分：
     * 长方形倾向 * 2.2 + 矩形度 * 1.2 + 面积占比 * 1.4
     * - 质心偏移 * 0.8 + 内部边缘密度 * 12
     */
    private fun scoreQuad(
        corners: List<Point>,
        imgArea: Double,
        closedEdges: Mat,
        imgH: Int,
        imgW: Int
    ): Double {
        val pts2f = MatOfPoint2f(*corners.toTypedArray())
        try {
            val area = Imgproc.contourArea(pts2f)
            if (area <= 0) return -1.0

            // 矩形度：四边形面积 / 最小外接矩形面积
            val rect = Imgproc.minAreaRect(pts2f)
            val rectArea = rect.size.width * rect.size.height
            val rectangularity = area / max(rectArea, 1e-6)

            // 面积占比
            val areaRatio = area / imgArea

            // 质心与图像中心距离（归一化）
            val m = Imgproc.moments(pts2f)
            if (m.m00 == 0.0) return -1.0
            val qx = m.m10 / m.m00
            val qy = m.m01 / m.m00
            val centerDist = hypot(qx - imgW / 2.0, qy - imgH / 2.0) /
                hypot(imgW.toDouble(), imgH.toDouble())

            // 内部边缘密度（文档有文字 -> 高；桌面/背景平滑 -> 低）
            val mask = Mat.zeros(closedEdges.size(), closedEdges.type())
            val masked = Mat()
            val ptsMat = MatOfPoint(*corners.toTypedArray())
            try {
                Imgproc.fillPoly(mask, listOf(ptsMat), Scalar(255.0))
                Core.bitwise_and(closedEdges, mask, masked)
                val innerEdges = Core.countNonZero(masked) / area
                val rectangle = rectangleScore(corners)
                return rectangle * 2.2 + rectangularity * 1.2 + areaRatio * 1.4 -
                    centerDist * 0.8 + innerEdges * 12.0
            } finally {
                mask.release()
                masked.release()
                ptsMat.release()
            }
        } finally {
            pts2f.release()
        }
    }

    private fun dist(a: Point, b: Point): Double = hypot(a.x - b.x, a.y - b.y)

    /** 检测失败时的默认角点：四边内缩 8% */
    fun defaultCorners(width: Int, height: Int): List<Point> {
        val ix = width * 0.08
        val iy = height * 0.08
        return listOf(
            Point(ix, iy),
            Point(width - ix, iy),
            Point(width - ix, height - iy),
            Point(ix, height - iy)
        )
    }
}
