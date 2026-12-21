# Xscan

Xscan 是一个 Android 文档扫描与增强应用，使用 Kotlin、Jetpack Compose、CameraX 和 OpenCV 开发。

## 功能

- 相机实时扫描：预览中实时检测纸张边缘并叠加轮廓，支持自动/手动拍摄、闪光灯、双指缩放、点按对焦
- 图片导入：从相册选择、从系统分享接收图片，自动检测文档边缘并按内容方向旋正
- 文档处理：透视矫正、水平校正、整页曲面拉平（顶部、中部、底部及左右卷曲）、左右边距拉直、增强滤镜与多页排序
- 文档管理：多页文档本地存储、重命名、删除、页面预览
- 导出与分享：导出/分享 PDF、分享图片、保存到相册
- 文字识别：中文/拉丁 OCR
- 连续拍摄：拍完一页后自动返回相机继续拍摄，点「完成」结束

## 技术栈

- Kotlin 2.2、Jetpack Compose Material3
- CameraX 1.5、OpenCV Android 4.14（含 DNN 整页去弯推理）
- Room 2.8、ML Kit 中文文字识别
- Android Gradle Plugin 8.13、Gradle 8.14、JDK 17
- minSdk 26、targetSdk 36

## 生成的应用

- [dist/Xscan-v0.7.3.apk](dist/Xscan-v0.7.3.apk)（v0.7.3 调试版 APK，可直接安装）

## 构建

环境要求：JDK 17、Android SDK（API 36）、Gradle Wrapper。

```bash
cd android
./gradlew assembleDebug
```

Windows 下使用：

```bat
cd android
gradlew.bat assembleDebug
```

生成的 APK 位于 `android/app/build/outputs/apk/debug/app-debug.apk`。

## 目录结构

```text
android/        Android 应用源码与 Gradle 配置
dist/           生成的可安装 APK
README.md       项目说明
```

本地测试样张、实验脚本和构建中间产物不包含在仓库中。

## 第三方组件

整页去弯使用 UVDoc 文档去弯模型：[tanguymagne/UVDoc](https://github.com/tanguymagne/UVDoc)（MIT）；随应用分发的 ONNX 网格模型参考 [fredcallagan/uvdoc-grid-onnx](https://huggingface.co/fredcallagan/uvdoc-grid-onnx)（Apache-2.0），并已转换为静态输入、只保留去弯网格输出。许可全文见 `android/app/src/main/assets/uvdoc_LICENSES.txt`。
