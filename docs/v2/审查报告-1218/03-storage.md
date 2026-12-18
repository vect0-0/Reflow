# 阅构 v2.1.1 存储 / 书架 / 笔记 / 收集 / 离线 代码审查

范围：storage `Library.kt`、`LibraryCatalog.kt`、`Snapshot.kt`、`PrivatePdfBuffer.kt`、`PasswordReader.kt`、`ReadingPosition.kt`、`ReadingMarks.kt`、`PersonalNotes.kt`、`TextSource.kt`、`HighlightStore.kt`；app `Shelf*.kt`、`LibraryStyle.kt`、`Notes.kt`、`Collect.kt`、`Offline.kt`、`FileTools.kt`、`MainActivity.kt`、`ReflowTheme.kt`、`ReadAppearance.kt`、`AndroidManifest.xml`。
方式：只读审查（未改仓库、未构建/安装/设备、未 git 写操作）。结论均为代码依据；"置信度"只表示对缺陷推理的把握，设备行为未实测。P0 未发现可静态确认的数据丢失/静默清库问题；以下 P1 为需优先修复的安全/主链缺陷。

## P1

1. **离线下载缺少私网/回环地址校验（SSRF，网页图片与重定向自动触发）** — `app/src/main/java/cn/yuegou/app/Offline.kt:33-41,128-130,205-209,317`
   - 触发/影响：用户对恶意页面点「保存离线」后，`extractArticle` 会把页面全部 `<img src>` 收集为待下载资源并自动请求（第 205-209、306-326 行）；`checkedAddress` 仅检查 scheme/host 语法、userinfo、端口和 https→http 降级，不解析 DNS、不禁止 `127.0.0.1`、`localhost`、`[::1]`、`10/172.16/192.168/169.254.169.254`。页面可借此让 App GET 本机/局域网服务（路由、开发服务、metadata 等）；Markdown 文件点「下载图片」也走同一路径（`TextMarkdown.kt:620`）。
   - 证据：`checkedAddress` 只做 `url.host.isNullOrBlank() || rawUserInfo != null || port ... || scheme ...`；重定向同样只过 `checkedAddress(location, address)`；图片 URL 在 `extractArticle`/`markdownArticle` 中来自不可信正文。
   - 置信度：高。未验证：未在设备/回环服务上实测，也未验证 OkHttp 对十进制 IP 的解析。

2. **进程死亡后新到的 VIEW/SEND 共享被丢弃** — `app/src/main/java/cn/yuegou/app/MainActivity.kt:66`；`app/src/main/java/cn/yuegou/app/Collect.kt:37-56`
   - 触发/影响：应用在后台被系统杀进程后，用户从文件管理器「用阅构打开」或分享 PDF/Markdown/TXT 进来，Activity 以非空 `savedInstanceState` 重建并带新 intent；`if (savedInstanceState == null) receive(intent)` 跳过 `receive`，而 `Inbox` 是纯 `ViewModel()`（`pending`/`collecting` 不入 SavedStateHandle），结果文件被静默忽略、无导入也不提示。
   - 证据：第 66 行仅 `savedInstanceState == null` 时消费 intent；`Inbox` 字段为普通 `mutableStateListOf`/`mutableStateOf`，无 `SavedStateHandle`/`onSaveInstanceState`。
   - 置信度：中高（Android 进程恢复会带旧 saved state 与新 intent；未在设备上复现）。

## P2

3. **备份规则仅 `allowBackup="false"`，缺 `dataExtractionRules`/`fullBackupContent`** — `app/src/main/AndroidManifest.xml:3`
   - 触发/影响：Android 12+ 部分厂商设备上 `allowBackup=false` 只关闭云备份，D2D 迁移仍可能复制应用私有数据（`library.db` 的笔记/高亮/进度、`files/library` 原件与离线快照、settings 偏好）。与「笔记/离线快照是用户资料、默认脱敏」的隐私边界不符；需 `<dataExtractionRules>` 空 `<cloud-backup>`/`<device-transfer>`（及旧版 `fullBackupContent="false"`）。
   - 证据：manifest 只有 `android:allowBackup="false"`；`res/xml/` 只有 `original_paths.xml`。Android 官方行为变更文档说明该属性对部分厂商的 D2D 无效。
   - 置信度：高（行为受厂商影响）；未在设备上验证 D2D。

4. **离线保存的纯文本/HTML 正文按 Markdown 渲染，原文字符被改写** — `Offline.kt:237-241,291-297`；`Library.kt:436`；`Storage/TextIndex` 由 `book.format != TXT` 决定 markdown 模式
   - 触发/影响：对 `text/plain` 响应，`markdownArticle(..., plainText=true)` 原样返回正文写入 `body.md`，但书是 `BookFormat.WEB`；`TextIndex.open(..., markdown = book.format != BookFormat.TXT)` 把它当 Markdown 解析。正文中的 `# `、`*em*`、`_`、`- `、`$...$`、表格竖线、HTML 标签等会被渲染器重新解释/隐藏，和「正文、代码、表格保留」不符；`extractArticle` 的 TextNode 也未转义 Markdown 控制字符。
   - 证据：`plainText` 分支 241 行直接 `Article(body, emptyMap())`；`saveOffline` 写入 `body.md` 并以 WEB 发布；`Library.textIndex` 用 `book.format != BookFormat.TXT` 作为 markdown 标志。
   - 置信度：高（文本按 Markdown 语义改写）；未在设备逐字符核对。

5. **任何收藏/分类/改名操作都全量重载书架 + 全部笔记** — `MainActivity.kt:122-135,281-284,330,85`；`Library.kt:82-89,99-127,146`
   - 触发/影响：`mutate`（收藏切换、改分类、改名、删除分类等）→ `refreshBooks()`：`library.list()` 重新查询全部 `book_sources`/`item_topics`/`items`/`books`，`notes != null` 时再 `library.notes()` 全表（含最长 128KB quote/body）并整体替换 `books/notes` 状态；`notesEpoch++` 使 Shelf 重新过滤全部笔记。`Shelf` 的 `rows` 也随 `books/favoriteIds` 重算。大库/大笔记数时每次收藏点击都是 O(全库+n) 的读盘与内存峰值，缺少按行增量更新或 NOTIFY。
   - 证据：`mutate` 固定 `operation(); refreshBooks()`；`refreshBooks` 的 `library.notes().groupBy { it.bookId }`；`Library.list()` 无缓存/增量；`Item` 表无变更通知。
   - 置信度：高（代码路径明确）；未做性能实测。

6. **进程被中断后导入/快照暂存文件遗留，启动不清理** — `Library.kt:301,326-334`；`Snapshot.kt:46-52,90`；`Offline.kt:270,333`
   - 触发/影响：导入先 `File.createTempFile("import-", ".part", directory)`（与正式原件同目录），只在 `finally` 删除；发布快照先 `Files.createDirectories(root)` 拷贝 body/assets，只在 `discard()` 删除；离线暂存 `cacheDir/offline-*` 仅 `finally` 清理。进程被杀/崩溃后这些目录不在任何 DB 记录中，`list()` 也不会回收，长期累计占用（单篇快照可达 100MB）。
   - 证据：三处 finally 清理仅覆盖正常返回/取消；`list()` 只处理 `pending_cleanup` 和 `retired_snapshots`，不扫描 `library/*.part` 或 `snapshots/<id>/<uuid>` 孤儿目录。
   - 置信度：高；未实测 crash 后残留。

7. **替换后的旧快照每个进程只回收一次，刷新后旧版本滞留到进程重启** — `Library.kt:91-95,246-248,271-274,783`；`Snapshot.kt:153-167`
   - 触发/影响：`reclaimSnapshots()` 的 `snapshotsChecked` 是 companion 静态变量，启动时 `list()` 已置 true；之后 `publishSnapshot` 把旧 folder 写入 `retired_snapshots` 时，回收调用发生在事务之前，后续刷新不再回收。带图大快照多次刷新期间旧副本持续占盘（直到进程重启/删除资料）；`removeSnapshotFiles` 只在移除时整根删除。
   - 证据：`private companion object { var snapshotsChecked = false }`，`reclaimSnapshots` 首次后直接 return；retired 记录在事务里才插入。
   - 置信度：高（设计上「等下一进程」但缺会话内回收；属于有依据的磁盘滞留）。

8. **DataStore 读写异常未处理：磁盘满/文件损坏可导致崩溃** — `MainActivity.kt:83-89,290-291,309-310`；`Shelf.kt:309`（changeSort 透传）
   - 触发/影响：`ctx.settings.data.map{...}.collectAsState(...)` 没有 `.catch`；DataStore 读 IOException/CorruptionException 会使组合协程抛出；`setTheme`/`setWarm`/`changeSort` 的 `scope.launch { ctx.settings.edit{...} }` 无 try/catch，磁盘不足写失败成为未捕获协程异常，而不是保留原值重试。与 `DecorSheet`（`LibraryStyle.kt:110-120` 有 failed 重试）不一致，也与「写失败保留输入可重试、失败原子性」不符。
   - 证据：4 处 collectAsState 无 catch；3 处 edit 无异常处理；对比 DecorSheet 的 try/catch/finally。
   - 置信度：中高；未构造损坏文件/磁盘满实测。

9. **登录/付费页识别只对 ≤1024 字符文本生效，长页面仍会保存并宣称已离线** — `Offline.kt:181-183,188-196`
   - 触发/影响：`requireReadable(text)` 中 `text.length <= 1024 && accessPrompt...` 才判 NO_ARTICLE；若登录/订阅提示页正文超过 1024 字符（站点头尾、无关段落），`accessPrompt` 被跳过，仅靠段落/内容判断，可能把受限页存成完整离线快照，与「登录、付费或强依赖脚本而无法提取正文时明确说明」不符。
   - 证据：第 182 行长度条件；第 195-196 行只排除「全无内容」的段落。
   - 置信度：中；未用真实长登录页验证。

10. **`sharedLinks` 把英文括号/方括号等尾随标点算进链接，保存的 URL 错误** — `Collect.kt:58-63`；`Shelf.kt:724-731`
    - 触发/影响：正则 `https?://[^\s<>"，。！？、【】]+` 未排除 ASCII `)`、`]`、`}` 等，仅 `trimEnd('.', ',', ';', '）')`。分享文字 "见 (https://example.com/a)" 会存成 `https://example.com/a)`（URI 仍合法：host=example.com，path 带 `)`），离线保存请求错路径；Markdown `[x](https://…/a)` 同理。另 `Shelf` 打开原链接要求 `sharedLinks(url).singleOrNull()==url`，以 `.`/`;`/`）` 结尾的合法 URL 又会无法打开。
    - 证据：正则字符类与 trimEnd 集合。
    - 置信度：高；未在设备上跑分享样例。

11. **对已离线的同一网址再次选「保存离线」不会刷新，只是返回旧书** — `Collect.kt:127-133`；`Library.kt:212-221`
    - 触发/影响：`addLink` 按 URL 命中已有的 WEB 书（`items.url` 唯一）时直接返回；`CollectDialog` 只在 `result.format == LINK` 时打开 `OfflineDialog`，`download=true` 时直接 `done(result)`。用户明确选择「保存离线」但没有任何网络/刷新动作，结果却提示「已存入书架」，与「明确请求离线保存才联网」的预期不符（用户以为触发了刷新）。
    - 证据：`addLink` 的 `existing` 复用分支；`if (download && result.format == BookFormat.LINK) offline = result else done(result)`。
    - 置信度：中高；未在设备上点按确认。

## P3

12. **分类名大小写冲突直接暴露 SQLite 异常** — `LibraryCatalog.kt:77`；`Library.kt:156-160,167-170`；`Shelf.kt:648,674`；`MainActivity.kt:369-372`
    - 触发/影响：`topics.name ... UNIQUE COLLATE NOCASE` 区分大小写不敏感，但 UI 查重 `topics.find { it.name == text }` 是大小写敏感；已有「Work」再建「work」→ `addTopic` 抛 `SQLiteConstraintException`，`runTask` 把 `e.localizedMessage` 原样弹窗（含 constraint/code），而非提示「分类已存在」。改名到已存在名称同样。
    - 证据：`COLLATE NOCASE`、`addTopic` 无预检、`error = e.localizedMessage`。
    - 置信度：高；未设备复现。

13. **Shelf 组合期在主线程调用 `library.file(book)`（DB 查询 + catalogLock）** — `Shelf.kt:563`；`Library.kt:72-80,434-437`
    - 触发/影响：点「格式转换」面板时，组合里执行 `library.file(book)`；对 WEB 书会查 `snapshots JOIN books` 并持有全局 `catalogLock`，且 `file(book)` 为同步阻塞 API。大快照刷新持有锁/DB 繁忙时会在主线程卡顿。`Shelf` 其他数据读取已切 IO，此处遗漏。
    - 证据：`"格式转换" -> if (book != null) ConvertDialog(book,library.file(book),::close)` 在 composable 内直接调用。
    - 置信度：中高；未测 StrictMode。

14. **图片/PDF 下载无单项体积上限（limit=Long.MAX_VALUE），只受可用空间一半限制** — `Offline.kt:66-72,140`；`TextMarkdown.kt:620`（无 shared budget）
    - 触发/影响：`fetch` 只对 text/* / xhtml 设 12 MiB 上限；image/*、application/pdf、application/octet-stream 的 `limit` 为 `Long.MAX_VALUE`，仅 `usableSpace/2` 兜底。Remote 图片经 Markdown「下载图片」不带 `DownloadBudget`；恶意/异常大图会写满缓存/磁盘后才失败，且可能长时间占用。属于「大小限制/失败恢复」缺口。
    - 证据：第 140 行三元限制；`downloadImage` 默认 `shared=null`。
    - 置信度：高（行为）；未实测大文件。

15. **旧版无 revision 约束的公开进度接口仍在，易被误用** — `Library.kt:655-664`（`markOpened(id)`、`progress(id,page,offset)`）
    - 触发/影响：这两个公开方法只按 `id` 更新 `books`，不校验 `revision`/`pages`（`progress` 仅 `MIN(page,pages)`），`markOpened(id)` 还绕过 `readOnlyOriginal` 保护。当前 app 代码已改用 `Book` 重载（grep 无调用），但 API 仍在且无标注/弃用，一旦后续误用会覆盖新版本进度或把只读回退写进最近顺序。
    - 证据：第 655-664 行 UPDATE 无 revision 条件；对比 634-643 与 `advance` 的 `WHERE revision=?`。
    - 置信度：高（潜在缺陷，当前未触发）。

16. **`HighlightStore` 遗留接口：清页会一次删掉整页全部高亮，且不拦受保护资料** — `HighlightStore.kt:12-31`
    - 触发/影响：`clearPage(id,page)` 按 `book_id+page` 删除，无法撤销单条高亮（与「高亮可撤销」「同一句不同标记独立定位」不符）；`add` 只校验页数不校验 `encrypted`，可为加密 PDF 持久化标记；`page()` 不校验边界。该 API 仅被 storage 仪器测试引用、主 app 未使用（grep 仅定义与 `LibraryTest`），但仍是可被后续功能误用的公开类。
    - 证据：第 12-31 行实现；全仓库 app 源码无调用。
    - 置信度：高（遗留/未接线）。

17. **离线保存 PDF 的 `book_sources` 写入临时 `file://` 路径并永久保留** — `Offline.kt:280,287`；`Library.kt:308-310,405`
    - 触发/影响：`collect(Uri.fromFile(input), ...)` 时 `sourceId = uri.toString()` 为 `file:///.../cache/offline-xxx/response.pdf`；`book_sources.id` 永久保存该缓存临时路径（含 stage 目录名），之后缓存清理或重启即失效，且把无意义路径当来源。仅影响来源元数据/排序的 `modifiedAt`，不影响打开。
    - 证据：`sourceId` 非 document uri 时取 `uri.toString()`；`INSERT OR REPLACE book_sources(id,...)`。
    - 置信度：高（影响轻）。

18. **`syncTextIndex` 跳过 revision 非当前的笔记，旧锚点永不重映射** — `Library.kt:454-455`
    - 触发/影响：`if (note.revision != old.revision) continue` 使 revision 过旧的笔记在后续同步中只保留旧 `revision`、`page` 在 `notesFor` 被 CASE 置 NULL，且 `commitNote` 要求 revision 与 books 相同 → 用户无法编辑这类笔记（`NoteEditor` 不校验 revision，保存必报「笔记或资料版本已更改」）。正常主路径每次都会把所有当前笔记推进到新 revision，当前仅旧库/异常数据可能命中，故列 P3。
    - 证据：第 454-455 行 skip；`PersonalNotes.kt:26-29` CASE、`:53` 版本检查；`Notes.kt:239,260` 允许非高亮旧笔记进入编辑器。
    - 置信度：中（可达性受限）；未构造旧 revision 数据实测。

19. **清单 VIEW/SEND 的 MIME 过滤缺少 `application/octet-stream`（选择器已含）** — `AndroidManifest.xml:9-24` vs `MainActivity.kt:316`
    - 触发/影响：系统选择器用 `application/octet-stream` 兜底未知类型，但 VIEW/SEND intent-filter 只声明 pdf/text/plain/markdown/x-markdown；某些文件管理器把 `.md`/未知 `.txt` 报为 octet-stream 时，分享/打开列表不出现「阅构」，与外部分享接收三类文件的要求有缺口（PDF 一般报 application/pdf）。
    - 证据：两处 MIME 列表不一致。
    - 置信度：中；未在真实分享来源验证。

20. **笔记导出未转义行首列表/引用标记与反引号，用户文本可能被 Markdown 重新解释** — `Notes.kt:340-350,352-366`
    - 触发/影响：`plainMarkdown` 转义了 `< > & \ [ ] * _ # ~` 和 URL，但未转义反引号及行首 `- `/`+ `/`1. `；笔记/引文原句含这些字符时，导出文件打开会变列表/代码块，与「保留个人文字/引文」有偏差（不构成安全越权；HTML 已转义）。
    - 证据：第 340-350 行转义集合；导出逐行写入。
    - 置信度：高（格式偏差）；未外部回读测试。

---
### 已核对但未报（避免重复）
- 仅链接零请求：`addLink` 与 Shelf 展示不触网；网络唯一入口是 `Offline.kt` 的 OkHttp 与 `TextMarkdown.kt:620` 的显式「下载图片」。
- 导入去重/同名不同内容：内容哈希即 ID，`target="$hash.pdf"` 与 `target.exists()` 哈希校验、冲突不覆盖；`LinkConflictException` 前无 DB 写入。
- 密码/解密正文落盘：`PrivatePdfBuffer` 只写 AES-GCM 密文到已 unlink 的 spill；`ProtectedPdfSession` 关闭清零；`PasswordReader` 未见明文临时文件。
- 旧库：`LibraryCatalog` 对非 10..11 版本在 `onUpgrade` 抛错且由事务回滚，不清库；错误在 `MainActivity` 以 `readError` 展示。
- 列表 key：`row:<itemId>`、`note:<id>`、`group:<key>` 均来源唯一主键；`itemId` 在 items 表唯一。
