# 阅构（Reflow）PDF 引擎与文档工具独立审查

审查对象：`/Users/vect/work/android/Reflow` 当前工作树（v2.1.1 源码预发布，HEAD `c87e83b`，含未提交 Markdown 改动；PDF 范围代码与 HEAD 一致）。
方式：严格只读静态代码审查；未构建、未安装、未操作 adb/设备、未改仓库。行号对应当前工作树。未实测项已单独标注。

## P0（数据/崩溃/安全/主链不可用）

本次**未确认到可代码证实的 P0**。已核对受保护 PDF 路径：明文缩略图/预览/搜索缓存对加密文档禁用（`PdfDiskCache.forReading` `PdfDiskCache.kt:32-36`、`Reader.kt:96-107`）；`PdfContentSession` 加密会话不传 cache（`Reader.kt:100-107`）；批注、个人笔记、书签内容在 `Reader.kt:136-165` 与 `PersonalNotes.kt:52-57` 被加密条件阻断；`PdfWorkspace`/`PdfAnnotations.apply` 拒绝加密写入（`PdfWorkspace.kt:65,94,192`、`PdfAnnotations.kt:112-114`）；缩略图与渲染仅内存（`PdfThumbnailLoader.kt`、`PdfView.kt`）；转换入口对加密隐藏（`Reader.kt:769-772,828-834`、`Convert.kt:51,218`）；分享/导出只用 `library.file(book)` 密文（`FileTools.kt:57-70,83-86`）；`PrivatePdfBuffer` 溢出只落 AES-GCM 密文并 `unlink`（`PrivatePdfBuffer.kt:80-118,186-198`）。这些路径未发现绕过。

## P1（功能错误/主链/显著性能）

1. **带 PDF 原批注/表单的文档，reviewPaper 后 PdfView 被换成无磁盘缓存的新视图：页尺寸索引与预览缓存被整体绕过，且整本尺寸测量无法持久化。**
   - 位置：`app/src/main/java/cn/yuegou/app/Reader.kt:96-107,316-333,556-574`；`engine/src/main/java/cn/yuegou/engine/PdfView.kt:325-336,387,464`（`cache != null` 才 warm 才保存 ratio）。
   - 触发：任何含 Reflow 已管理批注（含保存后的高亮/讨论/笔迹）、Widget 表单或 Text reply 的非加密 PDF（`PdfAnnotations.kt:69-98` 的 `changed` 为 true）。首次绘制后 `reviewPaper` 产生 review 临时文件，`paper` 变化 → `key(displayFile)` 重建 PdfView，`v.open(..., if (displayFile == file) disk else null, ...)`（`Reader.kt:573`）传入 **null**。
   - 影响：新视图没有 `PdfView` 的 `warm`（缓存 ratios/预览）路径：不读 `cache.ratios`、不读 `cache.preview`，重新扫描邻页尺寸并重画底图；`measureRemaining` 的 `cache?.saveRatios(ratios)` 对 null 无效，且旧视图被 `dispose()`（`PdfView.kt:1274-1292`）时 `generation++` 使进行中的 `measureRemaining` 中途退出、不会写整本索引。结果：此类（很常见的）文档每次重开都重复测量/重渲染，`缓存失效重建` 与 `复用有效索引` 退化为“只有首轮 5 页的部分索引可命中，后续页永远重测”；与总纲 06“命中时直接复用索引和近期普通 PDF 预览”不符。
   - 证据：上述行；`PdfView.open` 的 `warm = if (page in 1..pages && cache != null) ... else null`。
   - 置信度：高（代码路径确定）；具体毫秒影响未实测。

2. **页面整理对含大纲/标签结构/可选内容等的 PDF 直接拒绝“删除/拆分/合并”。**
   - 位置：`engine/src/main/java/cn/yuegou/engine/WorkshopAssembly.kt:43-60`（`require(!catalog.containsKey("StructTreeRoot"/"OCProperties"/"OutputIntents"/"Threads"/"Collection"/"AA"/"OpenAction"/"Outlines"))`；`58-60` 只允许 Names 仅含 Dests）。
   - 触发：从 PDF 删除任意一页（`selected.size != source.numberOfPages` 会进入多来源分支），或拆分/合并，而 PDF 带书签大纲（Outlines，学术 PDF 极常见）、OCProperties、StructTreeRoot 等。
   - 影响：`buildPdf`/`applyDraft` 抛错，整次“暂存/保存副本”失败，用户无法完成“页面工具支持删除、重排、合并、拆分和提取”（总纲 11）。代码注释说明是为避免悬挂引用，属于安全降级，但没有任何预检/替代路径，直接阻断主链功能；单来源“全部页且仅重排/旋转”才走保留目录的快速分支（`WorkshopAssembly.kt:43-53`）。
   - 置信度：高（代码确定，报错信息可读）；未实机验证具体样本。

3. **普通“临时跳页”立即改写续读点；返回点也不随页面整理映射。**
   - 位置：`app/src/main/java/cn/yuegou/app/Reader.kt:288-294`（`history.jump(...)` 设 `returnPage` 并 `pdf.jump`）、`674-680`（“返回第 p 页”），`app/src/main/java/cn/yuegou/app/PdfReadingState.kt:91-107`（`progress()` 仅过滤 `reference/searchOrigin/markOrigin/editor…`，**没有过滤 `returnPage`**），`Reader.kt:823-826`+`PdfReadingState.kt:95`（整理后不 remap `returnPage`）。
   - 触发：在第 8 页拖动页码滑杆或用目录跳到第 20 页后直接返回书架；或跳页后做页面整理并保存。
   - 影响：(a) `jump` 后的 `PdfView.update → onViewportChanged → state.progress()` 立刻把第 20 页写入 `pdf_positions`；未点“返回第 8 页”就离开时，下次重开停在第 20 页——总纲 05 明确“临时跳转…不能替换续读点，只有『从这里继续读』才接管进度”。(b) `returnPage` 不随重排映射，保存后点“返回第 N 页”可能跳错内容页（同样影响暂存预览中的按钮）。
   - 置信度：中高（代码确定；对“普通跳页是否算临时跳转”的语义解释是依据 `returnPage` 机制与总纲 05）。

4. **页面整理保存时若当前页被删/锚点映射不上，会清掉整条视口锚点并重置裁边。**
   - 位置：`storage/src/main/java/cn/yuegou/storage/WorkingPdfStore.kt:251-260`（`anchor != null && mapping.previous[target-1] == s.position` 才 `savePosition`；否则 `pdf_positions` 已先被 `DELETE`）、`app/src/main/java/cn/yuegou/app/Reader.kt:429-436`（`position == null → crop = PdfRegion.FULL`、`state.viewport = null`）、`app/src/main/java/cn/yuegou/app/PdfWorkspace.kt:153-173`（整理后若原当前页不在新页序，`restage` 返回 1）。
   - 触发：当前在第 5 页（已裁边+放大），整理时删除第 5 页或删掉全部原来源页（`mapping.previous[target-1] != s.position`）。
   - 影响：`target=progress(5)` 选了邻近页，但 `savePosition` 条件为假 → 锚点行被删；重开回到邻近页页首、`crop=FULL`、无缩放。总纲 05/11 要求“重排时同步映射阅读锚点”“重开恢复裁边再定位”；被删当前页可退回最近页，但不应把裁边/缩放也丢掉。同时 `restage` 直接跳第 1 页而不是最近页。
   - 置信度：高（代码路径确定）。

5. **页面整理/旋转只映射了个人笔记的页码，没有映射/重算文字锚点；旋转可能令个人高亮与引文定位失效。**
   - 位置：`storage/src/main/java/cn/yuegou/storage/WorkingPdfStore.kt:274-305`（`remapRows` 对 `personal_notes` 只 `SET page=...`，`start/end/quote` 原样）；`app/src/main/java/cn/yuegou/app/Reader.kt:148-162,845-849`（`PersonalNote.selection` 要求 `selection.text == quote` 且 `prepare` 的 `page` 匹配；不一致时 `personalMarks` 跳过该高亮）；`app/src/main/java/cn/yuegou/app/Notes.kt:48-50`（只按 `page==null` 判断“原页已移除”）。
   - 触发：先给某页做个人高亮/记笔记（`personal_notes` 存的是文字偏移与引文），随后在页面整理里把该页“右转 90°”，保存后重开。
   - 影响：旋转改变了 PDF 页面显示坐标（`WorkshopAssembly.kt:127-136` 修改 `/Rotate`）；`PDFTextStripper` 文本抽取的排序/偏移随之可能变化，且 `Reader` 的 `personalMarks` 用 `start/end` 重新 `select` 并要求 `text == quote`；一旦文字次序或引文文本不再逐字相等，该高亮不再显示、笔记回查给出“无法精确定位引文，已转到原页”/“原文位置已失效”，但页面并没有被删除，记录也未被标为定位失效。即使文本偏移不变，旋转后的选区矩形也不会按新页方向重算，可能画在错误位置。
   - 置信度：中（代码确定“不重算/不重映射”；`PDFTextStripper` 旋转后偏移是否改变未在设备验证，列为未验证项）。

## P2（边缘/易用性）

6. **长按重叠高亮后“选择标记”丢候选，列表退回全书批注；且 `markCandidates` 可为上次残留。**
   - 位置：`app/src/main/java/cn/yuegou/app/Reader.kt:345-355`（`resolve()` 算出 `hits` 只设 `ambiguous`，未设 `markCandidates`）、`637-638`（“选择标记”只 `tool="marks"`）、`817`（`ReviewMarks` 用 `markCandidates==null || id in ...` 过滤）、`379-380`（仅单击路径设置候选）。
   - 触发：长按一段文字，该处有 ≥2 条重叠高亮（或同一句多次标记）。
   - 影响：进入“全部批注”且可能是整本书的全部标记，而不是当前相交的几条；若此前单击过别的重叠区，则还会按旧候选过滤，列出并不重叠的旧标记，用户无法可靠定位当前这一处。总纲 10 要求“同一句的不同标记可独立定位”，旧的体验审查（`docs/v2/体验审查.md:23`）就指出过此场景，当前代码仍未修。
   - 置信度：高（代码）。

7. **`PdfWorkspace.commit` 对“保存后实际 PDF 里读不回来”的本地批注行是静默删除，而不是报错/保留。**
   - 位置：`app/src/main/java/cn/yuegou/app/PdfWorkspace.kt:198-209`（`rows = rows.mapNotNull { actual[row.id]?.takeIf { it.kind == row.kind } ... }` → `WorkspaceAnnotations(committed, rows)`）；`storage/.../WorkingPdfStore.kt:232-238`（`replaceRows` 以 before/after 差集删除 SQLite 行）。
   - 触发：批注在 `PdfAnnotations.read` 的 `visibleMarks()` 被过滤（`F` 的 NoView/Hidden/Invisible 位，`PdfAnnotations.kt:208-220`）、id 被重命名/回退为 `pdf:obj:...`（`Catalog` 去重/锁定逻辑 `PdfAnnotations.kt:170-177`）或 `kind` 判定改变（如 Underline 缺 QuadPoints 变 null，`39-45`）。
   - 影响：保存后该行从 SQLite 索引消失、界面不再能列出/编辑；无提示、无回滚。对用户是“找不到的批注”；正常路径（写入时都带 `ReflowMarkID` 与 F=4）不触发，但从第三方工具/旧版/锁定 PDF 导入的批注可能触发。与总纲 10“不能准确映射时保留记录并说明原因”相悖。
   - 置信度：中（代码确定；触发样本未验证）。

8. **`Review`/`转屏`后的 `returnPage`、暂存状态不清理（与 3 同源，可并入）。** 已并入 3。

9. **`PdfView` 触点落在页间距/灰边时不切换工具浮层。**
   - 位置：`engine/src/main/java/cn/yuegou/engine/PdfView.kt:741-746`（`onSingleTapUp` 只在 `screenToPage(...)` 非空时回调 `onPageTap`，`performClick()` 的 `onShowTools` 不会由此触发）、`825-828`；`screenToPage` 对页间距返回 null（`526-533`）。`Reader.kt:572` `onShowTools`。
   - 触发：PDF 页间 8dp 间距、整页模式页外留白处轻点。
   - 影响：“轻点切换独立浮层”（总纲 06）在留白/页间距处无效，用户必须点到纸上；与“保留整页适配必要留白”的布局直接相遇。
   - 置信度：高（代码）；实测未做。

10. **`PdfThumbnailLoader` 一次打开失败即永久放弃本 sheet 的所有缩略图。**
   - 位置：`engine/src/main/java/cn/yuegou/engine/PdfThumbnailLoader.kt:138-152`（`openAttempted=true` 后 `renderer` 仍 null → 后续每页 `return null`，不再尝试打开）；`164-170`。
   - 触发：首次缩略图渲染恰逢一次临时失败（保护会话刚撤销/校验竞态/短暂 I/O），或 `openFd` 抛错。
   - 影响：整个“缩略图”页签所有页都显示“预览失败”，且不会像 `PdfView` 的失败底图那样重试；只能关闭重开 sheet。
   - 置信度：中（代码确定，触发概率未验证）。

11. **含“目录/书签”要求的软限制之外，跨文档合并会拒绝所有书签页目标/命名的链接以外引用；named destination 直接 require 目标在所选页，否则整理失败。**
   - 位置：`engine/.../WorkshopAssembly.kt:138-151`（`localizeLink`：`require(target != null && target.cosObject in selected)`）。
   - 说明：这是对“选页删除/拆分”时指向被删页的链接的严格拒绝；若书签/链接指向未选页，用户无法删除该页（或必须接受链接失效）。与 2 同属“页面工具可用性”，未单列。

12. **`PdfToImages` 多图导出中途失败时保留已写图片并报告“已完成 X/Y”；与“取消或写失败不留下标为成功的残缺文件”存在解释空间。**
   - 位置：`app/src/main/java/cn/yuegou/app/PdfToImages.kt:44-70`；`OutputFiles.kt:42-52`（单个目标删除失败时才会在消息中提示残留）。
   - 触发：导出多页图片中途取消/目标目录写失败；已完成的图片是被验证过的完整图片、失败项被 `deleteDocument` 清理或提示残留，消息带“已完成 x/y”。属于可接受的按页交付，但非原子批次；如需“整批成功/整批回滚”则不符合。
   - 置信度：中（代码行为明确；需求口径未定）。

13. **`Reader` 在 PDF 页面整理后未重置 `stagedBookmarks` 之外的旧 UI 状态（`selected`/`preview`/`searchHits`/`searchTerm`/`returnPage`）。**
   - 位置：`app/src/main/java/cn/yuegou/app/Reader.kt:822-826`（stage 回调只 reset `viewport/parsed/preview/clear()`，不清 search 状态/`returnPage`）。
   - 触发：在普通阅读中先点搜索定位命中（`searchOrigin` 非空后无法 `canArrange`？`canArrange` 已排除 `browsing`；但可先 `endSearch` 保留 `searchHits`，再整理），或 `returnPage` 非空时整理。
   - 影响：`searchHits`/`searchIndex` 仍引用旧页序；若之后再次调出 `SearchPosition` 或 `markCandidates` 等，可能按旧页号定位。`returnPage` 影响见 3。属边缘状态残留。
   - 置信度：中（代码；具体可复现路径较曲折）。

14. **`PdfView.open` 不重置 `wholePage`/`fitWidth`，重开同一实例时会沿用上次整页模式。**
   - 位置：`engine/src/main/java/cn/yuegou/engine/PdfView.kt:300-322`（重置 `zoom/x/y/direction`、`fitWidth=!wholePage`，但没有 `wholePage=false`）。
   - 触发：调用方复用同一 `PdfView` 连续 `open` 两份文件（当前 Reader 用 `key(displayFile)` 每次新建，故正常路径不触发；公共 API/测试/未来复用会）。
   - 影响：第二次打开会以整页模式而非默认适宽开始。`PdfView` 是 public class 且 `open` 是公开 API。
   - 置信度：高（代码）；当前 App 路径触发概率低。

15. **`PdfWorkspace` 的 `WorkshopTemps` / `owned` 临时文件在长时间会话中只增不减（直到 ViewModel 清理）；`review-paper` 每次切换文件都新建一个，保存多轮后旧临时 PDF 仍占用 cacheDir。**
   - 位置：`app/.../PdfWorkspace.kt:46-47,113-117,229`（`temporary()` 只 `owned::add`，`close()` 才删除）；`Reader.kt:318-331,556-575`。
   - 证明/影响：单次阅读中保存 N 次（每次 revision 变更都会重新 `reviewPaper` 生成新 `review-paper-*`）就会留下 N 个完整 PDF 级临时文件（明文/review 版本），直到退出阅读器；大 PDF 下 cacheDir 占用与磁盘 I/O 显著，空间不足时影响后续保存。
   - 置信度：高（代码）；实际量级取决于 PDF 大小。

## P3（清理项/低风险）

16. **`PhotosToPdf` 预览 Bitmap 替换时不 `recycle`，大图/多图切换产生可回收前的内存峰值。**
    - 位置：`app/src/main/java/cn/yuegou/app/PhotosToPdf.kt:85-101,148-150`（`preview` 状态被新 Bitmap 覆盖）；无 `DisposableEffect` 回收。GC 可回收，非泄漏；低风险。

17. **`ReaderPages` 缩略图页签：`LaunchedEffect(page)` 只是 `scrollToItem(page-1)`，但列表项是 `items(book.pages)` 的 1-based；当 `page` 变化时若 `LazyColumn` 尚未布局/`page` 超范围可能滚错；同时 `rememberLazyListState(initialFirstVisibleItemIndex = page-1)` 已设初值，二者重复。**
    - 位置：`app/.../ReaderPages.kt:36-52`。低风险/行为不确定，仅记录。

18. **`PdfConvert.withRenderSource` 会对所有选页把 Annots 扁平化并写出整份 `raster-*.pdf` 到 cacheDir（非加密文档的完整临时副本）；大文档导出图片时额外占用接近整本大小，取消/异常只在 finally 删除。**
    - 位置：`engine/.../PdfConvert.kt:37-61`；`PdfToImages.kt:46-67`。属实现选择；若内存/磁盘预算紧，可能触发额外失败；非加密允许。低风险。

19. **`OutputFiles.NewOutputDirectory.write` 只防“已列出的 id/名字”冲突：查询与 `createDocument` 之间并发出现的新文件，或提供方返回一个未在首轮列表中的已存在文件，会直接以 `"w"` 打开并截断；仅做了 `ids.add(id)` 与 name 去重。**
    - 位置：`app/.../OutputFiles.kt:24-42`。SAF 提供方异常行为下的数据覆盖风险，正常 DocumentsUI 不触发。低/中（理论）。

20. **`PdfWorkspace.commit` 的 `turns` 只取 `workshop?.staged?.pages`；若整理只改了批注/书签并另存，`turns` 为空不影响；但若用户在 Workshop 中只旋转、未改页序，`map` 为恒等，`publish` 走 `mapping.identity`，仍会写 `rotations` 并校验。** 已验证逻辑正确，不作问题。

## 备注（审查边界与未验证）

- 以上 1、3、4、5、7、9 的“影响”是按代码路径推断，未在真机逐条复现；第 1 条毫秒级退化、第 5 条旋转后文本偏移是否改变需设备验证（列为未验证项）。
- 未重复记录总纲 13 已标“未验证目标”的 1 GB/万页/加密 256 MB 时延、加密整本转换耗时、真机转屏/快滑帧率等已知超标；也未把“未跑全量设备矩阵”当缺陷。
- 已看过但未发现可代码证实缺陷的重点路径：`PrivatePdfBuffer` 的 GCM nonce/slot/LRU 缓存与 `finishWriting`；`ProtectedPdfInput`；`PdfBoxSource` 的 Slice/解码缓冲回收；`PdfWorkshop`/`WorkshopForms` 的表单裁剪与资源合并；`PdfConvert.photos` 的白底合成与 EXIF 方向矩阵；`PhotoOrientation` 的 APP1 越界检查；`PdfToImages` 的 PNG/JPG 回读校验；`OutputFiles` 的取消/清理；`ReadingPosition.rotated` 的 90° 坐标/裁边变换；`PdfPageNavigation` 的无效跳转。
- 未改仓库；报告仅写入 `/tmp/review-pdf.md`。
