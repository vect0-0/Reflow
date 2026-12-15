# AGENTS.md

## 阅构项目长期约定

本项目当前及后续所有版本均不考虑 TalkBack。不安排专项适配、测试或验收，不将其列入待办、缺陷、发布门槛或阻塞项。历史记录不作为恢复此项的依据。保留通用无障碍语义及大字号、触摸、键盘、分屏等独立要求。

## Codex 开发指令：阅构 v2.1

阅构是面向开发者和科研工作者的原生 Android 文档阅读器。使用现有 Kotlin、Jetpack Compose 和 `:app`、`:engine`、`:storage` 模块，最低支持 API 26。优先保证本地阅读、离线可用、精确续读和轻量记录。用中文沟通和维护项目文档。

### 开工与恢复

1. 先完整阅读 [v2.1 需求总纲](docs/v2/需求总纲.md) 和 [开发进度](docs/开发进度.md)。总纲决定做什么、哪些功能下线、如何验收；进度表决定依赖、当前状态及恢复位置。第 15 节路线图不属于本版交付。
2. 涉及界面时查看[最新书架原型](design/v2/library/index.html)。视觉以原型为准，交互冲突以 v2.1 总纲为准。实现真实 Android 界面，不用 HTML 演示代替。根目录下的 `docs/需求总纲.md`、`docs/v2/开发计划.md`、`docs/v2/执行清单.md` 及 B6 报告只作历史参考。
3. 核对 `git status`、实际代码、候选包及测试证据，保留已有改动。按「证据与恢复位置」接续首个未完成且依赖就绪的任务。只测试 v2.1，固定样本、计时口径和模块边界，不安装旧版、不补旧版性能基线或升级对照。保留历史证据和用户数据保护要求。恢复会话时不要重复已核实的工作。
4. 用户要求「按文档开发 v2.1」时，直接实施 M0–M9，包括 P0 和 P1。无需逐阶段确认；计划、单次构建、子任务或 Agent 完成均不是终点。若用户只要求答疑、审查、文档或单项改动，则限定在该请求内。

### 开发顺序与协作

- 按[任务矩阵](docs/开发进度.md#任务矩阵)的前置列集成。M0 后先做 M1 存储、索引与缓存，可并行做 M4 书架精简。M1 后分开推进 M2 → M3（PDF 与沉浸阅读）和 M5 → M6（大文本与离线网页）。依赖齐备后完成 M7 笔记与搜索、M8 文档工具，最后 M9 统一验收。自动化测试随模块开发，不等到 M9 才补。
- 完整开发采用多 Agent 协作。主控先约定资料身份、版本、锚点、缓存失效等共享接口，按模块分配互不重叠的写入范围，指定共享文件负责人。由未参与该改动的 Agent 独立审查。主控核对差异、集成、复测，不以口头报告代替证据。
- 每个任务先定位对应的 A00–A09 用例，缺陷优先复现并补回归用例。实现后跑相关测试，失败则排查、修复、重跑。每批更新[开发进度](docs/开发进度.md)的任务状态及证据行；新版首次实测时创建 `docs/v2/测试日志-v2.1.md`，之后按批次追加，不改写旧版结果。
- 记录任务与用例编号、构建摘要、设备/API、样本、步骤或命令、预期、实际、报告路径、失败与复测关联。区分已实现、已测试、已验收和未验证。遇到设备缺失、权限或资源阻塞，记录尝试、影响与恢复位置，先推进不受影响的任务；仅在确实无法继续时报告所需协助。

### 不可越过的边界

- 按总纲第 02 节逐项下线，移除专属入口、路由及逻辑，不只隐藏按钮。保留三套皮肤、阅读器偏好、轻量批注、页面整理和第 11 节全部 12 个转换方向。不得因删去填签而误删共用的页面工具。
- 取消旧库兼容不等于允许删除数据。发现不支持的旧库应保留并提示；禁止静默清库、卸载、覆盖原件或清除用户资料与备份。破坏性测试只能在明确指定的隔离测试环境中执行。
- 仅收藏链接零网络请求。只有明确发起的离线保存、刷新或资源下载才联网。离线快照是用户资料，不是可淘汰缓存。密码及解密正文不得明文落盘，个人笔记和高亮不得混入文档输出。
- 临时查阅、搜索和预览不能覆盖正常续读及最近顺序。PDF 要复测同页平移、缩放、裁边和重启；文本要验证跨块定位。不要靠提高内存上限、裁掉原页、隐藏失败或降低验收条件解决问题。

## 构建与验证

按 README 准备 JDK 25、Android SDK 36 和 Platform-Tools。在 `local.properties` 设置 `sdk.dir`，或设置 `ANDROID_HOME`，并将 `adb` 加入 `PATH`。从仓库根目录运行 Gradle Wrapper。若 macOS 终端找不到 Java，可将 `JAVA_HOME` 指向 Android Studio 自带的 JDK（默认路径 `/Applications/Android Studio.app/Contents/jbr/Contents/Home`）。

```sh
./gradlew :app:assembleDebug
./gradlew :app:assembleRelease
./gradlew lintDebug
./gradlew testDebugUnitTest
./gradlew :engine:testDebugUnitTest --tests 'cn.yuegou.engine.PdfPageNavigationTest.invalidAndNoOpJumpsDoNotOverwriteReturnPoint'
```

先用 `adb devices -l` 确认目标。仅在获准安装到单台已授权 USB 真机时运行 `adb -d install -r app/build/outputs/apk/debug/app-debug.apk`。若覆盖安装遇到签名冲突，停止安装以保留书架和阅读记录。`:app:assembleRelease` 生成未签名 APK。

确认所有连接设备均为隔离测试设备后，才用 `./gradlew connectedDebugAndroidTest --continue` 运行所有模块的仪器测试。若只复测 `storage` 和 `engine`，使用仓库脚本，传入 `adb devices` 中的模拟器序列号：

```sh
./gradlew :storage:assembleDebugAndroidTest :engine:assembleDebugAndroidTest
bash tools/129-module-tests.sh emulator-5554
```

脚本把每个模块的结果写入 `build/reports/device-tests/api<API>/`，可通过 `REFLOW_TEST_REPORT_DIR` 更改报告根目录。

## PDF 实现入口

- **导入与书架（`:storage`）。** `Library` 导入 PDF 时按原件字节计算 SHA-256，作为书籍 ID。`LibraryCatalog` 用 SQLite 关联书架记录、阅读位置、标记和当前版本。`WorkingPdfStore.current()` 按版本解析文件：版本 0 指向导入原件，后续版本各有独立的已保存文件。处理文件时先明确需要原件、已保存版本还是暂存预览。
- **阅读与选文（`:app` → `:engine`）。** `Reader` 在 Compose 中通过 `AndroidView` 承载 `PdfView`。`PdfView` 用 Android `PdfRenderer` 在渲染线程绘制原页，`PdfContentSession` 则通过 PDFBox 提供文字层和搜索。排查缩放后选文或高亮错位时，同时检查引擎的页面坐标转换和阅读器传入的选区。选文偏移为半开区间 `[start, end)`，相邻选区可以独立标记。
- **编辑与保存（`:app` 协调两个库模块）。** `PdfWorkspace` 合并 PDF 原生标记、SQLite 标记索引和本轮修改。`PdfWorkshop` 负责页面整理。暂存时工作区保留预览及页码映射，显式保存时由 `WorkingPdfStore` 提交新版本并更新关联记录。改动页面顺序或删除页面时，应一起核对重开后的页码、标记位置及导出结果。
- **分享与导出。** 普通 PDF 的交付入口区分导入原件与已保存编辑副本，本轮未保存内容只进入预览。受保护 PDF 的分享和导出使用原始密文。显示用的护眼色仅改变阅读界面。

## M9 交付条件

1. 对照[验收标准](docs/v2/需求总纲.md#14-验收标准)逐项核销，含 A02a/b、A04a/b。检查 JVM、lint、Debug 和未签名 Release 构建，使用同一候选主包验证 API 26、36 及华为 DVC-AN20 真机。按第 13 节每个重开场景至少测 5 次；应用启动耗时不等于文档可读首屏。
2. 核对 [Android 工作流](.github/workflows/android.yml)和测试脚本，将旧版专属的升级、填签等检查调整为新版适用场景，保留原件完整性、权限、页面映射和输出回读验证。不得跳过失败项换取通过。本地静态检查不能替代远端 Actions 实际运行；未获授权不得自行推送、打标签或发布。
3. 独立审查后修复并回归。交付时列出完成范围、APK 与报告路径、实测结果、未验或延期项、已知限制及恢复位置。存在未解决的必交项时不得宣称完整交付。
