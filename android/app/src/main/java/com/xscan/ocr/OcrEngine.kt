package com.xscan.ocr

import com.google.android.gms.tasks.Task
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.xscan.data.PageEntity
import com.xscan.util.ImageStorage
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * M6 文字 OCR：使用 ML Kit 中文文字识别（内置模型，离线可用，支持中文与拉丁字符）。
 * 对裁剪增强后的页面图逐页识别，按与 PDF 相同的页序返回文本。
 */
object OcrEngine {

    /** 送入 ML Kit 的页面图最长边上限（过大影响速度和内存，过小影响小字识别） */
    private const val OCR_MAX_DIM = 2400

    data class OcrOutput(
        val text: String,
        val pageCount: Int,
        val recognizedPageCount: Int
    )

    /**
     * 识别文档全部页面文字。
     * 页序：手动拖动排序过则按 pageIndex；否则按页面图片生成时间升序（与 PDF 相同）。
     */
    suspend fun recognizePages(
        pages: List<PageEntity>,
        manualOrder: Boolean
    ): OcrOutput {
        if (pages.isEmpty()) return OcrOutput("", 0, 0)
        val orderedPages = if (manualOrder) {
            pages.sortedWith(compareBy<PageEntity> { it.pageIndex }.thenBy { it.id })
        } else {
            pages.sortedWith(compareBy<PageEntity> { generatedAt(it) }.thenBy { it.id })
        }

        val recognizer = TextRecognition.getClient(
            ChineseTextRecognizerOptions.Builder().build()
        )
        val multiPage = orderedPages.size > 1
        val result = StringBuilder()
        var recognizedPages = 0
        try {
            orderedPages.forEachIndexed { index, page ->
                val pageText = try {
                    val bitmap = ImageStorage.decodeSampledBitmap(page.imagePath, OCR_MAX_DIM)
                    if (bitmap == null) {
                        "(读取图片失败)"
                    } else {
                        try {
                            val image = InputImage.fromBitmap(bitmap, 0)
                            val recognized = recognizer.process(image).awaitResult()
                            val text = recognized.text.trim()
                            if (text.isNotEmpty()) recognizedPages++
                            text.ifEmpty { "(未识别到文字)" }
                        } finally {
                            bitmap.recycle()
                        }
                    }
                } catch (e: Exception) {
                    "(识别失败)"
                }
                if (multiPage) {
                    result.append("===== 第 ${index + 1} 页 =====\n")
                }
                result.append(pageText)
                if (index != orderedPages.lastIndex) result.append("\n\n")
            }
        } finally {
            recognizer.close()
        }
        return OcrOutput(
            text = result.toString(),
            pageCount = orderedPages.size,
            recognizedPageCount = recognizedPages
        )
    }

    /** 把 ML Kit Task 转换为挂起函数 */
    private suspend fun <T> Task<T>.awaitResult(): T = suspendCancellableCoroutine { cont ->
        addOnSuccessListener { value -> cont.resume(value) }
        addOnFailureListener { error -> cont.resumeWithException(error) }
        addOnCanceledListener { cont.cancel() }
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
