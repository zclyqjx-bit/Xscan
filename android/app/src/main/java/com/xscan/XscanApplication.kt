package com.xscan

import android.app.Application
import org.opencv.android.OpenCVLoader

/**
 * 应用入口：初始化 OpenCV 原生库（libopencv_java4）。
 */
class XscanApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        val ok = OpenCVLoader.initLocal()
        if (!ok) {
            android.util.Log.e("Xscan", "OpenCV 初始化失败！裁剪矫正功能将不可用")
        }
    }
}
