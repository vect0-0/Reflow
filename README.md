# 阅构 · Android 离线个人文库

阅构 2.1.1（6）预发布版支持 Android 8.0（API 26）及以上。可在本地收集 PDF、Markdown、TXT 和 HTTP(S) 链接，按一级分类整理。仅收藏链接不发起网络请求；主动保存离线、刷新或下载资源时才联网。GitHub Releases 提供签名的通用 APK 与源码归档；发布签名与调试版不同，不能直接覆盖调试版（若提示签名冲突，请停止安装，勿卸载丢失数据）。验收状态见[开发进度](docs/开发进度.md)。

## 构建和安装

准备 Android SDK 36、JDK 25 和 Android SDK Platform-Tools。在 `local.properties` 设置 `sdk.dir`，或设置 `ANDROID_HOME`。将 `adb` 加入 `PATH`。首次构建需要下载依赖。

```sh
./gradlew :app:assembleDebug
adb -d install -r app/build/outputs/apk/debug/app-debug.apk
```

安装命令适用于一台已授权调试的 USB 真机。覆盖安装需要相同签名，遇到签名冲突应停止安装以保留已有阅读记录。`:app:assembleRelease` 生成未签名的 Release APK，安装前需签名。

## 开始阅读

点书架「＋」选取文件、粘贴链接或将照片转成 PDF。也可通过系统分享确认存入，或用阅构直接打开。分类不移动外部文件。调色盘可试用松间、星台、晴窗，修改馆名后点「应用」。

文本按块只读，支持 UTF-8、GB18030 和 Markdown 排版。个人笔记自动存本机，可在笔记页筛选范围后单独导出 Markdown 明文。临时查阅不替代续读，点「从这里继续读」才接管进度。个人笔记不随 PDF 交付；受保护 PDF 不新增个人笔记或引文。卸载可能丢失本地资料，导出笔记不是整库备份。

PDF 双指缩放，轻点显示工具栏。点页码可打开页览、目录、书签和「跳页」。显式 PDF 批注和整理修改需点「保存副本」。

## 审阅和交付 PDF

- 长按选文，可复制、高亮或记笔记。要在编辑副本中交付标记，需明确选择「PDF 高亮」或「写 PDF 批注」，再保存副本。
- 「页面整理」可旋转、调序、删除或追加来源页。暂存仅用于预览，保存副本不覆盖导入原件。
- 「分享、导出与转换」区分导入原件和已保存副本。受保护的 PDF 按权限阅读，分享和导出使用原始密文。阅读设置中的护眼色不写入输出文件。

## 项目文档

- [需求总纲](docs/v2/需求总纲.md) 记录功能、数据规则与验收标准。
- [开发进度](docs/开发进度.md) 记录已实现功能、待办及完成条件。
- [测试日志](docs/v2/测试日志-v2.1.md) 记录实测版本、环境、结果及覆盖边界。

运行 JVM 测试用 `./gradlew testDebugUnitTest`。构建 `./gradlew :app:assembleDebug assembleDebugAndroidTest` 后将四个 Debug APK 放进同一目录。在隔离模拟器上用 `python3 -IB tools/pdf-stage-device.py emulator-5554 APK目录 新报告目录` 逐例核对，安装失败、缺项、零执行或跳过均不算通过。PDF 往返另跑，见 [CI](.github/workflows/android.yml)。仅复测引擎和存储模块时，先生成两个模块的 Debug 测试 APK，再使用[模拟器测试脚本](tools/129-module-tests.sh)。脚本默认把结果写入 `build/reports/device-tests/`，可用 `REFLOW_TEST_REPORT_DIR` 指定其他位置。
