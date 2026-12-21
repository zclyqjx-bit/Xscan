package com.xscan.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import java.io.File
import java.io.FileOutputStream

/**
 * 图片存储与解码工具。
 * 照片统一保存在应用私有目录 filesDir/scans/ 下。
 */
object ImageStorage {

    private const val ORIGINAL_DIR = "scans/original"
    private const val PROCESSED_DIR = "scans/processed"

    /** 生成一张新照片的保存路径（不创建文件） */
    fun newOriginalFile(context: Context): File {
        val dir = File(context.filesDir, ORIGINAL_DIR).apply { mkdirs() }
        return File(dir, "scan_${System.currentTimeMillis()}.jpg")
    }

    /** 原始照片目录 */
    fun originalDir(context: Context): File = File(context.filesDir, ORIGINAL_DIR)

    /**
     * 生成处理后图片的保存路径（不创建文件）
     * @param suffix 文件后缀标识，例如滤镜名（为空时保持 M2 的命名）
     * @param timestampMs 文件名中的页面排序时间戳：导入图为原图拍摄/生成时间，相机图为拍摄时间；
     *                    缺省使用当前时间
     */
    fun newProcessedFile(
        context: Context,
        suffix: String = "",
        timestampMs: Long = System.currentTimeMillis()
    ): File {
        val dir = File(context.filesDir, PROCESSED_DIR).apply { mkdirs() }
        val tag = if (suffix.isBlank()) "" else "_${suffix.trim()}"
        return File(dir, "scan_${timestampMs}_processed$tag.jpg")
    }

    /**
     * 为同一页生成一个不冲突的排序时间戳（源图与滤镜图共用），
     * 多张原图时间戳相同（如媒体库 DATE_ADDED 只精确到秒）时依次 +1ms，保持处理顺序。
     */
    fun uniqueProcessedTimestamp(context: Context, preferred: Long): Long {
        val dir = File(context.filesDir, PROCESSED_DIR)
        var ts = preferred.coerceAtLeast(1L)
        var attempts = 0
        while (attempts < 100_000) {
            val source = File(dir, "scan_${ts}_processed.jpg")
            val filtered = File(dir, "scan_${ts}_processed_enhance.jpg")
            if (!source.exists() && !filtered.exists()) return ts
            ts += 1
            attempts += 1
        }
        return System.currentTimeMillis()
    }

    /** 保存 Bitmap 为 JPEG */
    fun saveJpeg(bitmap: Bitmap, file: File, quality: Int = 92): Boolean {
        return try {
            FileOutputStream(file).use { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
            }
            true
        } catch (e: Exception) {
            false
        }
    }

    /**
     * 降采样解码 Bitmap，并根据 EXIF 信息自动旋转到正确方向。
     * @param maxDim 解码后最长边像素上限
     */
    fun decodeSampledBitmap(path: String, maxDim: Int): Bitmap? {
        // 第一步：只读取尺寸
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        // 第二步：计算采样率（2 的幂次）
        var sampleSize = 1
        while (bounds.outWidth / sampleSize > maxDim || bounds.outHeight / sampleSize > maxDim) {
            sampleSize *= 2
        }

        val opts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        val bitmap = BitmapFactory.decodeFile(path, opts) ?: return null
        return applyExifRotation(bitmap, path)
    }

    /**
     * 完整解码（不降采样），用于高清透视矫正。
     * 注意：3000x4000 ARGB_8888 约 48MB 内存，调用方需处理 OOM。
     */
    fun decodeFullBitmap(path: String): Bitmap? {
        val bitmap = BitmapFactory.decodeFile(path) ?: return null
        return applyExifRotation(bitmap, path)
    }

    /** 按 EXIF 方向旋转 Bitmap（旋转后原图被回收） */
    private fun applyExifRotation(bitmap: Bitmap, path: String): Bitmap {
        val matrix = Matrix()
        try {
            val exif = ExifInterface(path)
            when (exif.getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL
            )) {
                ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
                ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
                ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            }
        } catch (e: Exception) {
            // EXIF 读取失败时保持原样
        }

        if (matrix.isIdentity) return bitmap
        val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        if (rotated != bitmap) bitmap.recycle()
        return rotated
    }
}
