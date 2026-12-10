# 阅构 · Android 试用版

阅构离线显示本地 PDF 原页，支持在现有文字层上搜索、选取和定位。高亮与批注点「保存」后写入阅构，续读页码和书签自动保存。当前功能和最近一次设备验证见[功能边界与扩展接口](docs/技术方案/04-PDF能力边界与扩展接口.md)和[显式保存验收](docs/显式保存验收.md)。

按交付阶段回查：[首版清单](docs/需求文档/首版功能与验收清单.md) · [历史 PDF 验收台账](docs/归档/PDF续开发验收台账.md) · [129 界面改版](docs/129开发验收.md) · [多色高亮与长按](docs/高亮与长按验收.md)。

## 在设备上试用

安装 Debug APK（Android 8.0 / API 26 起）。USB 连接一台已授权调试的真机，在仓库根目录执行：

```sh
"$HOME/Library/Android/sdk/platform-tools/adb" -d install -r app/build/outputs/apk/debug/app-debug.apk
```

`-d` 只选择 USB 真机，`-r` 为同签名覆盖安装；若签名不一致，请勿直接卸载，以免丢失阅读记录。默认进入最近阅读，从首页导入 PDF 或从系统文件管理器「打开方式」进入。授权目录只建索引，打开后才建立私有副本。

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
