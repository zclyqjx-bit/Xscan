package com.xscan.export

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.xscan.data.PageEntity
import java.io.File
import java.io.IOException

/**
 * 图片导出：把文档全部页面以 JPEG 原图保存到系统相册。
 * - Android 10+：MediaStore.Images 写入 Pictures/Xscan（无需存储权限，相册可见）
 * - Android 8/9：写入应用专属外部 Pictures/Xscan 并通知媒体扫描，使其出现在相册
 */
object GalleryExporter {

    private const val ALBUM_NAME = "Xscan"

    data class SaveResult(
        val count: Int,
        val location: String
    )

    /**
     * 保存文档所有页面到相册（直接复制已保存的滤镜图文件，不重新压缩）。
     * @return 保存成功数量与位置；全部失败或没有页面时返回 null
     */
    fun savePagesToGallery(
        context: Context,
        title: String,
        pages: List<PageEntity>,
        manualOrder: Boolean = false
    ): SaveResult? {
        if (pages.isEmpty()) return null
        val baseName = sanitizeFileName(title).ifBlank { "Xscan" }
        // 手动拖动过排序则按 pageIndex；否则仍按入库顺序
        val orderedPages = if (manualOrder) {
            pages.sortedWith(compareBy<PageEntity> { it.pageIndex }.thenBy { it.id })
        } else {
            pages.sortedBy { it.id }
        }

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            saveWithMediaStore(context, baseName, orderedPages)
        } else {
            saveToAppPictures(context, baseName, orderedPages)
        }
    }

    private fun saveWithMediaStore(
        context: Context,
        baseName: String,
        pages: List<PageEntity>
    ): SaveResult? {
        val resolver = context.contentResolver
        var saved = 0
        pages.forEachIndexed { index, page ->
            val source = File(page.imagePath)
            if (!source.isFile) return@forEachIndexed

            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, "${baseName}_${index + 1}.jpg")
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(
                    MediaStore.Images.Media.RELATIVE_PATH,
                    "${Environment.DIRECTORY_PICTURES}/$ALBUM_NAME/"
                )
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: return@forEachIndexed
            try {
                resolver.openOutputStream(uri)?.use { out ->
                    source.inputStream().use { input -> input.copyTo(out) }
                } ?: throw IOException("无法写入相册")
                val done = ContentValues().apply {
                    put(MediaStore.Images.Media.IS_PENDING, 0)
                }
                resolver.update(uri, done, null, null)
                saved++
            } catch (e: Exception) {
                runCatching { resolver.delete(uri, null, null) }
            }
        }
        return if (saved > 0) {
            SaveResult(saved, "${Environment.DIRECTORY_PICTURES}/$ALBUM_NAME")
        } else {
            null
        }
    }

    /** Android 8/9 兜底：应用专属外部目录 + 媒体扫描 */
    private fun saveToAppPictures(
        context: Context,
        baseName: String,
        pages: List<PageEntity>
    ): SaveResult? {
        val baseDir = context.getExternalFilesDir(Environment.DIRECTORY_PICTURES)
            ?: return null
        val dir = File(baseDir, ALBUM_NAME).apply { mkdirs() }
        var saved = 0
        pages.forEachIndexed { index, page ->
            val source = File(page.imagePath)
            if (!source.isFile) return@forEachIndexed
            try {
                val target = File(dir, "${baseName}_${index + 1}.jpg")
                source.inputStream().use { input ->
                    target.outputStream().use { out -> input.copyTo(out) }
                }
                MediaScannerConnection.scanFile(
                    context,
                    arrayOf(target.absolutePath),
                    arrayOf("image/jpeg"),
                    null
                )
                saved++
            } catch (e: Exception) {
                // 单页失败不影响其余页面
            }
        }
        return if (saved > 0) SaveResult(saved, dir.absolutePath) else null
    }

    private fun sanitizeFileName(name: String): String =
        name.replace(Regex("""[\\/:*?"<>|]"""), "_").trim().take(60)
}
