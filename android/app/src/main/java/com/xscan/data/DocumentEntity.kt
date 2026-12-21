package com.xscan.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

/** 一份扫描文档（包含多页） */
@Entity(tableName = "documents")
data class DocumentEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,
    val title: String,
    val createdAt: Long,
    val updatedAt: Long,
    /** 用户是否手动拖动调整过页面顺序；false 时 PDF 仍按图片生成时间自动排序 */
    @ColumnInfo(defaultValue = "0")
    val manualOrder: Boolean = false
)
