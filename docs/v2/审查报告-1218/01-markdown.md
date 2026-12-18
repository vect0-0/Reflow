# Reflow v2.1.1 · Markdown / 文本管线 独立审查（只读）

- 工作目录：`/Users/vect/work/android/Reflow`；基线 `c87e83b` + 未提交工作树（`git diff` 核对过 TextDocument / TextPages / TextReader / TextMarkdown / 测试 / 文档）。
- 方式：只读代码 + 对照 `docs/v2/需求总纲.md`、`docs/v2/Markdown渲染修复记录-1218.md` 与 `build/reports/md-render-1218/shots/` 已有截图；未构建、未安装、未跑设备、未改仓库。
- 置信度：H=代码路径直接可证（或已有截图佐证）；M=代码路径明确但需真机/交互确认；L=仅静态推断、未验证。
- **P0：本次范围内未确认 P0**（未发现可证的崩溃/数据丢失/主链完全不可用）。

---

## P1

### P1-1 行内公式把列表/提示块/引用/脚注/图片行整行“吞掉结构” —— 演示文档 4 个列表圆点已实际消失（H，截图已证）
- 位置：`TextReader.kt:909-911`（公式分支）先于 `TextReader.kt:913-922`（脚注）、`924-936`（项目符号/任务框）、`938-957`（引用/提示块）；隐藏标记来源 `TextDocument.kt:254-270`。
- 触发：`- $x$：输入数据` 这类“带行内公式的结构行”，在 `target==null && selection.collapsed && !extending` 的正常阅读态命中 `inlineMath` 分支后由 `FormulaLine` 直接 `return`。`FormulaLine` 的返回值/绘制不含项目符号、缩进、引用底/左边线、提示块配色、脚注 `[1]` 标签，也不调用 `ParagraphPictures`。
- 实际影响：`docs/md演示.md:21-24` 的 4 个列表项在真机截图中**无圆点、无 12dp 缩进**（`build/reports/md-render-1218/shots/section_1.png`：`x : 输入数据` 等与正文左齐）；一旦开始选文（`selection` 非折叠）条件不成立，圆点/缩进又突然出现，造成行高跳动。同类：`> …$…$` 提示块正文丢底色/竖线，`> - $x$`、`[^1]: …$…$` 丢脚注标签，带公式的图片行丢图片（`ParagraphPictures` 未调用）。
- 证据：`if ((blockMath || inlineMath) && (...) && FormulaLine(...)) return`（TextReader.kt:909-911）位于 bullet/quote 分支之前；`md演示.md:21-24` 与 `section_1.png` 直接矛盾于修复记录“列表圆点/编号/嵌套已验证”。

### P1-2 Mermaid 组内目标/选区永远无法回退到源码：`fenceEnd` 只在起始围栏行赋值，且起始行回退也只画标题条（H）
- 位置：`TextPages.kt:159-179`（`fenceEnd` 仅在 `block.kind == FENCE && page == block.group` 内求值，其他行保持 0）；`TextReader.kt:884-898`（`mermaidSource` 对组内每个 `Paragraph` 都读 `model.fenceEnd`）。
- 触发：搜索命中/书签/「跳转到段落」/笔记「查看原文」落到 Mermaid 代码块内部页（如演示 397–405 中的 `Client`/`Gateway`，搜索能命中：`TextBlock.project(CODE)` 为原文）。
- 实际影响：内部行 `fenceEnd == 0`，`mermaidSource` 恒 false → 早返回且**该行零高度**；起始行 `mermaidSource` 会变 true，但代码只执行 `CodeBlockHeader`（“mermaid + 复制代码”），源码行从不显示 → 定位页空白。若零高度的目标项不被 LazyColumn 计入 `visibleItemsInfo`（未在真机验证，M），`LaunchedEffect`（TextReader.kt:436-453）的 `snapshotFlow{...visibleItemsInfo.any{index==...}}` 永不发射，`pending` 卡住、`canResume` 为 false。选区跨入 Mermaid 时同样对内部行失效（`selected.page <= model.fenceEnd` 为 false）。修复记录中“目标/选区落在组内时整组回退源码行（不丢失命中）”与代码不符。

### P1-3 块级公式绕过了 `selection/extending/target` 条件：跨段选文不再回退源码，引用静默夹带原始 LaTeX，公式行无高亮（H）
- 位置：`TextReader.kt:909-911`；对照 HEAD 旧条件 `target == null && selection.collapsed && !s.extending && line.marks.none{ LINK } && (block.kind==MATH || inlineMath)`。
- 触发：先在一段正文选字 → “跨段扩选” → 拖到公式块之后；或长按扩选跨过 `$$…$$` 块。
- 实际影响：新条件 `blockMath || (...)` 使块公式在 `selection != null`/`extending` 时仍走 `FormulaLine`——整组只渲染图片（起始页）或零高度（其余页），不再显示并被标亮的源码；`ReadingText.note()`（TextReader.kt:282-289）经 `TextDocument.selection`（TextDocument.kt:146-160）把中间页的 `l.text`（MATH 投影=原始 `$$`/LaTeX 行）拼进 quote，用户没看见的源码被存进高亮/笔记。搜索命中的高亮在公式行上也丢失（仅当命中组中间页时靠 `rawFormula` 补救，见 P2-1）。
- 证据：旧行为把公式行当源码文本交给 `SelectableLine` 并可高亮；新代码 `blockMath` 短路了这层保护。

---

## P2

### P2-1 `rawFormula` 只在“新目标跳转”时重置，返回/关闭搜索/「从这里继续读」不清除，公式长期停留在源码态（H）
- 位置：`TextReader.kt:428-433`（唯一重置点）；对照 `251-255`（endSearch/restore）、`269-280`（resume，仅 `revealFormulaSource`）、`377-383`（close 的 origin 分支只改 pending/target）。
- 触发：搜索命中/书签跳进某公式组中间页 → `rawFormula=group`；随后按返回、关闭搜索、「从这里继续读」（当前位置不在该公式组），或 `restore(previous)`。
- 影响：该公式组此后一直显示原始源码，直到下一次 `where == s.target` 的跳转或重开，普通滚动不会恢复图形；与修复记录“跳转到其他位置或重开文档后恢复图形（已用新跳转重置 rawFormula）”不符。HEAD 中 rawFormula 只由点击设置、同样无清除，所以这是“修复不完整”，不是新引入。

### P2-2 表格公式单元格无视 `target`/`selection`：搜索命中不可见，公式格不可选文/高亮（H）
- 位置：`TextMarkdown.kt:269-274`（`FormulaCell` 命中后直接 `continue`，不传 selection/target）；`FormulaCell` 只从 `styled` 取周边文本、用 placeholder 替换整段数学（`349-368`）；对照旧代码所有单元格均为 `SelectableLine`，`styled` 里的 target/高亮可见。
- 触发：搜索 `frac`/`tanh` 等落在表格公式源码（`TextBlock.project(TABLE)` 保留 `$…$`），点结果跳表；或点击表内公式单元格。
- 影响：`target` 的 SpanStyle 落在数学 span 内被 placeholder 丢弃 → 跳转后看不到命中；公式格无法长按选文/高亮/记笔记，旧版高亮也丢失（v2.1 表格是原文可选）。表格外行内公式在 target 非空时仍走 `SelectableLine`，所以问题只在表格路径。

### P2-3 表格各行单元格高度不齐、边框错位（公式格放大后暴露；M，截图已证）
- 位置：`TextMarkdown.kt:252`（`Row(...horizontalScroll)` 默认 `Alignment.Top`）与 `266-268`（每个 cell 各自 `width(148.dp).border(...).padding(8.dp)`，无 `IntrinsicSize.Min`/等高约束）。
- 触发：含块高不同的单元格（如 `section_175.png` 的 `Sigmoid` vs 分式格；`section_331.png` 的 `Self-Attention` vs `O(nd^2)`、`Restricted Attention` 换行）。
- 影响：表头/各列边框在不同 y 处断开，看起来像错行；旧代码同为 Top 对齐但当时公式是一条源码文本、行高差小；新 `FormulaCell` 明显放大。属观感/可读性缺陷，非数据错误。

### P2-4 表格单元格的转义竖线 `\|` 投影后失去反斜杠，`TableRow` 又按它切列 → 多出一列，对齐错位（H，演示未触发）
- 位置：`TextDocument.kt:355-365`（Text 节点把 `\|` 的 `\` 置 hidden，得到 `|`）；`TextMarkdown.kt:253`（`text[it]=='|' && text[it-1] != '\\'` 在投影后的 `text` 上判断，此时已无 `\`）。
- 触发：`| a \| b | c |`（GFM 规定的单元格内字面竖线写法）。
- 影响：该格被拆成两格，`column` 与 `model.tableAlign`（`tableAlignments` 用原始 `row` 计列）错位；后续列对齐全部偏移。`\|` 在 `$…$` 内因没有 Text 节点不受影响。单测 `TextPagesTest` 只测未转义竖线，覆盖不到。

### P2-5 Callout 类型回填有 64 行硬上限，且每行最多回溯 64 次并重新做 markdown 投影（H 代码 / 性能为 M）
- 位置：`TextPages.kt:117-130`（`while (p >= 1 && steps < 64)`，每步 `block.project(format)`）；`182-183` 对每个 `quote>0 && callout==null` 的引用行调用。
- 触发：`> [!NOTE]` 后正文超过约 64 行；或普通长引用块（无 callout）有很多行。
- 影响：超过上限的正文行丢失 callout 配色/标题语义（只按普通引用渲染）；加载 N 行引用要 `O(N*64)` 次 `TextDocument.markdown`（含 commonmark 解析），可能造成首屏/快滑解析抖动。演示中最长 callout 仅 1 行，未暴露。

### P2-6 引用块/提示块中的列表项失去引用（callout）背景、左边线；有序列表在引用中丢缩进（H）
- 位置：`TextReader.kt:924-936`（`line.bullet > 0 || line.task != null` 分支先于 `938-957` 的 quote/callout 分支，且该分支完全不看 `line.quote`/`line.callout`）；`941-946`（`quoteDepth > 0` 优先于 `line.ordered`）。
- 触发：`> - 项`、`> [!NOTE]\n> - 项`、`> 1. 项`。
- 影响：列表项脱离引用框，视觉上“走出”提示块；有序列表在引用中丢层级缩进。演示的引述/提示块都是单行纯文本，未覆盖。

### P2-7 搜索命中落在“结构行”上无法揭示：围栏语言行/结束围栏行、单行 `$$…$$` 或公式组起始行（H）
- 位置：`TextBlock.project`（`TextPages.kt:44-51`）对 FENCE 返回原文 `"```lang"`，搜索会命中语言/围栏；新渲染 `TextReader.kt:889-897` 把起始围栏只画成 `CodeBlockHeader`、结束围栏直接隐藏 → 命中无高亮甚至空白页。另 `TextReader.kt:263-267`：`formulaGroupFor` 要求 `group in 1 until page`，对 `group == page`（单行 `$$x$$` 块、或命中 `$$` 行）返回 0，`rawFormula=-1`，`FormulaLine` 直接画图片且忽略 target → 命中不可见。
- 触发：演示搜 `mermaid`/`python`，或任意文档搜 `$$`；单行 display 公式（标准写法，演示 43 个块全是多行、恰好没有）搜公式内容。
- 影响：结果列表有命中、跳转后页面上看不到命中位置；`rawFormula` 只救“组中间页”。

### P2-8 搜索词无长度上限：大段粘贴会按查询长度分配 3 个 `IntArray`，可 OOM/长时间扫描（H 代码，未实测；既有）
- 位置：`TextSearch.kt:115,121`（`OutlinedTextField.onValueChange = s::changeQuery` 不截断）；`TextDocument.kt:166-170`（`IntArray(needle.length)` ×3 的 KMP 前缀表）。
- 触发：把大段文本（如 10MB）粘进书内搜索框。
- 影响：约 12×查询长度字节的额外数组（10MB→≈120MB）+ KMP 预计算，低内存设备可能 OOM；既无 `maxLength` 也没有在 `scan` 前拒绝超长查询。`TextSearch.kt:49` 的 `delay(80)` 只推迟、不限制。

### P2-9 新增 Compose 渲染分支几乎没有自动化覆盖，且文档结论与截图不一致（H）
- 位置：`TextPagesTest` 只新增表格投影 1 例；`engine` 的 `TextMarkdownBlocksTest` 只测 `TextDocument` 纯函数；`TextReadingDeviceTest` 没有列表+公式、引用内列表、表格公式、callout 64 行、Mermaid 目标回退用例。
- 影响：P1-1（截图已现形）、P1-2/3、P2-2/4/6 都是无测试守卫的纯组合/状态回归，本轮 JVM 全绿仍全部带病；`docs/开发进度.md` 与修复记录“列表圆点…已验证”“Mermaid 目标回退源码”与 `section_1.png`/代码相反。建议把这几类补成可复现用例并把记录改成实测口径。

---

## P3

### P3-1 `FormulaCache` 命中但超 `remaining` 时直接 `null`，新增的“超预算缩放”只对未命中生效（H，既有逻辑+本次修复缺口）
- 位置：`TextMarkdown.kt:407`（`get(key)?.let { return it.takeIf { bmp -> bmp.allocationByteCount <= remaining } }`）；缩放仅在 `419-429`。
- 触发：同一公式先在一个行/格单独缓存为较大位图（`remaining≈2MiB`），之后又出现在多公式行（`remaining` 已被前一个扣减）或更小预算处；同一行第二/第三个大公式在大字号下（`remaining` 减少）命中大缓存。
- 影响：返回 null → 调用方 `?: return emptyList()`（334-341、462-470）令整行/整格回退原始源码，未能进入缩放分支；字号 200% 时更可能命中（未实测具体公式）。

### P3-2 缩放后的位图以原 `FormulaKey(px,…)` 缓存：同 key 首次被压小后，之后永远偏小（H 代码，M 影响）
- 位置：`TextMarkdown.kt:423-426,434`（`size` 缩小、`put(key,it)` 仍用原 key）；`406-439`。
- 触发：某公式首次渲染时 `remaining` 偏低（多公式行的后项、公式格第二项）或大字号触发缩放。
- 影响：缓存命中无法区分“按请求字号渲染”与“为预算缩小”；之后同一字号在预算充足处也拿小图。与修复记录“200% 字号大公式等比缩小”一致，但未说明持久化到 LRU。

### P3-3 Mermaid 源码组装的边界：忽略 `continues` 加 `\n`、64KB 截断不告知、`fenceEnd` 只扫 1024 页（H，演示未触发）
- 位置：`TextPages.kt:162`（只扫 `page+1024`）、`171-176`（`code.append(part.text).append('\n')` 不看 `part.continues`；`code.length > 64*1024` 直接 break）。
- 影响：围栏内单行 >4096 字符被切块时会插入伪换行，Mermaid 解析/标签被破坏或回退源码时源码被改写；>64KB 的 mermaid 回退只显示截断的前段（后段行永远隐藏）；fence 超过 1024 页时 `fenceEnd` 偏小影响定位回退。

### P3-4 未闭合/不平衡的 `<sub>`/`<sup>` 会吞掉标记但不给样式（H）
- 位置：`TextDocument.kt:337-354`（开标签立即 `hidden.fill(true,a,b)`，只有匹配到闭标签才 `styles.add`；`htmlOpen.indexOfLast` 遇不匹配嵌套也只移除该同名项）。
- 触发：`H<sub>2O`（漏 `</sub>`）或 `<sub><sup>x</sub></sup>`。
- 影响：可见文本变成 `H2O` 且无下标；标签被隐藏后用户无法察觉原文语法，属于低概率但真实的“静默丢标记”。未在 demo 出现。

### P3-5 引用内标题 / 4 空格缩进 `>` 的 `TextDocument` 与 `TextIndex` 判定不一致（H）
- 位置：`TextDocument.kt:231-233`（`quote>0` 时 `level` 恒 0，`> # 标题` 不识别标题、`#` 原样显示）；`TextDocument.kt:221-229` 只剥 0–3 前导空格，而 `TextIndex.kt:610` 用 `first = 跳过全部空白` 判 `marker == '>'` → `    > 文本` 被分类 QUOTE 但 `line.quote==0`，显示带字面 `>` 且 `TextReader.kt:938` 的 `coerceAtLeast(1)` 仍画引用背景。
- 影响：引述内标题不走标题字号/目录；4 空格缩进引用样式错乱。演示未触发。

### P3-6 `mathEnd` 是死字段；`ParagraphModel.cost` 未计 `tableAlign`（H）
- 位置：`TextPages.kt:26-27,39-41,139-147,200`（全仓无 `mathEnd` 读取点）；`tableAlign` 是新字段但未进 `cost`。
- 影响：死代码/模型容量记账偏差，后续维护容易误以为已有“公式组结束页”信息（其实只有 `mathGroup` 结束判断）。

### P3-7 表格行/公式行不写 `s.layouts[page]`，`position()`/`SelectionTools` 只能退化为行首/行顶（H，既有，新公式路径继续如此）
- 位置：`TextReader.kt:191-195`（`position()` 取不到 layout 时 offset=0）；`724-721`（`lineY` `s.layouts[page] ?: return null`）；`TextMarkdown.kt:276` 的 `SelectableLine` 未传 `onLayout`；`FormulaLine` 的 `Text` 也只有 `ReaderPerf`。
- 影响：首可见行是表格（换行单元格可 2 行）或公式源码行时，续读只能回到行首；选文工具定位不到选区真实 y。旧表格已是如此，不是本次回归。

### P3-8 `copyPlain` 静默吞掉剪贴板异常（H）
- 位置：`TextMarkdown.kt:292-294`（`scope.launch { runCatching { clipboard.setText(...) } }`）；对照 `CodeCopy`（213-235）走 `s.attempt` 会给出错误。
- 触发：Mermaid 源码回退态的「复制代码」写剪贴板失败。
- 影响：无任何提示，用户以为复制成功。

### P3-9 脚注链接点击线性扫描整本书（H，既有性能）
- 位置：`TextMarkdown.kt:180-189`（`(1..s.source.size).asSequence()` 逐页 `s.source[n].text.startsWith("[^target]:")`）；配合 `TextIndex.get` 每页可能触发窗口重扫。
- 影响：在 100MB 文档里点一个脚注引用，可能从第 1 页一直扫到脚注定义页；虽在 IO 且 `ensureActive()`，仍可能长时间“无反应”。可改为在索引/分块阶段记录脚注定义页。

### P3-10 另两个未验证的静态风险（低置信、仅列出供排查，未计入结论）
- `MathCommands.kt:53,66,72,106-110` 白名单放行了 `rule`/`hspace`/`vspace`/`resizebox`/`scalebox`/`rotatebox`/`raisebox`/`definecolor` 等可放大尺寸的命令；当前 `formulaFits` 在 `builder(...).build()` 之后才限制 w/h，极端参数是否在 JLaTeXMath 布局阶段就造成大分配/卡顿未实测（L）。
- `TextDocument.markdown` 的 `MathParser`/`StrikeDelimiter` 等对 100MB 文档的逐行解析成本、以及 big query 的长扫描只在理论上评估，未做基准（任务明确不构建/不测，属未验证项）。

---

## 未验证 / 方法说明

- 未构建、未跑 JVM/仪器测试、未操作设备；"H" 指按当前源码的控制流/数据流与已有截图可以直接推出，不代表真机复现；标 M/L 的需后续实测。
- 已有截图仅覆盖 `docs/md演示.md` 的特定页面（`section_1.png`、`section_175.png`、`section_331.png`、`section_397.png` 等），P1-1/P2-3 用其佐证；其余用例（Mermaid 目标回退、`\|` 表格、选择跨公式、callout>64 行等）为依据代码的推断，未构造复现样本。
- 未审 `TextReadingDeviceTest` 之外的 PDF/storage/构建范围；未重复总纲中已被标为“未验证目标/已知超标”的泛泛性能指标，只列能从代码指出的具体缺陷。
