# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## 构建与验证

阅构是离线 Android PDF 阅读器，最低支持 API 26。按 README 准备 JDK 25、Android SDK 36 和 Platform-Tools。在 `local.properties` 设置 `sdk.dir`，或设置 `ANDROID_HOME`，并将 `adb` 加入 `PATH`。从仓库根目录运行 Gradle Wrapper。若 macOS 终端找不到 Java，可将 `JAVA_HOME` 指向 Android Studio 自带的 JDK（默认路径 `/Applications/Android Studio.app/Contents/jbr/Contents/Home`）。

```sh
./gradlew :app:assembleDebug
adb -d install -r app/build/outputs/apk/debug/app-debug.apk
./gradlew lintDebug
./gradlew testDebugUnitTest
./gradlew :engine:testDebugUnitTest --tests 'cn.yuegou.engine.PdfPageNavigationTest.invalidAndNoOpJumpsDoNotOverwriteReturnPoint'
```

`adb -d` 选择单台已授权的 USB 真机。若覆盖安装遇到签名冲突，停止安装以保留书架和阅读记录。`:app:assembleRelease` 生成未签名 APK。

在已连接的测试设备上运行所有模块的仪器测试用 `./gradlew connectedDebugAndroidTest --continue`。若只复测 `storage` 和 `engine`，使用仓库脚本，传入 `adb devices` 中的模拟器序列号：

```sh
./gradlew :storage:assembleDebugAndroidTest :engine:assembleDebugAndroidTest
bash tools/129-module-tests.sh emulator-5554
```

脚本把每个模块的结果写入 `build/reports/device-tests/api<API>/`，可通过 `REFLOW_TEST_REPORT_DIR` 更改报告根目录。

## 从打开文档到交付副本

- **导入与书架（`:storage`）。** `Library` 导入 PDF 时按原件字节计算 SHA-256，作为书籍 ID。`LibraryCatalog` 用 SQLite 关联书架记录、阅读位置、标记和当前版本。`WorkingPdfStore.current()` 按版本解析文件：版本 0 指向导入原件，后续版本各有独立的已保存文件。处理文件时先明确需要原件、已保存版本还是暂存预览。
- **阅读与选文（`:app` → `:engine`）。** `Reader` 在 Compose 中通过 `AndroidView` 承载 `PdfView`。`PdfView` 用 Android `PdfRenderer` 在渲染线程绘制原页，`PdfContentSession` 则通过 PDFBox 提供文字层和搜索。排查缩放后选文或高亮错位时，同时检查引擎的页面坐标转换和阅读器传入的选区。选文偏移为半开区间 `[start, end)`，相邻选区可以独立标记。
- **编辑与保存（`:app` 协调两个库模块）。** `PdfWorkspace` 合并 PDF 原生标记、SQLite 标记索引和本轮修改。`PdfWorkshop` 生成表单、签名和页面整理的结果。暂存时工作区保留预览及页码映射，显式保存时由 `WorkingPdfStore` 提交新版本并更新关联记录。改动页面顺序或删除页面时，应一起核对重开后的页码、标记位置及导出结果。
- **分享、导出和打印。** 普通 PDF 的交付入口区分导入原件与已保存编辑副本，本轮未保存内容只进入预览。受保护 PDF 的分享和导出使用原始密文。显示用的护眼色仅改变阅读界面。

## 需求与验收依据

`docs/需求总纲.md` 定义功能、数据规则与验收标准，`docs/开发进度.md` 记录已实现范围和待办，`docs/测试报告.md` 记录各版本在具体设备上的实测结果与覆盖边界。涉及 PDF 读写兼容性或 API 版本差异时，按对应版本和设备查阅测试报告。
