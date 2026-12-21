package com.xscan.util

import android.content.Context
import android.media.ExifInterface
import android.net.Uri
import android.provider.MediaStore
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * 图片导入：把相册 / 微信等来源的 content URI 复制到应用私有目录，
 * 之后统一走现有的 裁剪 -> 滤镜 -> 归档 流程。
 */
object ImageImporter {

    private const val IMPORT_DIR = "scans/imported"

    private data class SourceTimes(
        val dateTakenMs: Long?,
        val dateAddedMs: Long?,
        val dateModifiedMs: Long?
    )

    /**
     * 按列表顺序复制 URI 对应的图片到 filesDir/scans/imported/。
     * 同时读取原图的拍摄/生成时间，写入本地导入文件的 lastModified，
     * 供后续按“图片生成先后时间”排序（PDF 页序、图片分享）。
     * 单张失败自动跳过，返回成功的本地文件路径列表。
     */
    fun copyUrisToLocal(context: Context, uris: List<Uri>): List<String> {
        if (uris.isEmpty()) return emptyList()
        val dir = File(context.filesDir, IMPORT_DIR).apply { mkdirs() }
        val out = ArrayList<String>(uris.size)
        val stamp = System.currentTimeMillis()
        uris.forEachIndexed { index, uri ->
            try {
                val mime = context.contentResolver.getType(uri)?.lowercase()
                val ext = when (mime) {
                    "image/png" -> "png"
                    "image/webp" -> "webp"
                    "image/heic", "image/heif" -> "heic"
                    else -> "jpg"
                }
                val sourceTimes = querySourceTimes(context, uri)
                val target = File(dir, "import_${stamp}_${index}.$ext")
                val input = context.contentResolver.openInputStream(uri)
                if (input != null) {
                    input.use { ins ->
                        target.outputStream().use { outs -> ins.copyTo(outs) }
                    }
                    if (target.length() > 0) {
                        val exifMs = readExifTimeMs(target)
                        val sourceMs = sourceTimes.dateTakenMs
                            ?: exifMs.takeIf { it > 0L }
                            ?: sourceTimes.dateAddedMs
                            ?: sourceTimes.dateModifiedMs
                        if (sourceMs != null && sourceMs > 0L) {
                            target.setLastModified(sourceMs)
                        }
                        out.add(target.absolutePath)
                    } else {
                        target.delete()
                    }
                }
            } catch (e: Exception) {
                // 单张失败不影响其他图片
            }
        }
        return out
    }

    /** 从媒体库/照片选择器 URI 查询拍摄、添加、修改时间（秒或毫秒统一成毫秒） */
    private fun querySourceTimes(context: Context, uri: Uri): SourceTimes {
        val projections = listOf(
            arrayOf(
                MediaStore.Images.Media.DATE_TAKEN,
                MediaStore.Images.Media.DATE_ADDED,
                MediaStore.Images.Media.DATE_MODIFIED
            ),
            arrayOf(
                MediaStore.Images.Media.DATE_ADDED,
                MediaStore.Images.Media.DATE_MODIFIED
            )
        )
        for (projection in projections) {
            try {
                context.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val values = HashMap<String, Long>()
                        projection.forEachIndexed { i, column ->
                            if (!cursor.isNull(i)) values[column] = cursor.getLong(i)
                        }
                        val result = SourceTimes(
                            dateTakenMs = normalizeToMs(values[MediaStore.Images.Media.DATE_TAKEN]),
                            dateAddedMs = normalizeToMs(values[MediaStore.Images.Media.DATE_ADDED]),
                            dateModifiedMs = normalizeToMs(values[MediaStore.Images.Media.DATE_MODIFIED])
                        )
                        if (result.dateTakenMs != null ||
                            result.dateAddedMs != null ||
                            result.dateModifiedMs != null
                        ) {
                            return result
                        }
                    }
                }
            } catch (e: Exception) {
                // 某些选择器 URI 不支持这些列，尝试下一组投影
            }
        }
        return SourceTimes(null, null, null)
    }

    /** 读取图片 EXIF 拍摄时间：DateTimeOriginal → DateTimeDigitized → DateTime */
    private fun readExifTimeMs(file: File): Long {
        return try {
            val exif = ExifInterface(file.absolutePath)
            val formatter = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US)
            val tags = listOf(
                ExifInterface.TAG_DATETIME_ORIGINAL,
                ExifInterface.TAG_DATETIME_DIGITIZED,
                ExifInterface.TAG_DATETIME
            )
            for (tag in tags) {
                val value = exif.getAttribute(tag) ?: continue
                try {
                    val parsed = formatter.parse(value)?.time
                    if (parsed != null && parsed > 0L) return parsed
                } catch (e: Exception) {
                    // 尝试下一个时间标签
                }
            }
            0L
        } catch (e: Exception) {
            0L
        }
    }

    /** 秒级时间戳转毫秒；已是毫秒则保持 */
    private fun normalizeToMs(value: Long?): Long? {
        if (value == null || value <= 0L) return null
        return if (value < 10_000_000_000L) value * 1000L else value
    }
}
