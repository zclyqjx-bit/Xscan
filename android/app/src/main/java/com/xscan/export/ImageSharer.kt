package com.xscan.export

import android.content.ClipData
import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import com.xscan.data.PageEntity
import java.io.File

/**
 * 图片分享：通过 FileProvider 生成 content URI 并调起系统分享面板。
 * 支持分享文档中已保存的裁剪页图（files/scans/，由 FileProvider 的 files-path 暴露）。
 */
object ImageSharer {

    /** 调起系统分享面板分享一张 JPEG 图片（需在主线程调用） */
    fun shareFile(context: Context, file: File, subject: String = "扫描图片") {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "image/jpeg"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, subject)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            clipData = ClipData.newUri(context.contentResolver, "Xscan", uri)
        }
        context.startActivity(Intent.createChooser(intent, "分享图片"))
    }

    /**
     * 分享文档全部裁剪页图片（需在主线程调用）。
     * 单页使用 ACTION_SEND，多页使用 ACTION_SEND_MULTIPLE；直接用页面 JPEG 原文件，不重新压缩。
     * 页序与 PDF 一致：按页面图片生成时间升序（同时间按页面 id）。
     * @return 是否成功调起分享面板
     */
    fun sharePageImages(
        context: Context,
        title: String,
        pages: List<PageEntity>,
        manualOrder: Boolean = false
    ): Boolean {
        if (pages.isEmpty()) return false
        val orderedPages = if (manualOrder) {
            pages.sortedWith(compareBy<PageEntity> { it.pageIndex }.thenBy { it.id })
        } else {
            pages.sortedWith(compareBy<PageEntity> { generatedAt(it) }.thenBy { it.id })
        }
        val uris = orderedPages.mapNotNull { page ->
            val file = File(page.imagePath)
            if (!file.isFile) return@mapNotNull null
            runCatching {
                FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            }.getOrNull()
        }
        if (uris.isEmpty()) return false

        return try {
            val intent = if (uris.size == 1) {
                Intent(Intent.ACTION_SEND).apply {
                    type = "image/jpeg"
                    putExtra(Intent.EXTRA_STREAM, uris[0])
                }
            } else {
                Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                    type = "image/jpeg"
                    putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
                }
            }.apply {
                putExtra(Intent.EXTRA_SUBJECT, title)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                val clip = ClipData.newUri(context.contentResolver, "Xscan", uris[0])
                uris.drop(1).forEach { clip.addItem(ClipData.Item(it)) }
                clipData = clip
            }
            context.startActivity(Intent.createChooser(intent, "分享图片"))
            true
        } catch (e: Exception) {
            false
        }
    }

    /** 与 PdfExporter 相同的页面图片生成时间解析：文件名时间戳 → 文件修改时间 → createdAt */
    private fun generatedAt(page: PageEntity): Long {
        val file = File(page.imagePath)
        val match = Regex("scan_(\\d{10,})_").find(file.name)
        if (match != null) {
            match.groupValues[1].toLongOrNull()?.let { return it }
        }
        val modified = file.lastModified()
        return if (modified > 0L) modified else page.createdAt
    }
}
