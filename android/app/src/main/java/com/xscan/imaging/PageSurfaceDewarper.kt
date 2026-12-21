package com.xscan.imaging

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import org.opencv.android.Utils
import org.opencv.calib3d.Calib3d
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.dnn.Dnn
import org.opencv.dnn.Net
import org.opencv.imgproc.Imgproc
import java.io.File
import kotlin.math.sqrt

/**
 * 整页曲面（非平面）校正。
 *
 * 使用基于文本内容的文档去弯模型估计整页的平滑坐标网格，并直接按整张网格
 * 对页面做过采样。页面顶部、中部、底部或侧边的卷曲都由这一个整页曲面场
 * 拉平，而不是只校正顶部文字行或只处理局部残差。
 *
 * 模型推理失败、结果异常或内存不足时返回 null，调用方保持原图并继续执行
 * 其他校正。
 */
object PageSurfaceDewarper {

    private const val TAG = "PageSurfaceDewarper"
    private const val MODEL_ASSET = "uvdoc_grid.onnx"
    private const val MODEL_DIR = "models"
    private const val MODEL_NAME = "uvdoc_grid.onnx"
    private const val MODEL_MIN_BYTES = 30_000_000L
    private const val MODEL_WIDTH = 496
    private const val MODEL_HEIGHT = 720
    private const val GRID_WIDTH = 31
    private const val GRID_HEIGHT = 45
    private const val MIN_RESIDUAL_RMS = 0.0015
    private const val MAX_RESIDUAL_RMS = 0.12

    private var net: Net? = null

    private data class GridData(
        val x: FloatArray,
        val y: FloatArray,
        val residualRms: Double
    )

    /**
     * 对同一页面的增强图和源图应用同一张整页曲面映射。
     * 返回 Pair(校正后的源图, 校正后的增强图)。
     */
    @Synchronized
    fun dewarpPair(
        context: Context,
        enhanced: Bitmap,
        source: Bitmap
    ): Pair<Bitmap, Bitmap>? {
        if (enhanced.width != source.width || enhanced.height != source.height) return null
        if (enhanced.width < 200 || enhanced.height < 200) return null

        var enhancedOut: Bitmap? = null
        var sourceOut: Bitmap? = null
        var mapX: Mat? = null
        var mapY: Mat? = null
        return try {
            val model = ensureNet(context.applicationContext) ?: return null
            val started = System.currentTimeMillis()
            val grid = inferGrid(model, enhanced) ?: return null
            if (grid.residualRms < MIN_RESIDUAL_RMS || grid.residualRms > MAX_RESIDUAL_RMS) {
                Log.d(
                    TAG,
                    "skip: curvature=${"%.4f".format(grid.residualRms)}"
                )
                return null
            }
            val maps = buildMaps(grid, enhanced.width, enhanced.height) ?: return null
            mapX = maps.first
            mapY = maps.second
            enhancedOut = warp(enhanced, mapX, mapY) ?: return null
            sourceOut = warp(source, mapX, mapY)
            if (sourceOut == null) {
                enhancedOut.recycle()
                return null
            }
            Log.d(
                TAG,
                "full-grid dewarp done: curvature=${"%.4f".format(grid.residualRms)} " +
                    "size=${enhanced.width}x${enhanced.height} " +
                    "time=${System.currentTimeMillis() - started}ms"
            )
            Pair(sourceOut, enhancedOut)
        } catch (e: OutOfMemoryError) {
            Log.w(TAG, "dewarp skipped: out of memory")
            sourceOut?.recycle()
            enhancedOut?.recycle()
            null
        } catch (e: Throwable) {
            Log.w(TAG, "dewarp skipped: ${e.javaClass.simpleName}: ${e.message}")
            sourceOut?.recycle()
            enhancedOut?.recycle()
            null
        } finally {
            mapX?.release()
            mapY?.release()
        }
    }

    /** 首次使用时把模型从 assets 复制到私有目录并用 OpenCV DNN 加载，之后复用。 */
    private fun ensureNet(context: Context): Net? {
        net?.let { return it }
        val dir = File(context.filesDir, MODEL_DIR)
        if (!dir.exists() && !dir.mkdirs()) {
            Log.w(TAG, "cannot create model directory")
            return null
        }
        val modelFile = File(dir, MODEL_NAME)
        try {
            if (!modelFile.exists() || modelFile.length() < MODEL_MIN_BYTES) {
                val temp = File(dir, "$MODEL_NAME.tmp")
                context.assets.open(MODEL_ASSET).use { input ->
                    temp.outputStream().use { output -> input.copyTo(output) }
                }
                if (modelFile.exists() && !modelFile.delete()) {
                    temp.delete()
                    Log.w(TAG, "cannot replace old model file")
                    return null
                }
                if (!temp.renameTo(modelFile)) {
                    temp.copyTo(modelFile, overwrite = true)
                    temp.delete()
                }
            }
            val started = System.currentTimeMillis()
            val loaded = Dnn.readNetFromONNX(modelFile.absolutePath)
            net = loaded
            Log.d(
                TAG,
                "model loaded: bytes=${modelFile.length()} " +
                    "time=${System.currentTimeMillis() - started}ms"
            )
            return loaded
        } catch (e: Throwable) {
            Log.w(TAG, "model load failed: ${e.javaClass.simpleName}: ${e.message}")
            return null
        }
    }

    /** 运行 720x496 RGB 输入，读取 45x31 的归一化坐标网格。 */
    private fun inferGrid(model: Net, enhanced: Bitmap): GridData? {
        var scaled: Bitmap? = null
        var rgba: Mat? = null
        var bgr: Mat? = null
        var blob: Mat? = null
        var output: Mat? = null
        var planes: Mat? = null
        var gridXMat: Mat? = null
        var gridYMat: Mat? = null
        return try {
            scaled = if (enhanced.width == MODEL_WIDTH && enhanced.height == MODEL_HEIGHT) {
                enhanced
            } else {
                Bitmap.createScaledBitmap(enhanced, MODEL_WIDTH, MODEL_HEIGHT, true)
            }
            rgba = Mat()
            Utils.bitmapToMat(scaled, rgba)
            bgr = Mat()
            Imgproc.cvtColor(rgba, bgr, Imgproc.COLOR_RGBA2BGR)

            blob = Dnn.blobFromImage(
                bgr,
                1.0 / 255.0,
                Size(MODEL_WIDTH.toDouble(), MODEL_HEIGHT.toDouble()),
                Scalar(0.0, 0.0, 0.0),
                true,
                false
            )
            model.setInput(blob, "input")
            output = model.forward("output") ?: return null
            val expected = 2L * GRID_WIDTH * GRID_HEIGHT
            if (output.total() != expected) {
                Log.w(TAG, "unexpected grid size: ${output.total()}")
                return null
            }
            planes = output.reshape(1, 2)
            gridXMat = planes.row(0).reshape(1, GRID_HEIGHT)
            gridYMat = planes.row(1).reshape(1, GRID_HEIGHT)
            val count = GRID_WIDTH * GRID_HEIGHT
            val gx = FloatArray(count)
            val gy = FloatArray(count)
            gridXMat.get(0, 0, gx)
            gridYMat.get(0, 0, gy)

            // 计算网格相对整体单应变换的弯曲强度，仅用于过滤基本无弯曲的页面。
            val srcPoints = Array(count) { i ->
                val row = i / GRID_WIDTH
                val col = i % GRID_WIDTH
                Point(
                    -1.0 + 2.0 * col / (GRID_WIDTH - 1),
                    -1.0 + 2.0 * row / (GRID_HEIGHT - 1)
                )
            }
            val dstPoints = Array(count) { i -> Point(gx[i].toDouble(), gy[i].toDouble()) }
            val srcMat = MatOfPoint2f(*srcPoints)
            val dstMat = MatOfPoint2f(*dstPoints)
            val homography = try {
                Calib3d.findHomography(srcMat, dstMat, 0)
            } finally {
                srcMat.release()
                dstMat.release()
            }
            if (homography == null || homography.empty()) return null
            val h = DoubleArray(9)
            homography.get(0, 0, h)
            homography.release()

            var sumSq = 0.0
            for (i in 0 until count) {
                val sx = srcPoints[i].x
                val sy = srcPoints[i].y
                val den = h[6] * sx + h[7] * sy + h[8]
                if (kotlin.math.abs(den) < 1e-9) return null
                val px = (h[0] * sx + h[1] * sy + h[2]) / den
                val py = (h[3] * sx + h[4] * sy + h[5]) / den
                val rx = gx[i] - px
                val ry = gy[i] - py
                sumSq += rx * rx + ry * ry
            }
            val residualRms = sqrt(sumSq / count)
            if (!residualRms.isFinite()) return null
            GridData(gx, gy, residualRms)
        } catch (e: OutOfMemoryError) {
            Log.w(TAG, "grid inference skipped: out of memory")
            null
        } catch (e: Throwable) {
            Log.w(TAG, "grid inference failed: ${e.javaClass.simpleName}: ${e.message}")
            null
        } finally {
            gridXMat?.release()
            gridYMat?.release()
            planes?.release()
            output?.release()
            blob?.release()
            bgr?.release()
            rgba?.release()
            if (scaled != null && scaled !== enhanced) scaled.recycle()
        }
    }

    /**
     * 将模型输出的 45x31 全页去弯网格插值到整页分辨率，并把归一化坐标转为像素坐标。
     * 这里直接使用完整的去弯网格（包含整体透视与局部曲面），不再删除单应部分。
     */
    private fun buildMaps(
        grid: GridData,
        width: Int,
        height: Int
    ): Pair<Mat, Mat>? {
        var smallX: Mat? = null
        var smallY: Mat? = null
        var mapX: Mat? = null
        var mapY: Mat? = null
        return try {
            smallX = Mat(GRID_HEIGHT, GRID_WIDTH, CvType.CV_32FC1)
            smallY = Mat(GRID_HEIGHT, GRID_WIDTH, CvType.CV_32FC1)
            val rowX = FloatArray(GRID_WIDTH)
            val rowY = FloatArray(GRID_WIDTH)
            for (row in 0 until GRID_HEIGHT) {
                for (col in 0 until GRID_WIDTH) {
                    val i = row * GRID_WIDTH + col
                    rowX[col] = grid.x[i]
                    rowY[col] = grid.y[i]
                }
                smallX.put(row, 0, rowX)
                smallY.put(row, 0, rowY)
            }
            mapX = Mat()
            mapY = Mat()
            Imgproc.resize(
                smallX, mapX, Size(width.toDouble(), height.toDouble()),
                0.0, 0.0, Imgproc.INTER_LINEAR
            )
            Imgproc.resize(
                smallY, mapY, Size(width.toDouble(), height.toDouble()),
                0.0, 0.0, Imgproc.INTER_LINEAR
            )
            // 归一化坐标 -> 像素坐标
            Core.add(mapX, Scalar(1.0), mapX)
            Core.multiply(mapX, Scalar((width - 1) / 2.0), mapX)
            Core.add(mapY, Scalar(1.0), mapY)
            Core.multiply(mapY, Scalar((height - 1) / 2.0), mapY)
            Pair(mapX, mapY)
        } catch (e: Throwable) {
            mapX?.release()
            mapY?.release()
            null
        } finally {
            smallX?.release()
            smallY?.release()
        }
    }

    /** 用同一张映射对位图做双三次重映射。 */
    private fun warp(bitmap: Bitmap, mapX: Mat, mapY: Mat): Bitmap? {
        val src = Mat()
        val dst = Mat()
        return try {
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
            val out = Bitmap.createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888)
            Utils.matToBitmap(dst, out)
            out
        } catch (e: Throwable) {
            null
        } finally {
            src.release()
            dst.release()
        }
    }
}
