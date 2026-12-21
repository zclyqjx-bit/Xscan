package com.xscan.data

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * 文档中的一页（对应一张已裁剪并应用滤镜的图片）。
 * 删除文档时，其页面记录级联删除。
 */
@Entity(
    tableName = "pages",
    foreignKeys = [
        ForeignKey(
            entity = DocumentEntity::class,
            parentColumns = ["id"],
            childColumns = ["documentId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index("documentId")]
)
data class PageEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,
    val documentId: Long,
    /** 最终保存的滤镜图路径 */
    val imagePath: String,
    /** 未加滤镜的矫正图路径（便于后续重新选滤镜） */
    val sourcePath: String,
    /** 滤镜标识，对应 ScanFilter.key */
    val filterKey: String,
    /** 页序号，从 0 开始 */
    val pageIndex: Int,
    val createdAt: Long
)
