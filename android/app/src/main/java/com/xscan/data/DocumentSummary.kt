package com.xscan.data

/** 首页文档列表使用的摘要信息：文档 + 页数 + 第一页封面路径 */
data class DocumentSummary(
    val id: Long,
    val title: String,
    val createdAt: Long,
    val updatedAt: Long,
    val pageCount: Int,
    val coverPath: String?
)
