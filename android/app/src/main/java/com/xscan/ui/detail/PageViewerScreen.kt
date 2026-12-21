package com.xscan.ui.detail

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.xscan.export.ImageSharer
import com.xscan.ui.common.ScanImage
import java.io.File

/**
 * 单页大图预览：点击页面缩略图进入，可分享或删除当前页。
 */
@Composable
fun PageViewerScreen(
    imagePath: String,
    onBack: () -> Unit,
    onDelete: () -> Unit
) {
    val context = LocalContext.current
    var confirmDelete by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            TextButton(onClick = onBack) {
                Text("返回", color = Color.White)
            }
            Text(
                text = "页面预览",
                style = MaterialTheme.typography.titleMedium,
                color = Color.White,
                modifier = Modifier
                    .weight(1f)
                    .padding(start = 8.dp)
            )
            TextButton(onClick = {
                try {
                    ImageSharer.shareFile(context, File(imagePath))
                } catch (e: Exception) {
                    Toast.makeText(context, "无法分享图片", Toast.LENGTH_SHORT).show()
                }
            }) {
                Text("分享", color = Color.White)
            }
            TextButton(onClick = { confirmDelete = true }) {
                Text("删除", color = Color(0xFFFF5252))
            }
        }
        ScanImage(
            path = imagePath,
            contentDescription = "页面预览",
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .padding(8.dp),
            maxDim = 2000,
            contentScale = ContentScale.Fit
        )
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("删除页面") },
            text = { Text("将删除当前页及其图片文件，无法恢复。") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    onDelete()
                }) {
                    Text("删除", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }) { Text("取消") }
            }
        )
    }
}
