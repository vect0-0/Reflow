package cn.yuegou.app

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.style.BaselineShift
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.core.DataStore
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import cn.yuegou.engine.InlineMark
import cn.yuegou.engine.ReadLine
import cn.yuegou.engine.ReaderMemory
import cn.yuegou.engine.ReaderPerf
import cn.yuegou.engine.CalloutKind
import cn.yuegou.engine.TextDocument
import cn.yuegou.engine.TextLocation
import cn.yuegou.storage.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private val sizeKey = intPreferencesKey("textSize")
private val spacingKey = intPreferencesKey("linePercent")
private val monoKey = booleanPreferencesKey("textMono")

internal data class TypographyDraft(val size: Int, val spacing: Int, val mono: Boolean)

internal class ReadingText(val book: Book, val library: Library, reference: PersonalNote?) : ViewModel() {
    lateinit var source: TextIndex
    lateinit var pages: TextPages
    val visible = mutableStateMapOf<Int,ParagraphModel>()
    private val memory = ReaderMemory.register {
        TextIndex.trimStructures()
        if (::pages.isInitialized) pages.trim()
        document?.trim()
    }
    private var opening = false
    var indexReady by mutableStateOf(false)
        private set
    var indexFailed by mutableStateOf(false)
        private set
    fun open(config: android.content.res.Configuration) {
        if (opening || document != null) return
        opening = true
        val first = pending?.page ?: book.page
        val lines = firstWindowLines(config.screenHeightDp, config.fontScale)
        viewModelScope.launch {
            var loaded: TextIndex? = null
            try {
                val models = withContext(Dispatchers.IO) {
                    val index = runInterruptible {
                        ReaderPerf.stage("index") { library.readingTextIndex(book, first).also { loaded = it } }
                    }
                    ReaderPerf.count(if (index.cacheHit) "index_hit" else "index_miss")
                    val rows = TextPages(index,book.format,library.file(book))
                    val job = currentCoroutineContext()
                    ReaderPerf.stage("parse") { rows.prepare(first,1,lines,job,false) }
                    rows
                }
                val index = requireNotNull(loaded)
                source = index
                pages = models
                if (target == null) revealFormulaSource(first, models.cached(first))
                indexReady = index.complete
                document = TextDocument(index.size) { page -> models.cached(page)?.line ?: index[page].project(book.format) }
                if (!indexReady) viewModelScope.launch {
                    try {
                        runInterruptible(Dispatchers.IO) { index.awaitComplete() }
                        indexReady = true
                        ReaderPerf.mark("index_complete")
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) {
                        indexFailed = true
                        error = "索引重建失败，原阅读位置和笔记已保留。请返回书架重开。"
                    }
                }
            } catch (e: Exception) {
                loaded?.close()
                if (e is CancellationException) throw e
                error = e.message ?: "读取文本失败"
            } finally { opening = false }
        }
    }
    override fun onCleared() {
        memory.close()
        if (::source.isInitialized) source.close()
    }

    var document by mutableStateOf<TextDocument?>(null)
    val list = LazyListState(((reference?.page ?: book.page) - 1).coerceAtLeast(0))
    val layouts = mutableMapOf<Int, TextLayoutResult>()
    val tables = object : LinkedHashMap<Int, MutableIntState>(32,.75f,true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, MutableIntState>) = size > 32
    }
    var external by mutableStateOf(reference != null)
    var origin by mutableStateOf<TextLocation?>(null)
    var target by mutableStateOf<TextLocation?>(reference?.location())
    var pending by mutableStateOf<TextLocation?>(target ?: TextLocation(book.page, book.offset))
    var selection by mutableStateOf<TextLocation?>(null)
    var extending by mutableStateOf(false)
    val tools = ReaderUi()
    var link by mutableStateOf<String?>(null)
    var rawFormula by mutableIntStateOf(-1)
    var stable: TextLocation? = null
    var showNotes by mutableStateOf(false)
    var edit by mutableStateOf<PersonalNote?>(null)
    var search by mutableStateOf<TextSearch?>(null)
        private set
    var located by mutableStateOf(false)
    private var scan: Job? = null
    var marks by mutableStateOf(TextHighlights())
    var error by mutableStateOf<String?>(null)
    var draft by mutableStateOf<TypographyDraft?>(null)
    private val styleWriter = Mutex()
    private var savedStyle: TypographyDraft? = null

    suspend fun saveStyle(settings: DataStore<Preferences>) {
        if (draft == null) return
        withContext(NonCancellable) {
            styleWriter.withLock {
                val style = draft ?: return@withLock
                if (savedStyle == style) return@withLock
                settings.edit {
                    it[sizeKey] = style.size
                    it[spacingKey] = style.spacing
                    it[monoKey] = style.mono
                }
                savedStyle = style
            }
        }
    }
    private var opened = false
    private val writer = Mutex()
    val temporary get() = external || origin != null || search != null
    val canResume get() = temporary && located && pending == null && indexReady &&
        !list.isScrollInProgress && visible.containsKey(list.firstVisibleItemIndex + 1)

    fun position(): TextLocation {
        val page = list.firstVisibleItemIndex + 1
        val layout = layouts[page]
        val line = layout?.getLineForVerticalPosition(list.firstVisibleItemScrollOffset.toFloat())
        val offset = if (line != null) layout.getLineStart(line) else 0
        val row = visible[page]?.line ?: return stable ?: TextLocation(book.page,book.offset)
        return TextLocation(page,row.source(offset.coerceAtMost(row.text.length)))
    }

    fun jump(where: TextLocation) {
        if (!temporary) origin = position()
        locate(where)
    }

    private fun locate(where: TextLocation) {
        tools.motion()
        located = false
        target = where
        pending = where
        selection = null
        extending = false
    }

    fun beginSearch() {
        if (search != null || pending != null) return
        tools.motion()
        search = TextSearch(position(), target)
    }

    fun changeQuery(word: String) {
        val previous = search ?: return
        if (word == previous.query && !previous.failed) return
        scan?.cancel()
        if (previous.selected != null || word.isEmpty()) restore(previous)
        val next = TextSearch(previous.start, previous.outer, word)
        search = next
        if (word.isNotEmpty()) scan = viewModelScope.launch {
            try {
                next.scan(this@ReadingText)
                if (search === next && next.hits.isEmpty() && position() != next.start) restore(next)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                if (search === next) next.failed = true
            }
        }
    }

    fun pickHit(index: Int) {
        val current = search ?: return
        val where = current.hits.getOrNull(index) ?: return
        current.selected = index
        current.editing = false
        locate(where)
    }

    private fun restore(previous: TextSearch) {
        target = previous.outer
        pending = previous.start
        located = false
    }

    fun endSearch() {
        scan?.cancel()
        search?.let(::restore)
        search = null
    }

    fun revealFormulaSource(page: Int, model: ParagraphModel?) {
        val block = model?.block ?: return
        if (block.kind == TextKind.MATH && block.group in 1 until page) rawFormula = block.group
    }

    /** Group of the block formula whose interior [page] lands in, for a jump to reveal its source. */
    fun formulaGroupFor(page: Int): Int {
        if (!::source.isInitialized) return 0
        val block = runCatching { source[page] }.getOrNull() ?: return 0
        return if (block.kind == TextKind.MATH && block.group in 1 until page) block.group else 0
    }

    /** Group of the block formula at [page], including the group's start page. */
    fun formulaGroupAt(page: Int): Int {
        if (!::source.isInitialized) return 0
        val block = runCatching { source[page] }.getOrNull() ?: return 0
        return if (block.kind == TextKind.MATH && block.group > 0) block.group else 0
    }

    fun resume() {
        if (!canResume || search?.editing == true) return
        // The selected source line must not collapse when the temporary highlight disappears.
        val page = list.firstVisibleItemIndex + 1
        rawFormula = -1
        revealFormulaSource(page, visible[page])
        scan?.cancel()
        external = false
        origin = null
        target = null
        search = null
        tools.motion()
    }

    suspend fun note(): PersonalNote {
        val s = selection
        return PersonalNote(book.id, s?.page ?: position().page, book.revision,
            quote = s?.let { withContext(Dispatchers.IO) {
                requireNotNull(document?.selection(it)) { "原选区已失效" }
            } }.orEmpty(),
            start = s?.start, end = s?.end, endPage = s?.endPage?.takeIf { it != s.page })
    }

    suspend fun refresh() {
        marks = withContext(Dispatchers.IO) {
            TextHighlights(library.notes(book.id).mapNotNull { if (it.highlight) it.location() else null })
        }
    }

    suspend fun commit() {
        if (!indexReady || temporary || document == null || pending != null || list.layoutInfo.visibleItemsInfo.isEmpty()) return
        if (!visible.containsKey(list.firstVisibleItemIndex+1)) return
        val at = position()
        stable = at
        writer.withLock {
            withContext(Dispatchers.IO + NonCancellable) {
                if (!opened) library.markOpened(book)
                ReaderPerf.stage("progress") { library.progress(book, at.page, at.start) }
            }
            opened = true
        }
    }

    fun background() {
        viewModelScope.launch { attempt { commit() } }
    }

    suspend fun attempt(block: suspend () -> Unit) {
        try { block() }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = e.message ?: "操作失败，请重试" }
    }
}

private fun PersonalNote.location() = page?.let { TextLocation(it, start ?: 0, end ?: 0, endPage ?: it) }

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TextReader(book: Book, library: Library, reference: PersonalNote?,
                        registerLeaveGuard: (LeaveGuard?) -> Unit = {}, back: () -> Unit) {
    val s = viewModel<ReadingText> { ReadingText(book, library, reference) }
    val settings = LocalContext.current.settings
    val prefs by settings.data.collectAsState(null)
    val size = s.draft?.size ?: prefs?.get(sizeKey) ?: 18
    val spacing = s.draft?.spacing ?: prefs?.get(spacingKey) ?: 160
    val mono = s.draft?.mono ?: prefs?.get(monoKey) ?: false
    val scope = rememberCoroutineScope()
    val snack = remember { SnackbarHostState() }
    val chrome by s.tools.flow.collectAsState()
    var menu by remember { mutableStateOf(false) }
    var bookMarkBusy by remember { mutableStateOf(false) }
    var seeking by remember { mutableStateOf(false) }
    var style by remember { mutableStateOf(false) }
    var contents by remember { mutableStateOf(false) }
    var convert by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    val clipboard = LocalClipboardManager.current
    val leaveCancelled = LocalLeaveCancelled.current
    val context = LocalContext.current
    val readingMarks = remember { ReadingMarks(context.applicationContext) }
    var bookmarks by remember { mutableStateOf(emptyList<Int>()) }
    val doc = s.document
    val config = LocalConfiguration.current
    val width = config.screenWidthDp
    LaunchedEffect(width,size,spacing,mono) {
        if (!s.temporary && s.pending == null) s.pending = s.stable
    }
    fun act(block: suspend () -> Unit) { scope.launch { s.attempt(block) } }
    fun preview(value: TypographyDraft) {
        if (s.pending == null) s.pending = s.position()
        s.draft = value
    }
    fun saveStyle() {
        s.viewModelScope.launch { s.attempt { s.saveStyle(settings) } }
    }
    fun finishStyle() {
        saveStyle()
        style = false
    }
    fun leave(next: () -> Unit) {
        if (s.edit != null) {
            leaveCancelled()
            s.error = "请先完成当前笔记"
        } else act {
            try { s.commit(); s.saveStyle(settings) }
            catch (e: Exception) { leaveCancelled(); throw e }
            next()
        }
    }
    fun close() {
        when {
            s.selection != null -> { s.selection = null; s.extending = false }
            s.search != null -> s.endSearch()
            s.origin != null -> { s.pending = s.origin; s.origin = null; s.target = null }
            else -> leave(back)
        }
    }
    BackHandler { close() }
    val hold = style || menu || contents || convert || s.selection != null || s.edit != null ||
        s.showNotes || s.link != null || s.error != null || bookMarkBusy || seeking || WindowInsets.isImeVisible
    LaunchedEffect(chrome.bars, hold, s.tools.activity.collectAsState().value) {
        if (!chrome.bars || hold) return@LaunchedEffect
        delay(3000)
        s.tools.motion()
    }
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) { saveStyle(); s.background() }
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    DisposableEffect(registerLeaveGuard) {
        registerLeaveGuard { next -> leave(next) }
        onDispose { registerLeaveGuard(null) }
    }
    LaunchedEffect(retry) {
        s.attempt {
            s.open(config)
            s.refresh()
            bookmarks = readingMarks.bookmarks(book.id)
        }
    }
    LaunchedEffect(s.list) {
        s.list.interactionSource.interactions.filterIsInstance<DragInteraction.Start>().collect {
            // A drag takes ownership even if the target item's IO is still pending.
            s.pending = null
            s.tools.motion()
        }
    }
    LaunchedEffect(doc, s.pending, size, spacing, mono, prefs != null, retry) {
        val where = s.pending ?: return@LaunchedEffect
        if (doc == null || prefs == null) return@LaunchedEffect
        if (where.page !in 1..doc.size) {
            s.error = "原段落已失效"
            return@LaunchedEffect
        }
        // Reveal the whole formula group before scrolling: heights change when raw rows replace
        // the bitmap, and scrolling first would then land on a page past the requested row.
        // Every pending target (jump, search hit, note anchor, return origin, search restore)
        // derives its source state from the target page, so a previous group's reveal cannot
        // stick after leaving it.
        val group = withContext(Dispatchers.IO) {
            val interior = s.formulaGroupFor(where.page)
            // A search hit / note anchor on the group's start page has a non-empty range: reveal
            // the whole group so the matched source text is visible and highlighted. A plain
            // page jump (collapsed range) keeps rendering the formula image.
            if (interior > 0) interior
            else if (where.endPage > where.page || where.end > where.start) s.formulaGroupAt(where.page)
            else 0
        }
        if (s.pending === where) s.rawFormula = if (group > 0) group else -1
        if (where.start > 0 || s.list.firstVisibleItemIndex != where.page - 1 || s.list.firstVisibleItemScrollOffset != 0)
            s.list.scrollToItem(where.page - 1)
        // A precomposed row is not a successful navigation until the target enters the viewport.
        val row = snapshotFlow {
            s.visible[where.page]?.line?.takeIf {
                s.list.layoutInfo.visibleItemsInfo.any { it.index == where.page - 1 }
            }
        }.filterNotNull().first()
        withFrameNanos { }
        if (s.pending !== where) return@LaunchedEffect
        val layout = s.layouts[where.page]
        if (layout != null && where.start > 0 && !s.list.isScrollInProgress) {
            val index = row.display(where.start)
            val y = layout.getLineTop(layout.getLineForOffset(index))
            s.list.scrollToItem(where.page - 1, y.toInt())
        }
        if (s.pending === where) {
            s.located = where.page in s.visible && s.list.layoutInfo.visibleItemsInfo.any { it.index == where.page - 1 }
            s.pending = null
        }
    }
    LaunchedEffect(doc) {
        if (doc == null) return@LaunchedEffect
        withFrameNanos { }
        var last = s.list.firstVisibleItemIndex - 1
        snapshotFlow { s.list.firstVisibleItemIndex }.collectLatest { page ->
            if (last == page) return@collectLatest
            val direction = if (page > last) 1 else -1
            last = page
            val screen = s.list.layoutInfo.visibleItemsInfo.size.coerceIn(1,60)
            val next = if (direction > 0) page + 1 + screen else page
            if (ReaderMemory.prefetchAllowed) s.attempt {
                withContext(Dispatchers.IO) {
                    // After resume or a jump, the row just above the viewport may be a
                    // collapsed Markdown delimiter rather than a full-height placeholder.
                    if (book.format != BookFormat.TXT && direction > 0 && page > 0 && s.pages.cached(page) == null)
                        s.pages.prepare(page, -1, 16, currentCoroutineContext(), true)
                    s.pages.prepare(next,direction,screen.coerceAtLeast(16),currentCoroutineContext(),true)
                }
            }
        }
    }
    LaunchedEffect(doc, s.pending, s.temporary, s.indexReady) {
        if (!s.indexReady || doc == null || s.pending != null || s.temporary) return@LaunchedEffect
        withFrameNanos { }
        snapshotFlow { !s.list.isScrollInProgress && s.visible.containsKey(s.list.firstVisibleItemIndex+1) }
            .filter { it }.collect { s.attempt { s.commit() } }
    }
    fun clearSelection() {
        s.selection = null
        s.extending = false
    }
    fun bookmark(page: Int, marked: Boolean) {
        if (bookMarkBusy) return
        bookMarkBusy = true
        snack.currentSnackbarData?.dismiss()
        suspend fun set(enabled: Boolean) {
            try {
                readingMarks.setBookmark(book.id, page, enabled)
                bookmarks = if (!enabled) bookmarks - page else (bookmarks + page).sorted()
            } finally { bookMarkBusy = false }
        }
        act {
            try {
                set(!marked)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                if (snack.showSnackbar("书签保存失败", "重试", duration = SnackbarDuration.Short) ==
                    SnackbarResult.ActionPerformed) bookmark(page,marked)
                return@act
            }
            val message = if (marked) "第 $page 段已移除书签" else "第 $page 段已加入书签"
            if (snack.showSnackbar(message, "撤销", duration = SnackbarDuration.Short) ==
                SnackbarResult.ActionPerformed && !bookMarkBusy) {
                bookMarkBusy = true
                set(marked)
            }
        }
    }
    Box(Modifier.fillMaxSize()) {
        if (doc == null) {
            if (s.error == null) CircularProgressIndicator(Modifier.align(Alignment.Center))
        } else {
            LazyColumn(state = s.list, contentPadding = PaddingValues(horizontal = 22.dp),
                modifier = Modifier.fillMaxSize().readingGestures(s)) {
                items(doc.size) { index ->
                    val page = index + 1
                    var model by remember(page) { mutableStateOf(s.pages.cached(page)) }
                    val loaded = model
                    if (loaded == null) {
                        Spacer(Modifier.height((size * spacing / 100f).dp))
                        LaunchedEffect(page,retry) {
                            s.attempt { model = withContext(Dispatchers.IO) { s.pages.load(page) } }
                        }
                    } else Paragraph(s,page,loaded,size,spacing,mono)
                }
            }
            val selected = s.selection
            val search = s.search
            when {
                selected != null -> SelectionTools(s,selected,
                    copy = { act { clipboard.setText(AnnotatedString(s.note().quote)); clearSelection() } },
                    highlight = {
                        act {
                            val mark = s.note().copy(highlight = true)
                            val saved = withContext(Dispatchers.IO) { library.saveNote(mark) }
                            clearSelection()
                            s.refresh()
                            if (snack.showSnackbar("高亮已存本机", "撤销", duration = SnackbarDuration.Short) ==
                                SnackbarResult.ActionPerformed) {
                                withContext(Dispatchers.IO) { library.deleteNote(saved) }
                                s.refresh()
                            }
                        }
                    },
                    note = { act { s.edit = s.note() } })
                search != null -> SearchText(s,search)
                chrome.bars -> {
                    val page = s.list.firstVisibleItemIndex + 1
                    val marked = page in bookmarks
                    ReaderBars(
                        title = book.name, position = "第 ${page} 段", bookmarked = marked,
                        onBack = ::close, onSearch = s::beginSearch, onMore = { menu = true },
                        onNavigate = { contents = true }, onBookmark = { bookmark(page,marked) },
                        onNotes = { s.showNotes = true }, onSettings = { style = true },
                        canBookmark = s.indexReady && !bookMarkBusy && !s.temporary, canNote = s.indexReady,
                        canSearch = s.pending == null, current = page, total = doc.size,
                        onSeek = { s.jump(TextLocation(it)) }, onSeeking = { seeking = it },
                        backLabel = if (s.temporary) "返回" else "返回书架",
                        bookmarkLabel = if (marked) "取消第 ${page} 段书签" else "添加第 ${page} 段书签",
                        settingsLabel = "阅读排版", onNewNote = { act { s.edit = s.note() } }
                    )
                }
                s.temporary -> Surface(Modifier.align(Alignment.BottomCenter), tonalElevation = 4.dp) {
                    Column {
                        Text("临时查阅 · 续读仍在第 ${s.origin?.page ?: book.page} 段",
                            Modifier.padding(start = 12.dp, top = 8.dp), style = MaterialTheme.typography.labelMedium)
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            TextButton(onClick = ::close) { Text("返回") }
                            Text("第 ${s.list.firstVisibleItemIndex+1} 段", Modifier.weight(1f),
                                style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            TextButton(enabled = s.canResume, onClick = s::resume) { Text("从这里继续读") }
                        }
                    }
                }
                !s.indexReady -> Surface(Modifier.align(Alignment.BottomCenter)) {
                    Text(if (s.indexFailed) "索引失败 · 只读" else "索引重建中 · 暂不保存进度和标记",
                        style = MaterialTheme.typography.labelSmall)
                }
                else -> PositionHint(s)
            }
            SnackbarHost(snack, Modifier.align(Alignment.BottomCenter)
                .padding(bottom = if (chrome.bars || s.temporary) 116.dp else 0.dp))
        }
    }
    s.link?.let { TextLink(s,it) }
    if (contents && doc != null) TextContents(s, doc, bookmarks) { contents = false }
    if (menu && doc != null) UiSheet("文档工具", { menu = false }) {
        val format = when (book.format) {
            BookFormat.TXT -> "TXT"
            BookFormat.WEB -> "网页快照"
            else -> "Markdown"
        }
        Row(Modifier.padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Glyph(if (book.format == BookFormat.WEB) R.drawable.lc_globe else R.drawable.lc_file_text)
            Column(Modifier.padding(start = 12.dp)) {
                Text(book.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text("$format · ${doc.size} 段", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        HorizontalDivider()
        UiActionRow(R.drawable.lc_file_code, "格式转换", when (book.format) {
            BookFormat.TXT -> "PDF、MD"
            BookFormat.WEB -> "PDF、MD、TXT"
            else -> "PDF、HTML、TXT"
        }, chevron = true, enabled = s.indexReady) { menu = false; convert = true }
    }
    if (convert && doc != null) ConvertDialog(book, s.pages.file, close = { convert = false })
    if (s.showNotes) BookNotes(book, library, onReference = { note ->
        s.showNotes = false
        note.location()?.let { s.jump(it) } ?: run { s.error = "原段落已失效" }
    }, onClose = { s.showNotes = false; act { s.refresh() } })
    s.edit?.let { note ->
        NoteEditor(book, library, note) { s.edit = null; s.selection = null; s.extending = false; act { s.refresh() } }
    }
    if (style) UiSheet("阅读设置", ::finishStyle, done = true) {
        val colors = MaterialTheme.colorScheme
        Text("文字大小", style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("小", style = MaterialTheme.typography.labelMedium)
            Slider(size.toFloat(), onValueChange = { value ->
                preview(TypographyDraft(value.toInt(),spacing,mono))
            }, modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
                valueRange = 14f..30f, steps = 15, onValueChangeFinished = ::saveStyle)
            Text("$size sp", style = MaterialTheme.typography.labelLarge)
            Text("大", Modifier.padding(start = 12.dp))
        }
        Text("行距", style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant,
            modifier = Modifier.padding(vertical = 10.dp))
        val options = remember { (listOf(140,160,180,200) + spacing).distinct().sorted() }
        UiSegments(options.map { "${it / 100f} 倍" }, options.indexOf(spacing)) { index ->
            preview(TypographyDraft(size,options[index],mono))
            saveStyle()
        }
        PaperOptions(pdf = false)
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 12.dp)) {
            Text("等宽字体",Modifier.weight(1f))
            Switch(mono,onCheckedChange = { value ->
                preview(TypographyDraft(size,spacing,value))
                saveStyle()
            })
        }
    }
    s.error?.let { message ->
        AlertDialog(onDismissRequest = { s.error = null }, text = { Text(message) }, confirmButton = {
            if (s.indexFailed) TextButton(onClick = { s.error = null; back() }) { Text("返回书架") }
            else TextButton(onClick = { s.error = null; retry++ }) { Text("重试") }
        }, dismissButton = {
            TextButton(onClick = { s.error = null; if (doc == null) back() }) { Text("关闭") }
        })
    }
}


// Observe after the children: a link, scroll or selection owns the gesture first.
private fun Modifier.readingGestures(s: ReadingText) = pointerInput(s) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        var tap = true
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Final)
            val change = event.changes.firstOrNull { it.id == down.id } ?: break
            if (event.changes.size > 1 || (change.position - down.position).getDistance() > viewConfiguration.touchSlop) {
                s.tools.motion()
                break
            }
            if (change.isConsumed) tap = false
            if (!change.pressed) {
                if (tap && change.uptimeMillis - down.uptimeMillis < viewConfiguration.longPressTimeoutMillis) {
                    if (s.selection != null) {
                        s.selection = null
                        s.extending = false
                    } else if (s.search == null) s.tools.tap()
                }
                break
            }
        }
    }
}

@Composable
private fun BoxScope.PositionHint(s: ReadingText) {
    var show by remember { mutableStateOf(false) }
    LaunchedEffect(s) {
        snapshotFlow { s.list.firstVisibleItemIndex }.drop(1).collectLatest {
            show = true
            delay(900)
            show = false
        }
    }
    if (show) Surface(Modifier.align(Alignment.BottomEnd).padding(12.dp),
        color = MaterialTheme.colorScheme.inverseSurface, shape = MaterialTheme.shapes.small) {
        Text("第 ${s.list.firstVisibleItemIndex+1} 段", Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
private fun BoxScope.SelectionTools(s: ReadingText, selected: TextLocation,
                                   copy: () -> Unit, highlight: () -> Unit, note: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    var height by remember { mutableIntStateOf(0) }
    Surface(Modifier.align(Alignment.TopCenter).offset {
        val info = s.list.layoutInfo
        val rows = info.visibleItemsInfo.filter { it.index + 1 in selected.page..selected.endPage }
        val first = rows.firstOrNull()
        val last = rows.lastOrNull()
        fun lineY(page: Int, source: Int, bottom: Boolean): Int? {
            val layout = s.layouts[page] ?: return null
            val line = s.visible[page]?.line ?: return null
            val offset = (line.display(source) - if (bottom) 1 else 0).coerceAtLeast(0)
            val row = layout.getLineForOffset(offset)
            return (if (bottom) layout.getLineBottom(row) else layout.getLineTop(row)).toInt()
        }
        val top = if (first?.index == selected.page-1) first.offset + (lineY(selected.page,selected.start,false) ?: 0) else 0
        val bottom = if (last?.index == selected.endPage-1) last.offset +
            (lineY(selected.endPage,selected.end,true) ?: last.size) else info.viewportEndOffset
        IntOffset(0,toolbarTop(top,bottom,info.viewportEndOffset,height,16.dp.roundToPx()))
    }.onSizeChanged { height = it.height }, shape = MaterialTheme.shapes.medium, shadowElevation = 4.dp) {
        SelectionActions(copy, highlight.takeIf { s.indexReady }, note.takeIf { s.indexReady }) {
            Box {
                Action(R.drawable.lc_ellipsis_vertical, "更多选文操作") { menu = true }
                DropdownMenu(menu,{ menu=false }) {
                    DropdownMenuItem(text = { Text(if (s.extending) "结束扩选" else "跨段扩选") },
                        onClick = { s.extending = !s.extending; menu = false })
                }
            }
        }
    }
}

private fun TextLocation.part(page: Int, line: ReadLine): TextRange? {
    if (page !in this.page..endPage) return null
    return TextRange(if (page == this.page) line.display(start) else 0,
        if (page == endPage) line.display(end) else line.text.length)
}

private fun calloutAccent(kind: CalloutKind, dark: Boolean, colors: ColorScheme): Color = when (kind) {
    CalloutKind.NOTE -> colors.primary
    CalloutKind.TIP -> if (dark) Color(0xFF81C784) else Color(0xFF2E7D32)
    CalloutKind.WARNING -> if (dark) Color(0xFFFFB74D) else Color(0xFFB26A00)
    CalloutKind.IMPORTANT -> if (dark) Color(0xFFCE93D8) else Color(0xFF7B1FA2)
    CalloutKind.CAUTION, CalloutKind.DANGER -> colors.error
}

private fun calloutLabel(kind: CalloutKind) = when (kind) {
    CalloutKind.NOTE -> "说明"
    CalloutKind.TIP -> "提示"
    CalloutKind.WARNING -> "警告"
    CalloutKind.IMPORTANT -> "重要"
    CalloutKind.CAUTION -> "注意"
    CalloutKind.DANGER -> "危险"
}

@Composable
private fun CalloutHeader(kind: CalloutKind) {
    val dark = LocalReadAppearance.current.theme.dark
    val colors = MaterialTheme.colorScheme
    val accent = calloutAccent(kind, dark, colors)
    Row(Modifier.fillMaxWidth().padding(top = 8.dp)
        .background(accent.copy(alpha = if (dark) .20f else .12f))
        .drawBehind { drawRect(accent, size = Size(4.dp.toPx(), size.height)) }
        .padding(start = 15.dp, end = 10.dp, top = 6.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(calloutLabel(kind), color = accent, fontWeight = FontWeight.Bold,
            style = MaterialTheme.typography.labelLarge)
    }
}

private fun bulletGlyph(level: Int) = when (level) { 1 -> "•"; 2 -> "◦"; else -> "▪" }

@Composable
private fun TaskCheckbox(checked: Boolean) {
    val accent = MaterialTheme.colorScheme.primary
    val outline = MaterialTheme.colorScheme.outline
    Canvas(Modifier.size(18.dp)) {
        val width = 1.7.dp.toPx()
        drawRoundRect(color = if (checked) accent else outline,
            cornerRadius = CornerRadius(3.dp.toPx(), 3.dp.toPx()), style = Stroke(width = width))
        if (checked) {
            val px = width + .5.dp.toPx()
            drawLine(accent, Offset(size.width * .22f, size.height * .52f), Offset(size.width * .43f, size.height * .74f),
                strokeWidth = px, cap = StrokeCap.Round)
            drawLine(accent, Offset(size.width * .43f, size.height * .74f), Offset(size.width * .80f, size.height * .27f),
                strokeWidth = px, cap = StrokeCap.Round)
        }
    }
}

@Composable
private fun ParagraphPictures(s: ReadingText, line: ReadLine, model: ParagraphModel) {
    for (mark in line.marks) if (mark.kind == InlineMark.Kind.IMAGE)
        TextPicture(s, requireNotNull(mark.url), line.text.substring(mark.start, mark.end), model.pictures[mark.url])
}

@Composable
private fun Paragraph(s: ReadingText, page: Int, model: ParagraphModel, size: Int, spacing: Int, mono: Boolean) {
    val line = model.line
    val block = model.block
    val selection = s.selection?.part(page,line) ?: TextRange.Zero
    val target = s.target?.part(page,line)
    val color = MaterialTheme.colorScheme
    val highlights = s.marks
    val dark = LocalReadAppearance.current.theme.dark
    val scale = when (line.heading) { 0 -> size; 1 -> size + 8; 2 -> size + 5; else -> size + 2 }
    val styled = remember(model,selection,target,highlights,color,dark,scale) { buildAnnotatedString {
        append(line.text)
        for (span in line.marks) {
            val style = when(span.kind) {
                InlineMark.Kind.BOLD -> SpanStyle(fontWeight=FontWeight.Bold)
                InlineMark.Kind.ITALIC -> SpanStyle(fontStyle=FontStyle.Italic)
                InlineMark.Kind.CODE -> SpanStyle(fontFamily=FontFamily.Monospace,background=color.surfaceVariant)
                InlineMark.Kind.MATH -> SpanStyle(fontFamily=FontFamily.Serif)
                InlineMark.Kind.STRIKE -> SpanStyle(textDecoration=TextDecoration.LineThrough)
                InlineMark.Kind.SUB -> SpanStyle(fontSize = (scale * .72f).sp, baselineShift = BaselineShift.Subscript)
                InlineMark.Kind.SUP -> SpanStyle(fontSize = (scale * .72f).sp, baselineShift = BaselineShift.Superscript)
                InlineMark.Kind.FOOTNOTE -> SpanStyle(fontSize = (scale * .72f).sp,
                    baselineShift = BaselineShift.Superscript, color = color.primary)
                InlineMark.Kind.IMAGE -> SpanStyle(color = color.onSurfaceVariant)
                else -> SpanStyle(color=color.primary,textDecoration=TextDecoration.Underline)
            }
            addStyle(style,span.start,span.end)
            if ((span.kind == InlineMark.Kind.LINK || span.kind == InlineMark.Kind.FOOTNOTE) && span.url != null) {
                addStringAnnotation("link",requireNotNull(span.url),span.start,span.end)
            }
        }
        for (range in model.keywords)
            addStyle(SpanStyle(color=color.primary,fontWeight=FontWeight.Bold),range.first,range.last+1)
        fun mark(range: TextRange?, style: SpanStyle) {
            if (range != null && !range.collapsed) addStyle(style,range.min,range.max)
        }
        val ink = if (dark) Color(0xff554324) else Color(0xffffedb1)
        for (note in highlights.on(page)) mark(note.part(page,line),SpanStyle(background=ink))
        mark(target,SpanStyle(background=if (dark) Color(0xff76551d) else Color(0xffffdd80),color=color.onSurface))
        mark(selection,SpanStyle(background=ink, color = color.onSurface))
    } }
    val x = if (line.horizontal) rememberScrollState() else null
    if (x != null && target != null) {
        LaunchedEffect(target) {
            withFrameNanos { }
            val layout = s.layouts[page] ?: return@LaunchedEffect
            x.scrollTo(layout.getHorizontalPosition(target.min, true).toInt().coerceAtLeast(0))
        }
    }
    DisposableEffect(page, model) {
        s.visible[page] = model
        onDispose { s.layouts.remove(page); s.visible.remove(page) }
    }
    fun select(from: Int, to: Int) {
        s.tools.motion()
        val prior = s.selection
        if (from == to) {
            if (!s.extending) s.selection = null
            return
        }
        val next = TextLocation(page,line.source(from),line.source(to,true))
        s.selection = when {
            !s.extending || prior == null -> next
            page < prior.page -> next.copy(end=prior.end,endPage=prior.endPage)
            page > prior.page -> prior.copy(end=next.end,endPage=page)
            else -> next
        }
    }

    val style = TextStyle(color = color.onSurface, fontSize = scale.sp, lineHeight = (scale * spacing / 100f).sp,
        fontFamily = when {
            line.horizontal || mono -> FontFamily.Monospace
            line.heading > 0 -> FontFamily.SansSerif
            else -> FontFamily.Serif
        },
        fontWeight = if (line.heading > 0) FontWeight.Bold else FontWeight.Normal)

    val blockMath = block.kind == TextKind.MATH && block.group > 0
    val inlineMath = line.marks.any { it.kind == InlineMark.Kind.MATH }
    // A selection that reaches a formula group must reveal the whole group's source (so it can
    // be highlighted and the quote only contains visible text). A non-empty target (search hit,
    // note anchor) also needs the source row. A plain jump target stays collapsed/zero-length
    // and keeps the formula image.
    val blockSelected = blockMath && formulaGroupSelected(s.selection, block.group, model.mathEnd)
    val pointedAt = target != null && !target.collapsed
    val formulaEligible = (blockMath || inlineMath) && when {
        blockMath -> !blockSelected && !pointedAt
        else -> target == null && selection.collapsed && !s.extending && line.marks.none { it.kind == InlineMark.Kind.LINK }
    }
    // One content renderer shared by plain rows and decorated rows (bullet/task/footnote/quote).
    // Formula rows must not skip the surrounding list/quote/checkbox chrome.
    val drawContent: @Composable (Modifier) -> Unit = { contentModifier ->
        if (formulaEligible && FormulaLine(s, page, styled, model, style)) {
            // FormulaLine draws its own row.
        } else {
            SelectableLine(s, styled, contentModifier, style, selection, ::select) { s.layouts[page] = it }
        }
    }

    // Structural rows first: they do not participate in text selection or formula typesetting.
    if (line.rule) {
        HorizontalDivider(Modifier.padding(vertical = 12.dp), color = color.outlineVariant)
        return
    }
    // A search hit / note anchor inside a Mermaid fence needs the source lines, not a diagram
    // that would hide the matched page (the whole group reveals together).
    val selected = s.selection
    val focused = s.target
    val mermaidSource = model.mermaidGroup && (
        (focused != null && focused.page > block.group && focused.page <= model.fenceEnd) ||
        (selected != null && selected.page <= model.fenceEnd && selected.endPage >= block.group + 1))
    if (block.kind == TextKind.FENCE || block.kind == TextKind.CODE) {
        if (model.mermaidGroup && !mermaidSource) {
            if (page == block.group) MermaidBlock(s, page, model)
            return
        }
        if (block.kind == TextKind.FENCE) {
            if (page == block.group) CodeBlockHeader(s, page, model.fenceLanguage)
            return
        }
    }
    if (line.calloutHeader) {
        CalloutHeader(requireNotNull(line.callout))
        return
    }
    if (block.kind == TextKind.TABLE && !block.continues && block.lineOffset == 0 && line.text.count { it == '|' } <= 96) {
        TableRow(s, page, model, styled, style, selection, ::select)
        return
    }
    val footnoteLabel = line.footnote
    if (footnoteLabel != null) {
        Row(Modifier.fillMaxWidth().padding(top = 2.dp), verticalAlignment = Alignment.Top) {
            Text("[$footnoteLabel]", Modifier.padding(end = 6.dp, top = 2.dp),
                style = style.copy(fontSize = (scale * .8f).sp, fontWeight = FontWeight.Bold, color = color.primary))
            Box(Modifier.weight(1f)) { drawContent(Modifier.fillMaxWidth()) }
        }
        ParagraphPictures(s, line, model)
        return
    }

    if (line.bullet > 0 || line.task != null) {
        val level = line.bullet.coerceAtLeast(1)
        val task = line.task
        Row(Modifier.fillMaxWidth().padding(start = (12 + 16 * (level - 1)).dp)) {
            Box(Modifier.width(22.dp).padding(top = 4.dp)) {
                if (task != null) TaskCheckbox(task)
                else Text(bulletGlyph(level), style = style.copy(color = color.primary))
            }
            Box(Modifier.weight(1f)) { drawContent(Modifier.fillMaxWidth()) }
        }
        ParagraphPictures(s, line, model)
        return
    }

    val quoteDepth = line.quote.coerceAtLeast(if (block.kind == TextKind.QUOTE) 1 else 0)
    val callout = line.callout
    val accent = if (callout != null) calloutAccent(callout, dark, color) else null
    val startIndent = when {
        quoteDepth > 0 -> 12 * (quoteDepth - 1)
        line.ordered > 0 -> 12 + 16 * (line.ordered - 1)
        line.list -> 12
        else -> 0
    }
    var modifier = Modifier.fillMaxWidth().padding(start = startIndent.dp)
    if (quoteDepth > 0 || callout != null) {
        val bg = if (accent != null) accent.copy(alpha = if (dark) .20f else .12f)
                 else color.secondaryContainer.copy(alpha = .3f)
        val bar = accent ?: color.primary.copy(alpha = .55f)
        modifier = modifier
            .background(bg)
            .drawBehind { drawRect(bar, topLeft = Offset.Zero, size = Size(3.dp.toPx(), this.size.height)) }
            .padding(start = 13.dp, end = 6.dp, top = if (callout != null) 2.dp else 1.dp,
                bottom = if (callout != null) 2.dp else 1.dp)
    }
    val lineModifier = if (x != null) modifier.background(color.surfaceVariant).horizontalScroll(x) else modifier
    val probe = TextFrameProbe.observer
    val measured = if (probe == null) lineModifier else {
        val view = LocalView.current
        lineModifier.onGloballyPositioned { coordinates ->
            probe(s, page, view, coordinates)
        }
    }
    drawContent(measured)
    ParagraphPictures(s, line, model)
}

/** Leave reading rows light. Only the selected row needs a native editable selection controller. */
@Composable
internal fun SelectableLine(s: ReadingText, text: AnnotatedString, modifier: Modifier, style: TextStyle, selection: TextRange,
                            select: (Int,Int) -> Unit, fillWidth: Boolean = false, onLayout: (TextLayoutResult) -> Unit = {}) {
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    val current by rememberUpdatedState(select)
    val update: (TextLayoutResult) -> Unit = { layout = it; onLayout(it); ReaderPerf.mark("layout") }
    var dragging by remember { mutableStateOf(false) }
    val fill = if (fillWidth) Modifier.fillMaxWidth() else Modifier
    val links = if (!text.hasStringAnnotations("link",0,text.length)) Modifier else Modifier.pointerInput(text) {
        awaitEachGesture {
            val down = awaitFirstDown()
            val up = waitForUpOrCancellation() ?: return@awaitEachGesture
            if (up.uptimeMillis - down.uptimeMillis >= viewConfiguration.longPressTimeoutMillis ||
                s.selection != null || s.search != null) return@awaitEachGesture
            val row = layout ?: return@awaitEachGesture
            val i = row.getOffsetForPosition(up.position)
            val hit = sequenceOf(i, i-1).filter { it in text.indices && row.getBoundingBox(it).contains(up.position) }
                .mapNotNull { text.getStringAnnotations("link",it,it+1).firstOrNull() }.firstOrNull()
            if (hit != null) {
                up.consume()
                s.tools.motion()
                s.link = hit.item
            }
        }
    }
    Box(modifier.then(links).pointerInput(text.text) {
        var word = TextRange.Zero
        detectDragGesturesAfterLongPress(onDragStart = { offset ->
            val row = layout
            if (row != null && text.isNotEmpty()) {
                dragging = true
                word = row.getWordBoundary(row.getOffsetForPosition(offset).coerceAtMost(text.lastIndex))
                current(word.min,word.max)
            }
        }, onDragEnd = { dragging = false }, onDragCancel = { dragging = false }) { change, _ ->
            val end = layout?.getOffsetForPosition(change.position)
            if (dragging && end != null) current(minOf(word.min,end),maxOf(word.max,end))
        }
    }) {
        if (selection.collapsed || dragging) BasicText(text,modifier=fill,style=style,onTextLayout=update)
        else {
            BasicTextField(value=TextFieldValue(text,selection),readOnly=true,modifier=fill,textStyle=style,
                onValueChange={ select(it.selection.min,it.selection.max) }, onTextLayout=update)
        }
    }
}

/** True when a non-collapsed user selection intersects the page range of a block formula group. */
internal fun formulaGroupSelected(selection: TextLocation?, group: Int, mathEnd: Int): Boolean {
    if (selection == null || group <= 0 || mathEnd < group) return false
    if (selection.page == selection.endPage && selection.start == selection.end) return false
    return selection.page <= mathEnd && selection.endPage >= group
}
