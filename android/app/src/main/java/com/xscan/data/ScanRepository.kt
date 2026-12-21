package com.xscan.data

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.flow.Flow

/**
 * M4 文档仓库：封装 Room 读写与页面图片文件的清理。
 */
class ScanRepository(private val dao: DocumentDao) {

    fun observeDocuments(): Flow<List<DocumentSummary>> = dao.observeDocumentSummaries()

    fun observeDocument(id: Long): Flow<DocumentEntity?> = dao.observeDocument(id)

    fun observePages(documentId: Long): Flow<List<PageEntity>> = dao.observePages(documentId)

    /**
     * 保存一页到文档；documentId 为 null 时自动新建文档。
     * @return 所属文档 id
     */
    suspend fun addPage(
        documentId: Long?,
        imagePath: String,
        sourcePath: String,
        filterKey: String
    ): Long {
        val now = System.currentTimeMillis()
        val docId = documentId ?: dao.insertDocument(
            DocumentEntity(
                title = defaultTitle(now),
                createdAt = now,
                updatedAt = now
            )
        )
        val nextIndex = dao.maxPageIndex(docId) + 1
        dao.insertPage(
            PageEntity(
                documentId = docId,
                imagePath = imagePath,
                sourcePath = sourcePath,
                filterKey = filterKey,
                pageIndex = nextIndex,
                createdAt = now
            )
        )
        dao.touchDocument(docId, now)
        return docId
    }

    /**
     * 保存用户拖动后的页面顺序：按 orderedPageIds 重写 pageIndex，
     * 并标记文档 manualOrder=true，之后 PDF/分享/相册导出都按该顺序输出。
     */
    suspend fun reorderPages(documentId: Long, orderedPageIds: List<Long>) {
        val current = dao.getPages(documentId)
        if (current.size <= 1) return
        if (orderedPageIds.size != current.size) return
        if (orderedPageIds.toSet() != current.map { it.id }.toSet()) return
        orderedPageIds.forEachIndexed { index, pageId ->
            dao.updatePageIndex(pageId, documentId, index)
        }
        dao.markManualOrder(documentId, System.currentTimeMillis())
    }

    suspend fun renameDocument(id: Long, title: String) {
        val trimmed = title.trim()
        if (trimmed.isEmpty()) return
        val doc = dao.getDocument(id) ?: return
        dao.updateDocument(doc.copy(title = trimmed, updatedAt = System.currentTimeMillis()))
    }

    /** 删除一页，同时清理其滤镜图与矫正图文件 */
    suspend fun deletePage(page: PageEntity) {
        dao.deletePageById(page.id)
        deleteFile(page.imagePath)
        if (page.sourcePath != page.imagePath) deleteFile(page.sourcePath)
        dao.touchDocument(page.documentId, System.currentTimeMillis())
    }

    suspend fun deletePageById(pageId: Long) {
        val page = dao.getPage(pageId) ?: return
        deletePage(page)
    }

    /** 删除整份文档及其全部页面文件（Room 外键级联删除页面记录） */
    suspend fun deleteDocument(documentId: Long) {
        val pages = dao.getPages(documentId)
        dao.deleteDocumentById(documentId)
        pages.forEach { page ->
            deleteFile(page.imagePath)
            if (page.sourcePath != page.imagePath) deleteFile(page.sourcePath)
        }
    }

    private fun deleteFile(path: String) {
        try {
            File(path).delete()
        } catch (e: Exception) {
            // 文件已被删除或不可访问时忽略
        }
    }

    private fun defaultTitle(now: Long): String {
        val format = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
        return "扫描文档 ${format.format(Date(now))}"
    }
}
