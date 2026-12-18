# Markdown 渲染修复记录（2026-12-18，v2.1.1）

范围：`docs/md演示.md` 全 9 章（623 段）的实际渲染；不改原文、不硬编码文档内容、不新增依赖、不 commit/push。

## 1. 环境与候选包

- 设备：华为 DVC-AN20（Android 10 / API 29），1080×2400，480 dpi。
- 原装版本：v2.1(5)；最终覆盖安装：v2.1.1(6) Debug（同 Debug 签名，`adb -d install -r` 成功，`versionCode=6`）。
- 最终 APK：`app/build/outputs/apk/debug/app-debug.apk`；SHA-256 `db9353376281b1bbbe59e947bac705cbf442b0f5be61bc91698ffef3ee0b135e`（25,960,350 B）。
- 数据：原有书架、md演示.md 条目与笔记记录保留；验证期间产生的临时跳转未清库。验证结束已用「从这里继续读」+ 返回书架把续读位置恢复为原来的**第 575 段**（期间曾到 588）。
- 演示文档摘要未变：`docs/md演示.md` MD5 `4cfcde0208b62f271fa776159a9ad69f`；测试资产副本同摘要。

## 2. 修改清单

### engine
- `engine/src/main/java/cn/yuegou/engine/TextDocument.kt`
  - `ReadLine` 增加结构字段：`quote`、`rule`、`bullet`、`ordered`、`task`、`callout/calloutHeader`、`footnote`；`InlineMark.Kind` 增加 `FOOTNOTE/SUB/SUP`，新增 `CalloutKind`。
  - `markdown()` 现会隐藏：多层 `>` 引用标记、`> [!NOTE|TIP|WARNING|IMPORTANT|CAUTION|DANGER]` 标题、分隔线（`---`/`***`/`___`）、无序列表标记与缩进、有序列表缩进、任务列表 `[x]/[ ]`、脚注定义 `[^1]:` 前缀、脚注引用方括号（显示上标数字）与 `\*`/`\#` 等已有转义、图片 `![alt](url)` 语法（保留 alt 与源偏移）。HTML `<sub>…</sub>`/`<sup>…</sup>` 转为 `SUB/SUP` 标记（其他未知 HTML 保留原文）。
  - 所有隐藏字符仍经 `offsets` 映射回源位置，`line.source()`/`line.display()`、选文、搜索与笔记锚点语义保持。

### app
- `app/src/main/java/cn/yuegou/app/TextPages.kt`
  - `TextBlock.project(TABLE)` 改走 `TextDocument.markdown().copy(horizontal=true)`（修复表格单元格无 MATH marks 的根因）；TXT 仍不解析 Markdown。
  - `ParagraphModel` 增加 `mathEnd`、`mermaidGroup/mermaid`、`fenceLanguage/fenceEnd`、`tableAlign`；容量计入 model 预算。
  - 调用 `withCallout` 把 `> [!TYPE]` 类型传播到后续连续引用行；解析表格对齐行 `:---:`；扩展代码关键字集合（Python/Go/Bash 等）；解析围栏语言、mermaid 整段源码与组结束页。
- `app/src/main/java/cn/yuegou/app/TextReader.kt`
  - `Paragraph` 按块分派：分隔线 → 围栏/代码头/Mermaid → 提示块标题 → 表格 → 公式 → 脚注定义 → 列表/任务列表 → 引用/提示块正文。
  - 引用按层缩进+左边线+背景；提示块按 NOTE/TIP/WARNING/IMPORTANT 等给标题、配色与左边线；任务列表为只读 Canvas 复选框（2 勾 5 未勾）；无序列表为圆点（嵌套 `◦`）、有序列表保留编号并按层缩进；脚注定义加 `[1]` 标签。
  - 代码围栏不显示 ` ```python ` 等围栏文本，改为语言标签 + 「复制代码」；代码行保留等宽/缩进/关键字高亮/逐行横滑。
  - 页面跳转/书签/搜索命中：若目标在块级公式组起始页，仍渲染公式；若目标在公式组中间页，在 IO 中先探测组并设置 `rawFormula=group`，再滚动，整组显示源码，避免首行 `$$` + 其余行折叠，也避免滚动后高度变化导致落点偏移。新跳转清除上一组的源码揭示状态。
  - Mermaid 围栏：组内仅起始页绘制图，其余页折叠；目标/选区落在组内时整组回退源码行（不丢失命中）；`fenceEnd` 解析。
  - `SelectableLine` 增加 `fillWidth`（表格单元格对齐）；调整 DisposableEffect key；`formulaGroupFor` 新方法。
- `app/src/main/java/cn/yuegou/app/TextMarkdown.kt`
  - 公式白名单改用 `allowedFormulaCommands`（见新文件）；`prepareFormula()` 在渲染前把 `\tag{…}`/`\tag*{…}` 剥离并追加 `\qquad (1)`，同时忽略 `\nonumber/\notag/\label{…}`；`FormulaCache` 保留 2 MiB 预算/4096×2048 上限，当大字号公式超标时按 `remaining` 等比缩小后重绘，而不是直接回退源码。
  - 块级公式改为 `Box(horizontalScroll){ Image(精确 dp 尺寸) }`，修复宽公式（B21/B23/B27/B36 等）被占位约束裁切的问题；行内公式仍走 inline placeholder。
  - 表格：表头加粗+底色、按 delimiter row 应用左/中/右对齐、统一 148dp 列宽（保留共享横滑）、含 `$…$` 的单元格用 `FormulaCell` 渲染（Box 保留单元格边框/宽度），其余单元格沿用可选中的 `SelectableLine`。
  - 新增 `CodeBlockHeader`、`MermaidBlock`（图或整段源码回退+复制）、`FormulaCell`；公式点击关闭默认 indication，避免跳转后残留灰色焦点状态层。
  - 脚注引用点击仍走 `#^1` → 脚注定义定位。
- 新文件
  - `app/src/main/java/cn/yuegou/app/MathCommands.kt`：`allowedFormulaCommands`（1007 项）与 `isAllowedFormulaCommand`；由 JLaTeXMath 0.2.0 AAR 的 PredefMacros/PredefinedCommands/TeXSymbols/TeXFormulaSettings 及旧白名单并集生成，显式排除 `jlmDynamic/jlmExternalFont/jlmXML/includegraphics/newcommand/...` 等；`tag` 为预处理放行。
  - `app/src/main/java/cn/yuegou/app/Mermaid.kt`（1499 行）+ `MermaidTest.kt`：离线 flowchart 解析/简化 Sugiyama 布局/Canvas 绘制；方向 TD/TB/LR/RL/BT、常见节点形状、实线/虚线/粗线箭头、`|label|`、链式、`&`、注释、实体等；不支持/超限语法返回 null 回退源码；宽图内置横向滚动；颜色取 `MaterialTheme.colorScheme`。
  - `app/src/androidTest/java/cn/yuegou/app/MathRenderDeviceTest.kt` + `app/src/androidTest/assets/md-demo.md`：设备侧公式管线探针（非 UI 自动化；不操作用户库）。
- 测试
  - `engine/src/test/java/cn/yuegou/engine/TextMarkdownBlocksTest.kt`（新增；引用/提示块/列表/任务/分隔线/脚注/HTML/图片/坐标映射）。
  - `engine/.../TextDocumentTest.kt`：图片用例改为「语法隐藏、alt 保留、源 URL 只在 IMAGE mark 中、搜索不再命中 URL」；原链接/转义/偏移断言不变。
  - `app/src/test/java/cn/yuegou/app/TextPagesTest.kt`：新增 TABLE 投影 MATH marks 与源偏移用例。
  - `app/src/test/java/cn/yuegou/app/MathCommandsTest.kt`（8 例）、`MermaidTest.kt`（27 例）。

## 3. 验证结果

### 3.1 JVM
`./gradlew :app:testDebugUnitTest :engine:testDebugUnitTest :storage:testDebugUnitTest`：**BUILD SUCCESSFUL**。
- app 90/90，engine 75/75，storage 24/24（共 189，0 fail / 0 error / 0 skipped）。
- 结果目录：`app/build/test-results/testDebugUnitTest`、`engine/...`、`storage/...`。

### 3.2 设备公式探针（App 实际管线：白名单 → `\tag` 预处理 → JLaTeXMath → Bitmap）
`adb shell am instrument -w -e class cn.yuegou.app.MathRenderDeviceTest cn.yuegou.app.test/androidx.test.runner.AndroidJUnitRunner` → **OK (1 test)**。
报告 `build/reports/md-render-1218/math-probe.txt`：
```
blocks=43 inline=34 failures=0 largeFailures=0
tag=e^{i\pi}+1=0\qquad (1)
```
- 43 个块级公式 + 34 处行内公式（含表格内 20 处）全部经 App 管线生成位图，0 失败。
- 大字号：86 组（43 块 × px=90 与 px=108 两种等效字号）全部成功（超预算时等比缩小，不回退源码）。

### 3.3 真机逐节截图验收
截图目录 `build/reports/md-render-1218/shots/`（63 张，均来自最终包；部分带底部「临时查阅」横幅属正常跳转态，最后已恢复续读并回书架）。

- `formula_<起始页>.png` × 43：`15 40 47 55 73 92 100 106 116 130 137 147 163 167 184 196 206 216 224 260 272 285 294 312 356 364 376 426 430 436 440 444 449 456 463 468 477 482 489 497 508 517 522`。每页跳转后以界面底部「第 N 段」校验实际落点；43/43 通过。
  - 此前白名单拦截的 8 个全部渲染：B9（vdots）、B10（mid）、B18（underset+argmin）、B21（boxed+top）、B33（tag → `(1)`）、B36（implies/iff/land/lor）、B42（underbrace）、B43（overbrace）。
  - B4 三矩阵、B12 两行 aligned、B15 cases、B23 MultiHead、B24 sin/cos、B41 六种重音、B39/B40 矩阵/行列式等全部为位图；分页跳转至起始页也不再退化为 `$$`。
  - 跳转至组中间页（实测 56）：整组显示源码、目标可见（不再“一行源码+其余折叠”）；再跳转他页后恢复渲染。
- `section_<页>.png` × 19：`1 26 30 175 233 237 331 339 386 397 409 528 540 548 555 559 566 574 588`；另 `section_592_to_623.png`（末段最大滚动窗口）。
  - 第 1–2 章：H1/H2/H3 层级、引用无 `>`、关键词斜体、列表圆点/编号/嵌套、9 条分隔线（无 `---` 文本）、行内公式与块公式。（22:10 复核：当时第 21–24 行含行内公式的列表项实际没有圆点/缩进，已在 §4 修复并复验。）
  - 表 1（175–180，3 列 6 行，8 个公式格）、表 2（331–335，3 列 5 行，6 个公式格）、表 3（386–393，2 列 8 行，6 个公式格）均正常：表头加粗+底色、`:---:` 等对齐、公式格有边框并保留 148dp 列宽；横向滑动三列同步。
  - 代码块：python（237）、go（409）、bash（606，见 section_588 底部）：不显示围栏，语言标签 + 复制代码，缩进/等宽/关键字高亮；Go `json:"model"` 等长行可横滑到行尾。
  - Mermaid（397–405）：7 节点 6 边、TD 五层布局、3 条出边扇形；横滑可见 `KV Cache Manager`；无围栏/源码外露。
  - 第 7 章：7 个只读复选框（2 勾 5 未勾），5 个有序项。
  - 第 8 章：三级引用逐层缩进+左边线；NOTE/TIP/WARNING/IMPORTANT 四种提示块（说明/提示/警告/重要）配色与标题；HTML `H₂O`、`mc²`；脚注上标 `1` 与定义行 `[1] Vaswani…`；图片显示 alt「示例图片」+ 图示（800×400，无 `![…](…)` 语法）；转义 `\*…\*`、`\#` 与行内代码正确。
  - 第 9 章：H2、正文、粗体、斜体完整。
- 交互：B23 右端（`…W^O`）横滑可见；表格横滑同步；Mermaid 与 Go 代码行横滑可见；代码围栏/表格/公式/流程图未被误伤。
- 恢复：使用第 575 段「从这里继续读」+ 返回书架后，书架显示「第 575 段」，与验证前一致。

### 3.4 未复测 / 限制

- 未运行 `connectedDebugAndroidTest` 全套（避免在用户真机跑会改数据的仪器用例）；`TextReadingDeviceTest.shortBackScroll…` 等既有仪器用例未在本轮复跑，仅按代码路径保留其 `target` 组内源码/`layouts[152]` 语义并做了手工对应用例（56 页）。
- 未在真机逐项复测：深色主题、横屏/分屏、200% 系统字号的实际观感（大字号仅设备探针验证 43 个块公式均可生成位图且等比缩小）；未测性能指标。
- 远程图片本次显示的是此前已缓存文件；未清缓存/断网重测「下载图片」按钮流程（该机制未改，仍仅点击触发，不自动联网）。
- 点击公式后仍进入源码态，原地再次点击不会切回图形；跳转到其他位置或重开文档后恢复图形（已用新跳转重置 `rawFormula`）。Mermaid 无独立“查看源码”切换入口：仅解析失败/目标命中时回退源码，正常显示时未提供复制源码按钮。
- 代码块横滑是逐行（非整块同步）；语法高亮为关键字加粗（语言相关关键字已扩充），未做字符串/注释配色。
- JLaTeXMath 0.2.0 不支持的命令（如 `\cancel`、`\color`、`\eqref` 等）仍会回退原文；`\tag` 采用公式尾部 `\qquad (1)` 显示，不是右对齐编号。Mermaid 不支持语法（subgraph/classDef 等）回退完整源码。
- 200% 字号下大公式按内存预算（2 MiB）等比缩小，可完整显示但字号小于请求值。


## 4. 追加修复（2026-12-18 22:10–22:20，全盘审查后的首批 P1）

针对全盘只读审查的首批 P1，本批改动（均未提交）：

- **P1-1 行内公式吞结构前缀**：`TextReader.Paragraph` 抽出统一 `drawContent`，在 bullet/task/footnote/quote 包装内渲染 `FormulaLine`；`md演示` 第 21–24 行恢复圆点/缩进。Pixel_6_API_36 模拟器实测通过（`build/reports/md-render-1218/batch2/emulator_p1_list_bullets.png`）。
- **P1-2 Mermaid 组内回退源码**：`TextPages.load` 为 Mermaid 组所有页写入 `fenceEnd`；跳到 398 后显示 `flowchart TD` 等源码行（`emulator_mermaid398_source.png`）。
- **P1-7 离线下载 SSRF**：`checkedAddress` 拒绝 loopback/私网/链路本地/IPv6 ULA 等字面 host；OkHttp `Dns` 对实际解析结果逐地址校验（含重定向）。`OfflineTest` 新增 10 个私有地址拒绝用例。
- **P1-8 进程死亡丢分享/VIEW**：`Inbox.receiveLaunch` 按 ViewModel 生命周期只消费一次 + `MainActivity.onNewIntent` 调 `setIntent`；模拟器 `am kill` 后新 SEND 文本可弹出“添加网址”对话框（`emulator_after_kill_send_dialog.png`）。
- **P1.5 快项**：`rawFormula` 在 pending 目标变化与 `resume()` 时按目标组重置（jump 56 源码 → 返回 → jump 55 恢复矩阵图：`emulator_formula_reset_55.png`）；`sharedLinks` 去尾随句读并保留成对括号（`LibraryV2Test` 新增 3 例）；分类名大小写冲突改为 NOCASE 查询/复用已有分类并给明确提示；`打开原链接` 改用 `checkedAddress` 校验。
- 顺带刷新：三模块 `lintDebug` 通过（app 22:17 / engine 22:15 / storage 22:16）；`assembleRelease` 重新生成（22:17）。本批 Debug SHA-256 `fd844094d73d1bf8a3065397514762ad28a1cb7f3d0f9d1c7c43f64a7e4b7f7b`；App JVM 92（+2）、engine 75、storage 24 全部通过。

**本批验证补充（Pixel_6_API_36 模拟器）**：页面 1 列表圆点、56/55 源码复位、398 Mermaid 源码、`am kill` + SEND 恢复、SEND 文本 `见 (https://example.org/a)。` 解析为 `https://example.org/a`、离线保存 `http://127.0.0.1/x` 提示“网址或重定向不安全”（`batch2/emulator_ssrf_blocked.png`）；另抽检 449（tag/逻辑/矩阵/花括号）、522、175（三个表）、397（Mermaid 图）、528（任务）、566/574（引用/提示块）、588（无缓存图片显示「下载图片」，不自动联网）、606（bash）、237（python）均正常。截图见 `build/reports/md-render-1218/batch2/`。

**华为 DVC-AN20 真机复测（22:29–22:36，Android 10/API 29）**：`adb -d install -r` 覆盖成功（同 Debug 签名、versionCode 6，lastUpdateTime 22:29:56；设备拉回 APK SHA-256 与候选一致 `fd844094…`，原书架仅 `md演示.md` 保留）。结果：① 跳 1：UI dump 有 4 个 `•`，`$x$：输入数据` 等四行恢复圆点/缩进（`huawei_p1_list_bullets.png`）；② 跳 398：dump 出现 `flowchart TD` 等源码行、临时横幅第 398 段（`huawei_398_mermaid_source.png`）；③ 跳 56：dump 含 `\begin{bmatrix}` → 返回 → 跳 55：不含 bmatrix、矩阵图正常（`huawei_55_formula_after_reset.png`）；④ HOME → `am kill` → SEND 文本 `见 (https://example.org/a)。`：弹出「添加网址」，网址字段为 `https://example.org/a`（`huawei_after_kill_send.png`），随后点「取消添加网址」未保存、书架未新增条目；⑤ logcat 无 FATAL/ANR；⑥ 结束前跳 575 →「从这里继续读」→ 返回书架，书架显示第 575 段（`huawei_shelf_restored_575.png`），再开/再退仍为 575。真机未跑 SSRF 保存（避免向真实书架写入测试链接），该 UI 流程只在模拟器验证；分类大小写仍只有 SQL/代码校验。

**23:45 后续**：审查遗留的 Markdown-P1-3（块级公式绕过 selection/extending）已修并华为真机复验：跨段扩选整组回退源码且可高亮，搜索命中公式组起始页（`$$` 第 55 段）整组源码可见；详见 `docs/v2/测试日志-v2.1.md` 23:50 条与 `docs/v2/待修清单-1218.md` A1。

**待查观察**：安装后首启时书架显示第 606 段（上一轮结束时曾恢复为第 575 段，见 §3）；本轮未改进度写入逻辑，原因未定位，结束前已通过 575 →「从这里继续读」恢复并复验。若再次出现，优先查临时跳转/返回与 `commit()` 写入竞态。

**本批未做/未验**：分类大小写未 UI 实测；P1-3/4/5/6/10、P1-9（AVD/ReadingLayoutTest）及其余 P2/P3 未修；未提交/推送。
