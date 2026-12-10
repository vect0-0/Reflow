# 阅构 · Android 离线 PDF 阅读器

阅构 0.1 在 Android 8.0（API 26）及以上显示 PDF 原页，支持书架续读、文字层搜索、高亮和批注。

## 构建和安装

准备 Android SDK 36、JDK 25 和 Android SDK Platform-Tools。在 `local.properties` 设置 `sdk.dir`，或设置 `ANDROID_HOME`。将 `adb` 加入 `PATH`。首次构建需要下载依赖。

```sh
./gradlew :app:assembleDebug
adb -d install -r app/build/outputs/apk/debug/app-debug.apk
```

安装命令适用于一台已授权调试的 USB 真机。覆盖安装需要相同签名，遇到签名冲突应停止安装以保留已有阅读记录。`:app:assembleRelease` 生成未签名的 Release APK，安装前需签名。

## 开始阅读

在首页点「打开 PDF」，或从系统文件管理器选择用阅构打开。双指放大，轻点正文显示工具栏，点页码跳页。长按有文字层的正文可复制、高亮或批注，编辑后点工具栏「保存」。下次从「最近阅读」回到上次页码。

## 项目文档

- [需求总纲](docs/需求总纲.md) 记录功能、数据规则与验收标准。
- [开发进度](docs/开发进度.md) 记录已实现功能、待办及完成条件。
- [测试报告](docs/测试报告.md) 记录实测版本、环境、结果及覆盖边界。

运行 JVM 测试用 `./gradlew testDebugUnitTest`。在已连接的测试设备上运行仪器测试用 `./gradlew connectedDebugAndroidTest --continue`。仅复测引擎和存储模块时，先生成两个模块的 Debug 测试 APK，再使用[模拟器测试脚本](tools/129-module-tests.sh)。脚本默认把结果写入 `build/reports/device-tests/`，可用 `REFLOW_TEST_REPORT_DIR` 指定其他位置。
