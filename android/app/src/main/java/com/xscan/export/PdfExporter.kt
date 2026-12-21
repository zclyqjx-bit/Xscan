package com.xscan.export

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.xscan.data.PageEntity
import com.xscan.util.ImageStorage
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * M5 PDF 导出：把文档的多页滤镜图按顺序合成 A4 PDF。
 *
 * 输出规范：
 *  - A4 页面 595×842 点；页面图高 797 点、底边距 45 点、水平居中（保持原始宽高比）
 *  - 页面图统一归一化到长边约 2430px（约 A4 208dpi），小图放大、大图缩小，
 *    与 1726×2429 等标准页面尺寸一致
 *  - 页面图以 JPEG（DCTDecode，质量 75）直接嵌入；参考实现约质量 65，
 *    本实现以略高质量换取同等体积
 *  - PDF 元数据写入文档标题
 *  - 自定义轻量 PDF 写入器，不依赖第三方库
 */
object PdfExporter {

    /** A4 尺寸（单位：PDF 点，1 点 = 1/72 英寸） */
    const val PDF_PAGE_WIDTH = 595
    const val PDF_PAGE_HEIGHT = 842

    /** A4 标准版式：图片区域高 797pt，底边距 45pt（顶部贴页边） */
    private const val CONTENT_HEIGHT = 797.0
    private const val CONTENT_BOTTOM = 45.0

    /** 页面图 JPEG 压缩质量（参考约 65，本应用用 75 保持更干净的字边） */
    private const val JPEG_QUALITY = 75

    /** 导出页面图统一长边：A4 约 208dpi，与 1726×2429 标准参考尺寸一致 */
    private const val TARGET_LONG_SIDE = 2430

    /** 解码页面图时的最长边上限（避免超大原图 OOM；常规页面图可完整解码后再缩放） */
    private const val MAX_DECODE_DIM = 3200

    /**
     * 每页右下角署名水印（3pt，约 1.06mm）。
     * 0.1pt 时文字在 PDF 中属于亚像素尺寸，阅读器实际不会显示，故取 3pt：
     * 既比八号字(5pt)更小更低调，又能在屏幕上被正常栅格化渲染、打印时可见。
     */
    /** 测试版本暂时关闭右下角署名水印；把该常量改为 true 即可恢复 */
    private const val ENABLE_FOOTER = false

    private const val FOOTER_TEXT = "By 沂州小帅  Email:zclyqjx@163.com"
    private const val FOOTER_FONT_PT = 3.0f
    private const val FOOTER_RENDER_SCALE = 12.0f     // 864dpi 渲染，显示时缩小到 1/12（显示字号 3pt）
    private const val FOOTER_MARGIN_RIGHT_PT = 14.0   // 距页面右边缘
    private const val FOOTER_BOTTOM_PT = 14.0         // 距页面下边缘
    private const val FOOTER_PADDING_PT = 1.0
    private const val FOOTER_JPEG_QUALITY = 95
    private const val FOOTER_TEXT_COLOR = 0xFF555555.toInt()

    private const val EXPORT_DIR_NAME = "exports"
    private const val DOWNLOAD_SUB_DIR = "Xscan"

    private data class PageImage(
        val width: Int,
        val height: Int,
        val jpeg: ByteArray
    )

    /**
     * 生成 PDF 到应用 cache/exports 目录（供分享或导出）。
     * 页面图按顺序铺在 A4 页面上，保持原始宽高比；白底。
     * @return 生成的 PDF 文件；无有效页面或失败时返回 null
     */
    fun generatePdf(
        context: Context,
        title: String,
        pages: List<PageEntity>,
        manualOrder: Boolean = false
    ): File? {
        if (pages.isEmpty()) return null

        val dir = File(context.cacheDir, EXPORT_DIR_NAME).apply { mkdirs() }
        cleanupOldExports(dir)
        val baseName = sanitizeFileName(title).ifBlank { "Xscan" }
        val outFile = File(dir, "${baseName}_${System.currentTimeMillis()}.pdf")

        // PDF 页序：
        // - 用户长按拖动过页面 -> 严格按页面 pageIndex（手动顺序）
        // - 否则默认按图片生成时间升序（时间相同按页面 id 稳定排序）
        val orderedPages = if (manualOrder) {
            pages.sortedWith(compareBy<PageEntity> { it.pageIndex }.thenBy { it.id })
        } else {
            pages.sortedWith(compareBy<PageEntity> { generatedAt(it) }.thenBy { it.id })
        }
        val pageImages = ArrayList<PageImage>(orderedPages.size)
        try {
            for (page in orderedPages) {
                val decoded = ImageStorage.decodeSampledBitmap(page.imagePath, MAX_DECODE_DIM)
                    ?: continue
                val bitmap = normalizeResolution(decoded)
                if (bitmap !== decoded) decoded.recycle()
                try {
                    val jpeg = compressJpeg(bitmap) ?: continue
                    pageImages.add(PageImage(bitmap.width, bitmap.height, jpeg))
                } finally {
                    bitmap.recycle()
                }
            }
            if (pageImages.isEmpty()) {
                outFile.delete()
                return null
            }
            val footer = if (ENABLE_FOOTER) buildFooterImage() else null
            FileOutputStream(outFile).use { fos ->
                BufferedOutputStream(fos).use { out -> writePdf(out, title, pageImages, footer) }
            }
            return outFile
        } catch (e: Exception) {
            outFile.delete()
            return null
        }
    }

    /**
     * 统一页面图分辨率：长边归一化到 [TARGET_LONG_SIDE]（小图用双线性放大、大图缩小），
     * 与每页约 1726×2429 的参考输出一致，避免低分辨率导入图在 PDF 中明显发虚。
     */
    private fun normalizeResolution(src: Bitmap): Bitmap {
        val longSide = maxOf(src.width, src.height)
        if (longSide == TARGET_LONG_SIDE) return src
        val scale = TARGET_LONG_SIDE.toFloat() / longSide
        val w = maxOf(1, (src.width * scale).roundToInt())
        val h = maxOf(1, (src.height * scale).roundToInt())
        val scaled = Bitmap.createScaledBitmap(src, w, h, true)
        return if (scaled !== src) scaled else src
    }

    /**
     * 页面图片排序时间（毫秒）：用于 PDF 默认排序。
     * 文件名中的时间戳 = 原图拍摄/生成时间（导入时从 EXIF/媒体库读取）或相机拍摄时间，
     * 因此 PDF 按图片生成先后时间排序，不受照片选择器返回 URI 顺序影响。
     * 1) 优先解析页面图文件名中的时间戳，例如 scan_1797583003942_processed_enhance.jpg；
     * 2) 解析失败则取图片文件最后修改时间；
     * 3) 再失败回退为页面记录的 createdAt。
     */
    private fun generatedAt(page: PageEntity): Long {
        val file = File(page.imagePath)
        val match = Regex("scan_(\\d{10,})_").find(file.name)
        if (match != null) {
            match.groupValues[1].toLongOrNull()?.let { return it }
        }
        val modified = file.lastModified()
        return if (modified > 0L) modified else page.createdAt
    }

    private fun compressJpeg(bitmap: Bitmap, quality: Int = JPEG_QUALITY): ByteArray? {
        return try {
            val baos = ByteArrayOutputStream()
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, quality, baos)) {
                return null
            }
            baos.toByteArray()
        } catch (e: Exception) {
            null
        }
    }

    /**
     * 生成右下角署名水印图片：
     * 文本 "By 沂州小帅  Email:zclyqjx@163.com"，3pt 字号，深灰色，
     * 以 12 倍分辨率绘制后作为 JPEG 图片 XObject 嵌入（按 1/12 缩放显示）。
     */
    private fun buildFooterImage(): PageImage? {
        return try {
            val scale = FOOTER_RENDER_SCALE
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = FOOTER_TEXT_COLOR
                textSize = FOOTER_FONT_PT * scale
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
            }
            val fm = paint.fontMetrics
            val pad = FOOTER_PADDING_PT * scale
            val textW = paint.measureText(FOOTER_TEXT)
            val width = ceil(textW + pad * 2).toInt().coerceAtLeast(1)
            val height = ceil(fm.descent - fm.ascent + pad * 2).toInt().coerceAtLeast(1)
            val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(bmp)
                canvas.drawColor(Color.WHITE)
                canvas.drawText(FOOTER_TEXT, pad.toFloat(), (pad - fm.ascent).toFloat(), paint)
                val jpeg = compressJpeg(bmp, FOOTER_JPEG_QUALITY) ?: return null
                PageImage(width, height, jpeg)
            } finally {
                bmp.recycle()
            }
        } catch (e: Exception) {
            null
        }
    }

    /**
     * 把页面图按参考版式放入 A4 页面：
     * 高度尽量铺满 797pt 区域、水平居中、底部留 45pt；
     * 若图片过宽（横向文档）则改为按宽度铺满、在内容区垂直居中。
     * @return [drawW, drawH, drawX, drawY]
     */
    private fun layoutFor(image: PageImage): DoubleArray {
        val aspect = image.width.toDouble() / image.height.toDouble()
        var drawH = CONTENT_HEIGHT
        var drawW = drawH * aspect
        if (drawW > PDF_PAGE_WIDTH) {
            drawW = PDF_PAGE_WIDTH.toDouble()
            drawH = drawW / aspect
        }
        val drawX = (PDF_PAGE_WIDTH - drawW) / 2.0
        val drawY = CONTENT_BOTTOM + (CONTENT_HEIGHT - drawH) / 2.0
        return doubleArrayOf(drawW, drawH, drawX, drawY)
    }

    /**
     * 写出完整 PDF：Catalog / Pages / Info / 可选署名水印 XObject
     * + 每页（Image XObject、内容流、Page）
     */
    private fun writePdf(
        out: OutputStream,
        title: String,
        images: List<PageImage>,
        footer: PageImage?
    ) {
        val counting = CountingOutputStream(out)
        val pageCount = images.size
        val footerId = if (footer != null) 4 else 0
        val firstPageObj = if (footer != null) 5 else 4
        val totalObjects = (if (footer != null) 4 else 3) + pageCount * 3
        val offsets = LongArray(totalObjects + 1)

        fun ascii(s: String) = counting.write(s.toByteArray(Charsets.US_ASCII))
        fun beginObj(id: Int) {
            offsets[id] = counting.count
            ascii("$id 0 obj\n")
        }
        fun endObj() = ascii("endobj\n")

        // 文件头（含二进制标记，便于阅读器识别为二进制 PDF）
        ascii("%PDF-1.4\n")
        counting.write(
            byteArrayOf(0x25, 0xE2.toByte(), 0xE3.toByte(), 0xCF.toByte(), 0xD3.toByte(), 0x0A)
        )

        // 1: Catalog
        beginObj(1)
        ascii("<< /Type /Catalog /Pages 2 0 R >>\n")
        endObj()

        // 2: Pages
        beginObj(2)
        val kids = (0 until pageCount).joinToString(" ") {
            "${firstPageObj + 2 + it * 3} 0 R"
        }
        ascii("<< /Type /Pages /Kids [$kids] /Count $pageCount >>\n")
        endObj()

        // 3: Info（文档标题等元数据）
        beginObj(3)
        ascii(
            "<< /Title ${pdfTextString(title)} /Author ${pdfTextString("Xscan")} " +
                "/Producer ${pdfTextString("Xscan PDF")} >>\n"
        )
        endObj()

        // 4: 每页共享的右下角署名水印图片（3pt 小字，各页复用同一 XObject）
        if (footer != null) {
            beginObj(footerId)
            ascii(
                "<< /Type /XObject /Subtype /Image /Width ${footer.width} /Height ${footer.height} " +
                    "/ColorSpace /DeviceRGB /BitsPerComponent 8 /Filter /DCTDecode " +
                    "/Length ${footer.jpeg.size} >>\nstream\n"
            )
            counting.write(footer.jpeg)
            ascii("\nendstream\n")
            endObj()
        }

        for ((i, image) in images.withIndex()) {
            val imageId = firstPageObj + i * 3
            val contentId = imageId + 1
            val pageId = imageId + 2
            val layout = layoutFor(image)

            // Image XObject：JPEG 直接嵌入（DCTDecode）
            beginObj(imageId)
            ascii(
                "<< /Type /XObject /Subtype /Image /Width ${image.width} /Height ${image.height} " +
                    "/ColorSpace /DeviceRGB /BitsPerComponent 8 /Filter /DCTDecode " +
                    "/Length ${image.jpeg.size} >>\nstream\n"
            )
            counting.write(image.jpeg)
            ascii("\nendstream\n")
            endObj()

            // 内容流：把页面图画到 A4 页面指定位置，并在每页右下角绘制署名水印
            val content = buildString {
                append(
                    String.format(
                        Locale.US,
                        "q %.3f 0 0 %.3f %.3f %.3f cm /Im0 Do Q\n",
                        layout[0], layout[1], layout[2], layout[3]
                    )
                )
                if (footer != null) {
                    val fw = footer.width / FOOTER_RENDER_SCALE
                    val fh = footer.height / FOOTER_RENDER_SCALE
                    val fx = PDF_PAGE_WIDTH - FOOTER_MARGIN_RIGHT_PT - fw
                    val fy = FOOTER_BOTTOM_PT
                    append(
                        String.format(
                            Locale.US,
                            "q %.3f 0 0 %.3f %.3f %.3f cm /Fm0 Do Q\n",
                            fw, fh, fx, fy
                        )
                    )
                }
            }
            val contentBytes = content.toByteArray(Charsets.US_ASCII)
            beginObj(contentId)
            ascii("<< /Length ${contentBytes.size} >>\nstream\n")
            counting.write(contentBytes)
            ascii("\nendstream\n")
            endObj()

            // Page
            val xObjects = if (footer != null) {
                "/Im0 $imageId 0 R /Fm0 $footerId 0 R"
            } else {
                "/Im0 $imageId 0 R"
            }
            beginObj(pageId)
            ascii(
                "<< /Type /Page /Parent 2 0 R " +
                    "/MediaBox [0 0 $PDF_PAGE_WIDTH $PDF_PAGE_HEIGHT] " +
                    "/Resources << /XObject << $xObjects >> >> " +
                    "/Contents $contentId 0 R >>\n"
            )
            endObj()
        }

        // xref + trailer
        val xrefOffset = counting.count
        ascii("xref\n")
        ascii("0 ${totalObjects + 1}\n")
        ascii("0000000000 65535 f \n")
        for (id in 1..totalObjects) {
            ascii(String.format(Locale.US, "%010d 00000 n \n", offsets[id]))
        }
        ascii("trailer\n<< /Size ${totalObjects + 1} /Root 1 0 R /Info 3 0 R >>\n")
        ascii("startxref\n$xrefOffset\n%%EOF\n")
        counting.flush()
    }

    /** PDF 文本字符串：纯 ASCII 用 (...) 并转义；含中文用 UTF-16BE 十六进制串 */
    private fun pdfTextString(text: String): String {
        val clean = text.replace('\r', ' ').replace('\n', ' ')
        val ascii = clean.all { it.code in 32..126 }
        if (ascii) {
            val escaped = clean
                .replace("\\", "\\\\")
                .replace("(", "\\(")
                .replace(")", "\\)")
            return "($escaped)"
        }
        val bytes = clean.toByteArray(Charsets.UTF_16BE)
        val sb = StringBuilder("<FEFF")
        for (b in bytes) {
            sb.append(String.format(Locale.US, "%02X", b.toInt() and 0xFF))
        }
        sb.append(">")
        return sb.toString()
    }

    private class CountingOutputStream(private val out: OutputStream) : OutputStream() {
        var count: Long = 0L
            private set

        override fun write(b: Int) {
            out.write(b)
            count += 1
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            out.write(b, off, len)
            count += len
        }

        override fun flush() = out.flush()
        override fun close() = out.close()
    }

    /**
     * 把生成的 PDF 保存到公共下载目录：
     * - Android 10+：通过 MediaStore 写入 Download/Xscan，无需存储权限
     * - Android 8/9：写入应用专属外部 Download/Xscan 目录
     * @return 成功时返回给用户看的路径描述
     */
    fun exportToDownloads(context: Context, source: File, displayName: String): String? {
        val safeName = if (displayName.endsWith(".pdf", ignoreCase = true)) {
            displayName
        } else {
            "$displayName.pdf"
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                put(MediaStore.Downloads.MIME_TYPE, "application/pdf")
                put(
                    MediaStore.Downloads.RELATIVE_PATH,
                    "${Environment.DIRECTORY_DOWNLOADS}/$DOWNLOAD_SUB_DIR/"
                )
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: return null
            return try {
                resolver.openOutputStream(uri)?.use { out ->
                    source.inputStream().use { input -> input.copyTo(out) }
                } ?: return null
                val done = ContentValues().apply {
                    put(MediaStore.Downloads.IS_PENDING, 0)
                }
                resolver.update(uri, done, null, null)
                "${Environment.DIRECTORY_DOWNLOADS}/$DOWNLOAD_SUB_DIR/$safeName"
            } catch (e: Exception) {
                runCatching { resolver.delete(uri, null, null) }
                null
            }
        } else {
            return try {
                val base = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                    ?: throw IOException("外部存储不可用")
                val dir = File(base, DOWNLOAD_SUB_DIR).apply { mkdirs() }
                val target = File(dir, safeName)
                source.inputStream().use { input ->
                    target.outputStream().use { out -> input.copyTo(out) }
                }
                target.absolutePath
            } catch (e: Exception) {
                null
            }
        }
    }

    /** 生成导出文件名（去掉文件名非法字符，保留中文） */
    fun buildFileName(title: String): String {
        val base = sanitizeFileName(title).ifBlank { "Xscan" }
        return "$base.pdf"
    }

    private fun sanitizeFileName(name: String): String =
        name.replace(Regex("""[\\/:*?"<>|]"""), "_").trim().take(60)

    /** 清理 3 天前的缓存导出文件 */
    private fun cleanupOldExports(dir: File) {
        val cutoff = System.currentTimeMillis() - 3L * 24 * 60 * 60 * 1000
        dir.listFiles()?.forEach { file ->
            if (file.isFile && file.lastModified() < cutoff) {
                runCatching { file.delete() }
            }
        }
    }
}
