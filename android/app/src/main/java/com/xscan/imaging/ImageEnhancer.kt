package com.xscan.imaging

import android.graphics.Bitmap
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfPoint
import org.opencv.core.Point
import org.opencv.core.Rect
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.CLAHE
import org.opencv.imgproc.Imgproc
import java.util.ArrayList
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 扫描滤镜类型。
 * @param key 保存文件时使用的英文后缀
 * @param label 界面显示名称
 */
enum class ScanFilter(val key: String, val label: String) {
    ORIGINAL("original", "原图"),
    ENHANCE("enhance", "增强"),
    GRAYSCALE("gray", "灰度"),
    BLACK_WHITE("bw", "黑白"),
    SHARPEN("sharpen", "锐化")
}

/**
 * M3 图像增强滤镜（OpenCV 实现）。
 * 算法流程与 Python 验证脚本 scripts/image_enhance.py 完全一致：
 *  - 增强  ：灰度 -> 大尺度高斯估计背景光照 -> 相除去阴影 -> 色阶拉伸，输出白底黑字高对比灰度
 *  - 灰度  ：灰度 + CLAHE
 *  - 黑白  ：灰度 -> 中值去噪 -> 自适应阈值 -> 2x2 膨胀补笔画
 *  - 锐化  ：LAB CLAHE 彩色增强 + USM 锐化
 */
object ImageEnhancer {

    // ---- 参数：与 Python 脚本保持一致，便于两端结果对齐 ----
    // 增强档：背景光照估计高斯 sigma = 最长边 / 该系数；色阶映射 [LOW, HIGH] -> [0, 255]
    private const val ENHANCE_BG_SIGMA_DIVISOR = 40.0
    private const val ENHANCE_LEVEL_LOW = 175.0
    private const val ENHANCE_LEVEL_HIGH = 250.0
    // 文字区域掩码：对归一化图做自适应阈值（块大小同黑白模式），再膨胀以保留笔画抗锯齿边缘
    private const val ENHANCE_MASK_C = 10.0
    private const val ENHANCE_MASK_DILATE = 9.0
    // 归一化亮度 ≥ 该值的像素（即使落在文字掩码内）也置纯白，去掉纸边浅灰噪点/阴影
    private const val ENHANCE_MASK_MAX_NORM = 215.0
    // 增强后清理与图像边界连通的黑色瑕疵（桌面线缆/纸张卷边/背景物体）
    private const val ENHANCE_BORDER_DARK_THRESHOLD = 160.0
    private const val ENHANCE_BORDER_MAX_COMPONENT_RATIO = 0.02
    // 黑帽变换找回强反光/低对比区域里被全局色阶洗淡的文字笔画
    private const val ENHANCE_BLACKHAT_MIN_KERNEL = 15
    private const val ENHANCE_BLACKHAT_KERNEL_RATIO = 0.0085
    private const val ENHANCE_BLACKHAT_LOW = 8.0
    private const val ENHANCE_BLACKHAT_HIGH = 40.0
    private const val ENHANCE_BLACKHAT_GAMMA = 0.8
    private const val ENHANCE_BLACKHAT_WHITE_CLIP = 245.0
    // 补墨：自适应局部阈值（黑白模式算法，C=9，不膨胀）只用于把主增强仍偏浅的笔画补黑；
    // 与主增强取更暗值，保持主增强的灰度抗锯齿
    private const val ENHANCE_BW_MERGE_C = 9.0
    // 增强后清理页面外圈残留的孤立墨点、细线、边缘灰雾：
    // 只在页面最外侧 3% 且该圈暗像素极少时整圈置白，避免误删贴近页边的正文
    private const val ENHANCE_MARGIN_CLEANUP_RATIO = 0.03
    private const val ENHANCE_MARGIN_MAX_DARK_RATIO = 0.005
    // 清理超出 3% 页边带、但仍在页面外圈 6% 内的细长残线（桌面边缘/纸边/线缆碎屑）：
    // 只删长宽比 ≥4 且面积很小的轮廓；正文/页码字符接近方形，不受影响
    private const val ENHANCE_EDGE_ARTIFACT_BAND_RATIO = 0.06
    private const val ENHANCE_EDGE_ARTIFACT_MIN_ASPECT = 4.0
    private const val ENHANCE_EDGE_ARTIFACT_MAX_AREA_RATIO = 0.001
    // CLAHE 对比度增强（适用于 8bit 的 L 通道，锐化档使用）
    private const val CLAHE_CLIP = 2.0
    private const val CLAHE_TILE = 8.0
    private const val MEDIAN_KSIZE = 3
    private const val BW_BLOCK_DIVISOR = 40
    private const val BW_BLOCK_MIN = 15
    private const val BW_BLOCK_MAX = 51
    private const val BW_C = 7.0
    private const val BW_DILATE_KSIZE = 2.0
    private const val SHARPEN_SIGMA = 1.2
    private const val SHARPEN_AMOUNT = 0.8

    /**
     * 对 Bitmap 应用滤镜。
     * @return 滤镜结果；ORIGINAL 直接返回原 Bitmap（调用方不得 recycle 返回值以外的对象）
     */
    fun apply(bitmap: Bitmap, filter: ScanFilter): Bitmap {
        if (filter == ScanFilter.ORIGINAL) return bitmap

        val src = Mat()
        Utils.bitmapToMat(bitmap, src)
        val outRgba = try {
            when (filter) {
                ScanFilter.ENHANCE -> enhanceScan(src)
                ScanFilter.GRAYSCALE -> enhanceGrayscale(src)
                ScanFilter.BLACK_WHITE -> enhanceBlackWhite(src)
                ScanFilter.SHARPEN -> enhanceSharpen(src)
                ScanFilter.ORIGINAL -> throw IllegalStateException("unreachable")
            }
        } finally {
            src.release()
        }

        return try {
            val out = Bitmap.createBitmap(outRgba.cols(), outRgba.rows(), Bitmap.Config.ARGB_8888)
            Utils.matToBitmap(outRgba, out)
            out
        } finally {
            outRgba.release()
        }
    }

    /**
     * 用黑帽变换提取局部暗笔画，救回强反光处被全局色阶洗淡的文字。
     * 黑帽结果经过 3×3 中值去噪并映射为 0..255 的暗度，再与原增强结果取更暗值。
     */
    private fun mergeBlackhatLowContrast(gray: Mat, base: Mat) {
        val k = max(
            ENHANCE_BLACKHAT_MIN_KERNEL,
            (min(gray.rows(), gray.cols()) * ENHANCE_BLACKHAT_KERNEL_RATIO).roundToInt()
        )
        val size = (if (k % 2 == 0) k + 1 else k).toDouble()
        val kernel = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(size, size))
        val blackhat = Mat()
        val smoothed = Mat()
        val lut = Mat(1, 256, CvType.CV_8UC1)
        val bhOut = Mat()
        val merged = Mat()
        try {
            Imgproc.morphologyEx(gray, blackhat, Imgproc.MORPH_BLACKHAT, kernel)
            Imgproc.medianBlur(blackhat, smoothed, 3)
            val data = ByteArray(256) { i ->
                val strength = ((i - ENHANCE_BLACKHAT_LOW) /
                    (ENHANCE_BLACKHAT_HIGH - ENHANCE_BLACKHAT_LOW)).coerceIn(0.0, 1.0)
                var v = 255.0 - Math.pow(strength, ENHANCE_BLACKHAT_GAMMA) * 255.0
                if (v > ENHANCE_BLACKHAT_WHITE_CLIP) v = 255.0
                v.coerceIn(0.0, 255.0).toInt().toByte()
            }
            lut.put(0, 0, data)
            Core.LUT(smoothed, lut, bhOut)
            Core.min(base, bhOut, merged)
            merged.copyTo(base)
        } finally {
            kernel.release()
            blackhat.release()
            smoothed.release()
            lut.release()
            bhOut.release()
            merged.release()
        }
    }

    /**
     * 清理页面最外侧一圈的孤立残点、细线和灰雾。
     * 仅当该圈内暗像素占比很低（≤0.5%）时整圈置白；若正文已贴近页边，
     * 暗像素占比会明显更高，此时保留整圈内容，避免裁掉正文。
     */
    private fun cleanOuterMargins(image: Mat) {
        val h = image.rows()
        val w = image.cols()
        if (h < 16 || w < 16) return
        val margin = min(
            max(8, (min(h, w) * ENHANCE_MARGIN_CLEANUP_RATIO).roundToInt()),
            min(h, w) / 4
        )
        val bands = arrayOf(
            Rect(0, 0, w, margin),          // 顶部
            Rect(0, h - margin, w, margin), // 底部
            Rect(0, 0, margin, h),          // 左侧
            Rect(w - margin, 0, margin, h)  // 右侧
        )
        for (band in bands) {
            val roi = image.submat(band)
            val binary = Mat()
            try {
                Imgproc.threshold(
                    roi, binary, ENHANCE_BORDER_DARK_THRESHOLD, 255.0,
                    Imgproc.THRESH_BINARY_INV
                )
                val dark = Core.countNonZero(binary).toLong()
                val area = band.width.toLong() * band.height.toLong()
                if (dark <= area * ENHANCE_MARGIN_MAX_DARK_RATIO) {
                    roi.setTo(Scalar(255.0))
                }
            } finally {
                binary.release()
                roi.release()
            }
        }
    }

    /**
     * 用自适应局部阈值（与黑白模式同算法，块大小按图像尺寸，C=9，不膨胀）
     * 把主增强仍偏浅的文字笔画补黑；清理阈值图边缘瑕疵后与主增强取更暗值。
     */
    private fun mergeAdaptiveThreshold(gray: Mat, base: Mat) {
        val denoised = Mat()
        val binary = Mat()
        val merged = Mat()
        try {
            Imgproc.medianBlur(gray, denoised, 3)
            Imgproc.adaptiveThreshold(
                denoised, binary, 255.0,
                Imgproc.ADAPTIVE_THRESH_GAUSSIAN_C,
                Imgproc.THRESH_BINARY,
                bwBlockSize(gray.rows(), gray.cols()),
                ENHANCE_BW_MERGE_C
            )
            runCatching { cleanBorderArtifacts(binary) }
            runCatching { cleanOuterMargins(binary) }
            runCatching { cleanThinEdgeArtifacts(binary) }
            Core.min(base, binary, merged)
            merged.copyTo(base)
        } finally {
            denoised.release()
            binary.release()
            merged.release()
        }
    }

    /**
     * 移除页面外圈 6% 内细长的孤立深色轮廓（长宽比 ≥4、面积不超过图像 0.1%）。
     * 这类轮廓通常是桌面/纸边带入的细线碎屑；正文与页码字符接近方形，会被保留。
     */
    private fun cleanThinEdgeArtifacts(image: Mat) {
        val h = image.rows()
        val w = image.cols()
        if (h < 20 || w < 20) return
        val mask = Mat()
        val contours = ArrayList<MatOfPoint>()
        val hierarchy = Mat()
        try {
            Imgproc.threshold(
                image, mask, ENHANCE_BORDER_DARK_THRESHOLD, 255.0,
                Imgproc.THRESH_BINARY_INV
            )
            Imgproc.findContours(
                mask, contours, hierarchy,
                Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE
            )
            val bandX = w * ENHANCE_EDGE_ARTIFACT_BAND_RATIO
            val bandY = h * ENHANCE_EDGE_ARTIFACT_BAND_RATIO
            val maxArea = w.toDouble() * h * ENHANCE_EDGE_ARTIFACT_MAX_AREA_RATIO
            for (i in contours.indices) {
                val contour = contours[i]
                val rect = Imgproc.boundingRect(contour)
                val area = Imgproc.contourArea(contour)
                val outer = rect.x + rect.width < bandX ||
                    rect.x > w - bandX ||
                    rect.y + rect.height < bandY ||
                    rect.y > h - bandY
                if (!outer || area > maxArea) continue
                val major = max(rect.width, rect.height).toDouble()
                val minor = min(rect.width, rect.height).coerceAtLeast(1).toDouble()
                if (major / minor >= ENHANCE_EDGE_ARTIFACT_MIN_ASPECT) {
                    Imgproc.drawContours(image, contours, i, Scalar(255.0), -1)
                }
            }
        } finally {
            mask.release()
            hierarchy.release()
            for (contour in contours) contour.release()
        }
    }

    /**
     * 把与图像四边连通的黑色瑕疵（线缆、纸卷边、背景杂物）置白。
     * 通过 floodFill 在二值暗色掩码上从四边向内填充，填充总面积超过图像 2% 时放弃，
     * 避免误删大面积正文/表格；不使用 connectedComponents 标签数组，运行更稳。
     */
    private fun cleanBorderArtifacts(image: Mat) {
        val rows = image.rows()
        val cols = image.cols()
        if (rows < 8 || cols < 8) return
        val darkMask = Mat()
        val floodMask = Mat(rows + 2, cols + 2, CvType.CV_8UC1)
        floodMask.setTo(Scalar(0.0))
        var removal: Mat? = null
        try {
            Imgproc.threshold(
                image, darkMask,
                ENHANCE_BORDER_DARK_THRESHOLD, 255.0,
                Imgproc.THRESH_BINARY_INV
            )
            val flags = 8 or
                Imgproc.FLOODFILL_FIXED_RANGE or
                Imgproc.FLOODFILL_MASK_ONLY or
                (255 shl 8)

            fun floodAt(x: Int, y: Int) {
                Imgproc.floodFill(
                    darkMask,
                    floodMask,
                    Point(x.toDouble(), y.toDouble()),
                    Scalar(255.0),
                    Rect(),
                    Scalar(0.0),
                    Scalar(0.0),
                    flags
                )
            }

            val rowBuf = ByteArray(cols)
            darkMask.submat(0, 1, 0, cols).get(0, 0, rowBuf)
            for (x in 0 until cols) {
                if ((rowBuf[x].toInt() and 0xFF) != 0) floodAt(x, 0)
            }
            darkMask.submat(rows - 1, rows, 0, cols).get(0, 0, rowBuf)
            for (x in 0 until cols) {
                if ((rowBuf[x].toInt() and 0xFF) != 0) floodAt(x, rows - 1)
            }
            val colBuf = ByteArray(rows)
            darkMask.submat(0, rows, 0, 1).get(0, 0, colBuf)
            for (y in 0 until rows) {
                if ((colBuf[y].toInt() and 0xFF) != 0) floodAt(0, y)
            }
            darkMask.submat(0, rows, cols - 1, cols).get(0, 0, colBuf)
            for (y in 0 until rows) {
                if ((colBuf[y].toInt() and 0xFF) != 0) floodAt(cols - 1, y)
            }

            val removeMask = floodMask.submat(1, rows + 1, 1, cols + 1)
            removal = removeMask
            val removed = Core.countNonZero(removeMask)
            val maxRemoved = (rows.toDouble() * cols.toDouble() *
                ENHANCE_BORDER_MAX_COMPONENT_RATIO).toInt()
            if (removed in 1..maxRemoved) {
                image.setTo(Scalar(255.0), removeMask)
            }
        } finally {
            darkMask.release()
            floodMask.release()
            removal?.release()
        }
    }

    /**
     * 增强（扫描仪风格）：
     * 灰度 -> 大尺度高斯估计背景光照 -> 相除去阴影 -> 自适应阈值生成文字掩码
     * -> 掩码内保留 [175,250] 色阶（保留笔画与抗锯齿，避免文字被洗淡/断笔），
     *    掩码外纸面背景直接置纯白（消除阴影/云状脏污）。
     */
    private fun enhanceScan(src: Mat): Mat {
        val gray = Mat()
        val background = Mat()
        val normalized = Mat()
        val lut = Mat(1, 256, CvType.CV_8UC1)
        val stretched = Mat()
        val adaptive = Mat()
        val textMask = Mat()
        val dilatedMask = Mat()
        val backgroundMask = Mat()
        val brightMask = Mat()
        val dilateKernel = Imgproc.getStructuringElement(
            Imgproc.MORPH_RECT,
            Size(ENHANCE_MASK_DILATE, ENHANCE_MASK_DILATE)
        )
        try {
            Imgproc.cvtColor(src, gray, Imgproc.COLOR_RGBA2GRAY)
            val sigma = max(gray.rows(), gray.cols()) / ENHANCE_BG_SIGMA_DIVISOR
            Imgproc.GaussianBlur(gray, background, Size(0.0, 0.0), sigma)
            // norm = gray * 255 / background（去阴影）
            Core.divide(gray, background, normalized, 255.0)

            // 自适应阈值：255=背景，0=文字/线条
            Imgproc.adaptiveThreshold(
                normalized,
                adaptive,
                255.0,
                Imgproc.ADAPTIVE_THRESH_GAUSSIAN_C,
                Imgproc.THRESH_BINARY,
                bwBlockSize(normalized.rows(), normalized.cols()),
                ENHANCE_MASK_C
            )
            Core.bitwise_not(adaptive, textMask)
            Imgproc.dilate(textMask, dilatedMask, dilateKernel)
            Core.bitwise_not(dilatedMask, backgroundMask)

            // 色阶拉伸：只在文字掩码内保留完整灰阶笔画
            val data = ByteArray(256) { i ->
                val v = (i - ENHANCE_LEVEL_LOW) /
                    (ENHANCE_LEVEL_HIGH - ENHANCE_LEVEL_LOW) * 255.0
                v.coerceIn(0.0, 255.0).toInt().toByte()
            }
            lut.put(0, 0, data)
            Core.LUT(normalized, lut, stretched)
            // 掩码外的纸面背景直接拉纯白
            stretched.setTo(Scalar(255.0), backgroundMask)
            // 掩码内归一化亮度 ≥215 的浅灰噪点/边沿阴影也置白，避免页面边缘出现灰色脏点
            Imgproc.threshold(
                normalized,
                brightMask,
                ENHANCE_MASK_MAX_NORM - 1.0,
                255.0,
                Imgproc.THRESH_BINARY
            )
            stretched.setTo(Scalar(255.0), brightMask)
            // 强反光区域里的文字会被全局色阶洗淡：用黑帽变换提取局部暗笔画，
            // 只取更暗的值合并回来，找回完整笔画（例如亮反光下的“教”字）
            runCatching { mergeBlackhatLowContrast(gray, stretched) }
            // 用自适应局部阈值补回仍偏浅的反光笔画；只取更暗值
            runCatching { mergeAdaptiveThreshold(gray, stretched) }
            // 清理贴边黑色瑕疵（例如纸卷边带进来的桌面线缆/背景物体），保留文字内容。
            // 清理属于锦上添花，任何异常都不应影响页面正常保存。
            runCatching { cleanBorderArtifacts(stretched) }
            // 清理与正文不相连的页边残点/细线/边缘灰雾
            runCatching { cleanOuterMargins(stretched) }
            // 清理外圈 6% 内的细长边缘残线（不误删方形字符/页码）
            runCatching { cleanThinEdgeArtifacts(stretched) }

            val rgba = Mat()
            Imgproc.cvtColor(stretched, rgba, Imgproc.COLOR_GRAY2RGBA)
            return rgba
        } finally {
            gray.release()
            background.release()
            normalized.release()
            lut.release()
            stretched.release()
            adaptive.release()
            textMask.release()
            dilatedMask.release()
            backgroundMask.release()
            brightMask.release()
            dilateKernel.release()
        }
    }

    /** 灰度：灰度 + CLAHE，返回 RGBA Mat */
    private fun enhanceGrayscale(src: Mat): Mat {
        val gray = Mat()
        val enhanced = Mat()
        try {
            Imgproc.cvtColor(src, gray, Imgproc.COLOR_RGBA2GRAY)
            applyClahe(gray, enhanced)
            val rgba = Mat()
            Imgproc.cvtColor(enhanced, rgba, Imgproc.COLOR_GRAY2RGBA)
            return rgba
        } finally {
            gray.release()
            enhanced.release()
        }
    }

    /** 黑白：灰度 -> 中值去噪 -> 自适应高斯阈值 -> 2x2 膨胀，返回 RGBA Mat */
    private fun enhanceBlackWhite(src: Mat): Mat {
        val gray = Mat()
        val denoised = Mat()
        val bw = Mat()
        val kernel = Imgproc.getStructuringElement(
            Imgproc.MORPH_RECT,
            Size(BW_DILATE_KSIZE, BW_DILATE_KSIZE)
        )
        val dilated = Mat()
        try {
            Imgproc.cvtColor(src, gray, Imgproc.COLOR_RGBA2GRAY)
            Imgproc.medianBlur(gray, denoised, MEDIAN_KSIZE)
            Imgproc.adaptiveThreshold(
                denoised,
                bw,
                255.0,
                Imgproc.ADAPTIVE_THRESH_GAUSSIAN_C,
                Imgproc.THRESH_BINARY,
                bwBlockSize(denoised.rows(), denoised.cols()),
                BW_C
            )
            Imgproc.dilate(bw, dilated, kernel)
            val rgba = Mat()
            Imgproc.cvtColor(dilated, rgba, Imgproc.COLOR_GRAY2RGBA)
            return rgba
        } finally {
            gray.release()
            denoised.release()
            bw.release()
            dilated.release()
            kernel.release()
        }
    }

    /** 锐化：彩色增强 + USM（原图 + 强度 ×(原图 - 高斯模糊图)），返回 RGBA Mat */
    private fun enhanceSharpen(src: Mat): Mat {
        val bgr = Mat()
        try {
            Imgproc.cvtColor(src, bgr, Imgproc.COLOR_RGBA2BGR)
            val enhanced = claheBgr(bgr)
            val blurred = Mat()
            val sharpened = Mat()
            try {
                Imgproc.GaussianBlur(enhanced, blurred, Size(0.0, 0.0), SHARPEN_SIGMA)
                Core.addWeighted(
                    enhanced, 1.0 + SHARPEN_AMOUNT,
                    blurred, -SHARPEN_AMOUNT,
                    0.0, sharpened
                )
                return toRgba(sharpened)
            } finally {
                enhanced.release()
                blurred.release()
                sharpened.release()
            }
        } finally {
            bgr.release()
        }
    }

    /** BGR -> LAB -> L 通道 CLAHE -> BGR，返回新的 BGR Mat（调用方负责 release） */
    private fun claheBgr(srcBgr: Mat): Mat {
        val lab = Mat()
        val merged = Mat()
        val outBgr = Mat()
        try {
            Imgproc.cvtColor(srcBgr, lab, Imgproc.COLOR_BGR2Lab)
            val channels = ArrayList<Mat>()
            Core.split(lab, channels)
            val lEnhanced = Mat()
            try {
                applyClahe(channels[0], lEnhanced)
                Core.merge(listOf(lEnhanced, channels[1], channels[2]), merged)
            } finally {
                channels.forEach { it.release() }
                lEnhanced.release()
            }
            Imgproc.cvtColor(merged, outBgr, Imgproc.COLOR_Lab2BGR)
            return outBgr
        } finally {
            lab.release()
            merged.release()
        }
    }

    /** 对单通道 8bit 图应用 CLAHE */
    private fun applyClahe(src: Mat, dst: Mat) {
        val clahe: CLAHE = Imgproc.createCLAHE(CLAHE_CLIP, Size(CLAHE_TILE, CLAHE_TILE))
        try {
            clahe.apply(src, dst)
        } finally {
            clahe.clear()
        }
    }

    /** 自适应阈值块大小：短边 / 40，奇数并限定在 [15, 51]（与 Python 一致） */
    private fun bwBlockSize(rows: Int, cols: Int): Int {
        val raw = (min(rows, cols) / BW_BLOCK_DIVISOR) or 1
        return raw.coerceIn(BW_BLOCK_MIN, BW_BLOCK_MAX)
    }

    private fun toRgba(bgr: Mat): Mat {
        val rgba = Mat()
        Imgproc.cvtColor(bgr, rgba, Imgproc.COLOR_BGR2RGBA)
        return rgba
    }
}
