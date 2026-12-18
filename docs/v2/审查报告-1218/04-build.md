# 阅构 v2.1.1 工作树 · 构建/依赖/CI/测试/文档一致性 独立审查

审查对象：`/Users/vect/work/android/Reflow`（main @ c87e83b + 未提交 Markdown 修复工作树）。
方式：只读代码/配置/本地已有构建报告 + 只读查看公开 GitHub Actions 运行记录；未修改仓库、未构建、未安装、未操作 adb/设备。

## P0
无已证实的 P0。

## P1

1. **CI `device` 任务仍无法启动模拟器，最新 main 运行因此失败（未修复）** — `.github/workflows/android.yml:96`、`tools/ci-emulator.sh:10-13` — 触发：push main / PR / schedule / tag。影响：`device (36)` 在 AVD 启动处即失败，仪器用例零执行，`pdfkit` 被跳过，工作流整体恒红。证据：最新公开运行 [50263396756](https://github.com/vect0-0/Reflow/actions/runs/50263396756)（main `c87e83b`，2026-12-18）`build` job success，`device (36)` job failure（09:17:42→09:21:33，`##[error]Process completed with exit code 124`）；其 device artifact 的 `boot.txt`：`ERROR | Unknown AVD name [reflow-ci] ... HOME is defined but there is no file reflow-ci.ini in $HOME/.android/avd`。此前 [49514525762](https://github.com/vect0-0/Reflow/actions/runs/49514525762) 同错，`ci-emulator.sh` 自 `7b2faef` 后未改动。脚本 `avdmanager create avd` 后未固定 `ANDROID_USER_HOME`/`ANDROID_AVD_HOME`，也未校验 `.ini` 位置（新版 cmdline-tools 在 Linux runner 上可能写入 `$XDG_CONFIG_HOME/.android/avd`，而 emulator 只查 `$ANDROID_AVD_HOME`、`$ANDROID_SDK_HOME/avd`、`$HOME/.android/avd`；根因未在 CI 复现，置信度中）。置信度：失败仍存在=高。

2. **`ReadingLayoutTest` 需 `layoutSample` 参数，默认/CI app 套件必然产生 assumption 失败** — `app/src/androidTest/java/cn/yuegou/app/ReadingLayoutTest.kt:19-20`、`tools/pdf-stage-device.py:69-70`、`tools/device_gate.py:9-13,100-108` — 触发：按 README/CI 运行完整 app 套件。影响：`device_gate.plan('app')` 返回的 54 项包含 `cn.yuegou.app.ReadingLayoutTest#shelfNotesAndReadingToolsFit`（已实测），但 `pdf-stage-device.py` 只追加 `-e stageHandset ui`，`SPECIAL` 仅排除 `StageRegistrationUi`/`StageReimportUi`；该用例执行 `Assume.assumeNotNull(layoutSample)` 得到 `-4`，`parse()` 把 assumption 计入非通过且要求 `passed==planned`，因此即使 1 号 AVD 问题修好，`device` 仍会因 assumption 失败。证据：全仓 `grep layoutSample` 仅此测试文件命中；当前判据不接受跳过/assumption（`STATUS["-4"]="assumption"`）。置信度：高（确定性配置缺口）。

3. **A09 的 Release/lint/`check-129-apks` 证据早于 Markdown 修复，当前候选未重新过发布检查** — `docs/开发进度.md:5`、`docs/v2/测试日志-v2.1.md:215`、`docs/v2/Markdown渲染修复记录-1218.md:86-92` — 触发：把“当前位置 / A09 本地构建与检查通过”当作当前工作树的结论。影响：当前无源码的新 Release、无覆盖新源码的 engine/storage lint、无重新执行 `check-129-apks` 的证据。证据：`app/build/outputs/apk/release/app-release-unsigned.apk` mtime 12-18 17:08、SHA `1ad463…` 与 A09 记录一致（`测试日志:215`），APK 内无 `MermaidDiagram`/`allowedFormulaCommands` 字符串；当前 Debug 为 21:37 构建、SHA `db935…`，且含新类。`app/build/reports/lint-results-debug.*` 为 21:41（35 warning/0 error），但 `engine`/`storage` lint 仍是 16:10（早于 engine `TextDocument.kt` 18:38 的修改）；`Markdown渲染修复记录:86-92` 的“未复测/限制”未列 Release、lint、APK 门禁未复跑。置信度：高（时间戳+APK 内容）。

## P2

4. **commonmark 编译期与运行期版本分裂：app 按 0.25.0 编译，实际打包运行 0.27.1** — `app/build.gradle.kts:19-20`、`engine/build.gradle.kts:8-9` — 触发：正常构建/运行。影响：`engine` 用 `implementation` 不把 commonmark 暴露给 app 的编译类路径，app 直接依赖 0.25.0；而 runtime 类路径同时含 engine 的 0.27.1，Gradle 取高版本，因此编译验证的是 0.25.0 API、运行的是 0.27.1，任何 API/行为差异只会在运行期暴露。证据：`app/build/intermediates/incremental/lintAnalyzeDebug/debug-artifact-dependencies.xml` 的 `<compile>` roots 含 `commonmark-ext-gfm-tables:0.25.0`/`commonmark:0.25.0`，`<runtime>` roots 含 0.27.1；`debug-artifact-libraries.xml` 同时有 0.25.0（`provided="true"`）与 0.27.1。app 实际使用 `Convert.kt:193-194` 的 `HtmlRenderer`/`MarkdownRenderer` 与 `Offline.kt:17-20` 的 Parser。建议统一版本或让 app 直接依赖 0.27.1；未观察到运行故障。置信度：高（版本分裂），实际兼容性未验证。

5. **“CI 已暂停/未运行远端 CI”与 Actions 实际持续运行且全部失败不符；最新 main 运行未记录** — `docs/开发进度.md:108`、`docs/v2/测试日志-v2.1.md:97,143`、`.github/workflows/android.yml:2-9` — 触发：查看当前 main/Actions。影响：门禁状态判断失真，且每日 schedule 持续失败产生噪声。证据：公开 Actions 列表：`50263396756`（push main `c87e83b`，12-18，failure）、`50143005757`/`49889528909`/`49641442228`（schedule main，12-17/16/15，均 failure）；文档仅记录到 12-15 的两次 dispatch，`测试日志:143` 写“未…运行远端 CI”，`开发进度:108` 的 M9 链接运行 `49514525762` 结论也是 failure 却写“远端构建通过”。置信度：高（公开 API 记录；未做任何远端写操作）。

6. **删除 `docs/项目审查-2026-12-14.md` 使 5 处相对链接悬空** — 删除文件：`docs/项目审查-2026-12-14.md`（`git status` 显示 `D`）— 引用仍在：`docs/v2/体验审查.md:3`、`docs/v2/测试日志.md:53`、`docs/v2/开发计划.md:20`、`docs/v2/开发计划.md:73`、`docs/v2/调研清单.md:7`。影响：文档导航/历史实测引用全部 404，且未随删除一起修正。证据：全仓 grep + `git status`/`git ls-files`。置信度：高。

7. **核心修复源码/测试/演示文档未跟踪，按当前 HEAD 发布不含本次修复，且只提交已跟踪改动会缺类** — `git status`：未跟踪 `app/src/main/java/cn/yuegou/app/MathCommands.kt`、`Mermaid.kt`、`app/src/test/java/cn/yuegou/app/MathCommandsTest.kt`、`MermaidTest.kt`、`engine/src/test/java/cn/yuegou/engine/TextMarkdownBlocksTest.kt`、`app/src/androidTest/java/cn/yuegou/app/MathRenderDeviceTest.kt`、`app/src/androidTest/assets/md-demo.md`、`docs/md演示.md`、`docs/v2/Markdown渲染修复记录-1218.md`；`TextMarkdown.kt`/`TextPages.kt`/`TextReader.kt`/`TextDocument.kt` 等为已修改未提交。影响：`TextMarkdown.kt` 已引用未跟踪的 `allowedFormulaCommands`，若只提交 tracked 修改会编译失败；`origin/main`(`c87e83b`) 的 CI artifact 中 app 测试仍为 54 项且无 `MathCommandsTest`/`MermaidTest`，即远端“v2.1.1”不含本次修复。`docs/开发进度.md:7` 已声明“未提交、未推送”，但 README 的“源码预发布”与实际可发布快照不一致。证据：`git status --short`；`/tmp/reflow-ci-art` 中 12-18 CI reports 为 app 54 / engine 68 / storage 24。置信度：高。

8. **`allowBackup=false` 但缺少 `dataExtractionRules`，targetSdk 36 下 Android 12+ 的 D2D 迁移仍可能带走本地资料** — `app/src/main/AndroidManifest.xml:3`、`app/build.gradle.kts:5`（targetSdk 36）— 影响：用户书籍/笔记/进度在设备间迁移时可能被复制，与“仅本机/卸载可能丢失本地资料”的隐私姿态不完全一致；Android 官方说明 targetSdk≥31 时 `allowBackup="false"` 只禁用 Google Drive 备份，不保证禁用厂商设备的 D2D 传输，需要用 `android:dataExtractionRules` 分别关闭 `<cloud-backup>`/`<device-transfer>`。证据：清单只有 `android:allowBackup="false"`；`app/src/main/res/xml/` 仅 `original_paths.xml`，全仓无 `dataExtractionRules`/`backup_rules`。置信度：中高（Android 平台行为明确，设备端未实测）。

9. **`check_reports.py` 只校验“有报告且通过”，不校验报告新鲜度或期望用例数，当前能通过带过期 lint 的本地门禁** — `tools/check_reports.py:7-20` — 触发：在已有旧 build 目录中运行门禁。影响：漏报“源已改但报告没重跑/测试类被静默删除”。证据：本次只读运行 `python3 -IB tools/check_reports.py` 输出 `app 90 passed / engine 75 passed / storage 24 passed`，但 `engine/build/reports/lint-results-debug.*` 时间为 16:10，早于 `engine/.../TextDocument.kt` 18:38 的修改；脚本没有时间戳、源文件清单或期望计数（如 90/75/24）比较，也没有拒绝单个 `tests="0"` 空套件。置信度：高。

10. **Markdown 修复的 UI 渲染路径没有自动化断言：新 `TextReader`/`TextMarkdown` 绘制逻辑无单测/仪器断言，公式探针仅判位图非空** — `app/src/main/java/cn/yuegou/app/TextReader.kt`、`TextMarkdown.kt`（新增 `FormulaLine/FormulaCell/MermaidBlock/CodeBlockHeader` 等），测试清单 `app/src/test`、`app/src/androidTest` — 触发：回归检测。影响：公式、表格、Mermaid、提示块、引用、脚注的实际显示/分页/滚动只能靠人工截图证明；`MathRenderDeviceTest.everyDemoFormulaRendersThroughTheAppPipeline` 仅断言 `FormulaCache.render(...) != null` 与 43/34 计数，不验证 `TextReader` 分派或 `TextMarkdown` 布局；`MermaidTest` 仅测解析/布局纯函数。证据：全仓 `grep "MermaidDiagram\|FormulaCell\|MermaidBlock\|CodeBlockHeader\|rawFormula\|formulaGroupFor\|withCallout\|tableAlign"` 在测试目录 0 命中；本次新增测试主要是 `TextMarkdownBlocksTest`/`MathCommandsTest`/`MermaidTest`/`TextPagesTest`。置信度：高（缺测；文档第 86-92 行将部分列为未复测，但未列此覆盖缺口）。

## P3

11. **模拟器脚本不读取 `local.properties` 的 `sdk.dir`，与 README 的“或设置 ANDROID_HOME”说明不一致** — `tools/129-module-tests.sh:7`、`tools/pdf-stage-device.py:26`、`README.md:7` — 触发：按 README 只在 `local.properties` 写 `sdk.dir`、且主机不是默认 macOS SDK 路径（如 Linux）。影响：`129-module-tests.sh`/`pdf-stage-device.py` 找不到 adb，只有 `check-129-apks.py:10-12` 会读 `local.properties`。证据：前两处仅 `ANDROID_HOME` 或 `$HOME/Library/Android/sdk`；README 把 `local.properties` 与 `ANDROID_HOME` 并列为等价准备方式。置信度：高（本地 `local.properties` 恰好是默认路径所以本地仍可工作）。

12. **`check-129-apks.py` 将版本号/versionCode 写死在脚本中，且不检查 `ANDROID_HOME` 未设时的可用性** — `tools/check-129-apks.py:19-24`（`versionName='2.1.1'`、`versionCode='6'`）— 影响：下一次版本升级即使 APK 正确也会被门禁拒绝，需同步改多处（build.gradle、README、脚本、文档）。本地只读运行：无 Java on PATH 时 apksigner 失败；设 JDK 后通过。置信度：高（维护性）。

13. **Markdown 修复记录存在与代码/测试不符的计数与表述** — `docs/v2/Markdown渲染修复记录-1218.md:64`：“大字号：60 组（43 块 × px=90/108）”——实际测试循环为 43×2=86 次（`MathRenderDeviceTest.kt:66-71`）；`:77` “TD 四层布局”——`MermaidTest.kt:405` 断言 demo 节点 `layer = [0,1,2,3,4,4,4]`（5 层）；`:40` 写“AAB”，实际缓存产物为 `.aar`（`~/.gradle/.../jlatexmath-android-0.2.0.aar`）。影响：验收文档数字被引用时会失真。置信度：高。

14. **`docs/开发进度.md:3` 文档头仍写“2026-12-15 · 适用于 Android v2.1”，而正文/当前版本已是 2026-12-18 v2.1.1** — 位置 `docs/开发进度.md:3` — 影响：读者对适用版本/日期产生歧义；结合 P1-3 的 stale A09，容易误读当前状态。证据：同文件 5 行写 v2.1.1（6）/2026-12-18，build.gradle versionName 2.1.1。置信度：高。

15. **JLaTeXMath Android 0.2.0 很旧且为 GPLv2；仓库仅见 Lucide/DroidSansFallback 两份第三方许可文件，无 jlatexmath/PDFBox/commonmark 等许可说明** — `app/build.gradle.kts:16` — 影响：GPLv2 分发合规风险（源码/二进制发布需相应义务），旧库长期无维护/已知命令缺失（记录第 91 行已承认）。证据：`~/.gradle/.../jlatexmath-android-0.2.0.pom` 的 `<license>GNU General Public License, version 2</license>`；`git ls-files | grep -i license` 仅两份；未评估升级替代可行性。置信度：中高（许可文本来自 POM/缓存，法律判断未验证）。

16. **`tools/ci-emulator.sh:4` 在 `set -u` 下直接展开 `$GITHUB_ACTIONS`/`$1`，本地或缺少参数时不会给出预期的防护提示而是 unbound variable** — 位置 `tools/ci-emulator.sh:3-4` — 影响：误用脚本时错误信息不可诊断；在 CI 环境内 `GITHUB_ACTIONS=true`、矩阵总传 `$1`，不影响远端主路径。置信度：中（按 bash `set -u` 语义）。

## 已核对但未列为缺陷（避免误报）

- 本地 `python3 -B -m unittest discover -s tools` 19/19 通过；`check_reports.py` 对当前 90/75/24 通过；设 JDK 路径后 `check-129-apks.py` 对当前 Debug(`db935…`)/Release(`1ad4…`) 通过。
- 当前 JVM 用例数 `app 90 / engine 75 / storage 24`、0 fail/error/skip，与 `docs/开发进度.md:7`、`测试日志:222` 一致；`MathCommands` 1007 项、`Mermaid.kt` 1499 行、`MathCommandsTest` 8 例、`MermaidTest` 27 例与记录一致；`docs/md演示.md` 与 `app/src/androidTest/assets/md-demo.md` MD5 均为 `4cfcde02…`；截图 63 张（43 formula + 19 section + 1 末段）与记录一致。
- `gradle-wrapper.jar` SHA-256 与 workflow 的 `497c8c…` 一致；AGP 9.5.3 / Gradle 9.6.0 / Kotlin 2.2.10 / JDK 25 本地与 CI build job 均实际成功；工作流 build job 的 build/lint/JVM/未签名 Release/artifact 上传在当前 main 运行 `50263396756` 中成功。
- 无源码 TODO/FIXME（仅 `v21-matrix.py:91` 的模板字符串误命中）；根 `.DS_Store` 已被 `.gitignore` 忽略且未入库，无构建影响。
- `app` Manifest 的 `allowBackup=false`、无存储权限、仅 INTERNET、debug-only Provider 边界与 `check-129-apks.py` 断言相符；Release 保持未签名，与 README 一致。

## 未验证 / 无法在本次只读审查中确认

- 根因修复后的 CI 行为（未改脚本、未重跑 CI）；AVD 根因归因于 `XDG_CONFIG_HOME` 属高概率推断，需在 runner 上确认 `avdmanager` 的实际写入路径。
- `commonmark 0.27.1` 相对 0.25.0 的二进制/行为兼容性（未做升级测试）。
- Android 12+ 厂商 D2D 实际行为、GPL 合规为外部平台/法律事实，未实测/未取得法务意见。
