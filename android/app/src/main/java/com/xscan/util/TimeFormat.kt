package com.xscan.util

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 时间格式化工具（首页/详情页显示用） */
fun formatDateTime(millis: Long): String =
    SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(millis))
