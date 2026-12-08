# 阅构 · Android 试用版

离线阅读本地 PDF 原页，支持按原页文字层搜索、选取与定位，不做 OCR 或重排。当前版本请看[功能边界与扩展接口](docs/技术方案/04-PDF能力边界与扩展接口.md)及[验收台账](docs/PDF续开发验收台账.md)；[首版清单](docs/需求文档/首版功能与验收清单.md)保留为历史基线。

## 在设备上试用

安装 `app/build/outputs/apk/debug/app-debug.apk`（Android 8.0 / API 26 起）。从书架点「打开 PDF」，或在文件管理器用「打开方式」交给阅构。导入成功后可移走来源文件；书架只维护应用内副本。

在目标位置双指张开，拖动查看边缘。「适合宽度」回到当前页的默认倍率；点页码可跳页。退出后从书架续读只恢复页码，不恢复局部放大。「⋮ → 从书架移除」需要确认，不删除来源文件。

## 构建与验证

使用 Android Studio 自带的 JDK、Android SDK 36 与项目 Gradle Wrapper。首次构建需要下载依赖；应用运行不需要网络。设置 `ANDROID_HOME` 或在未提交的 `local.properties` 指定 `sdk.dir`。

```sh
./gradlew :app:assembleDebug :app:assembleRelease testDebugUnitTest
./gradlew connectedDebugAndroidTest --continue
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Release 默认是未签名产物，不能直接安装。设备测试报告位于各模块 `build/reports/androidTests/connected/debug/`。专用测试文档提供方只在 Debug 变体内，Release 不包含它。

## 代码入口

- `app/`：Compose 书架、设置、阅读路由、系统选择器和外部打开入口。
- `engine/`：平台 `PdfRenderer`、纵向连续页面布局、双指焦点换算和可视区域分块渲染。
- `storage/`：私有副本、内容指纹、书架数据库和续读进度。
