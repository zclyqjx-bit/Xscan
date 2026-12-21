package com.xscan.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface DocumentDao {

    /** 首页列表：按最近更新时间倒序，附带页数与封面 */
    @Query(
        """
        SELECT d.id AS id, d.title AS title, d.createdAt AS createdAt, d.updatedAt AS updatedAt,
               (SELECT COUNT(*) FROM pages p WHERE p.documentId = d.id) AS pageCount,
               (SELECT p.imagePath FROM pages p WHERE p.documentId = d.id
                ORDER BY p.pageIndex ASC, p.id ASC LIMIT 1) AS coverPath
        FROM documents d
        ORDER BY d.updatedAt DESC
        """
    )
    fun observeDocumentSummaries(): Flow<List<DocumentSummary>>

    @Query("SELECT * FROM documents WHERE id = :id")
    fun observeDocument(id: Long): Flow<DocumentEntity?>

    @Query("SELECT * FROM documents WHERE id = :id")
    suspend fun getDocument(id: Long): DocumentEntity?

    /** 页面按 pageIndex 返回：初始为添加顺序，拖动排序后更新 pageIndex 即持久化新顺序 */
    @Query("SELECT * FROM pages WHERE documentId = :documentId ORDER BY pageIndex ASC, id ASC")
    fun observePages(documentId: Long): Flow<List<PageEntity>>

    @Query("SELECT * FROM pages WHERE documentId = :documentId ORDER BY pageIndex ASC, id ASC")
    suspend fun getPages(documentId: Long): List<PageEntity>

    @Query("SELECT * FROM pages WHERE id = :id")
    suspend fun getPage(id: Long): PageEntity?

    @Insert
    suspend fun insertDocument(document: DocumentEntity): Long

    @Insert
    suspend fun insertPage(page: PageEntity): Long

    @Update
    suspend fun updateDocument(document: DocumentEntity)

    @Query("DELETE FROM documents WHERE id = :id")
    suspend fun deleteDocumentById(id: Long)

    @Query("DELETE FROM pages WHERE id = :id")
    suspend fun deletePageById(id: Long)

    @Query("SELECT COALESCE(MAX(pageIndex), -1) FROM pages WHERE documentId = :documentId")
    suspend fun maxPageIndex(documentId: Long): Int

    @Query("UPDATE documents SET updatedAt = :time WHERE id = :documentId")
    suspend fun touchDocument(documentId: Long, time: Long)

    @Query("UPDATE pages SET pageIndex = :pageIndex WHERE id = :pageId AND documentId = :documentId")
    suspend fun updatePageIndex(pageId: Long, documentId: Long, pageIndex: Int)

    @Query("UPDATE documents SET manualOrder = 1, updatedAt = :time WHERE id = :documentId")
    suspend fun markManualOrder(documentId: Long, time: Long)
}
