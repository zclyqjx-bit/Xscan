package com.xscan.ui.common

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import com.xscan.util.ImageStorage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 通用扫描图片组件：在后台线程降采样解码，加载完成前显示占位底色。
 * 用于列表缩略图（ContentScale.Crop）和页面预览（ContentScale.Fit）。
 */
@Composable
fun ScanImage(
    path: String?,
    contentDescription: String,
    modifier: Modifier = Modifier,
    maxDim: Int = 480,
    contentScale: ContentScale = ContentScale.Crop
) {
    val bitmap by produceState<Bitmap?>(initialValue = null, key1 = path, key2 = maxDim) {
        value = withContext(Dispatchers.IO) {
            path?.takeIf { it.isNotBlank() }?.let { ImageStorage.decodeSampledBitmap(it, maxDim) }
        }
    }
    val bmp = bitmap
    if (bmp != null) {
        Image(
            bitmap = bmp.asImageBitmap(),
            contentDescription = contentDescription,
            modifier = modifier,
            contentScale = contentScale
        )
    } else {
        Box(modifier = modifier.background(Color(0xFFE0E0E0)))
    }
}
