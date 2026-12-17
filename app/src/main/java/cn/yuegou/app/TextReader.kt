package cn.yuegou.app

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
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
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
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
import cn.yuegou.engine.TextDocument
import cn.yuegou.engine.TextLocation
import cn.yuegou.storage.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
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
    val visible = mutableStateMapOf<Int,ReadLine>()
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
    var undo by mutableStateOf<PersonalNote?>(null)
    var rawFormula by mutableIntStateOf(-1)
    var stable: TextLocation? = null
    var showNotes by mutableStateOf(false)
    var edit by mutableStateOf<PersonalNote?>(null)
    var query by mutableStateOf<String?>(null)
    var searchStart: TextLocation? = null
    var searchTarget: TextLocation? = null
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
    val temporary get() = external || origin != null


    fun position(): TextLocation {
        val page = list.firstVisibleItemIndex + 1
        val layout = layouts[page]
        val line = layout?.getLineForVerticalPosition(list.firstVisibleItemScrollOffset.toFloat())
        val offset = if (line != null) layout.getLineStart(line) else 0
        val row = visible[page] ?: return stable ?: TextLocation(book.page,book.offset)
        return TextLocation(page,row.source(offset.coerceAtMost(row.text.length)))
    }

    fun jump(where: TextLocation) {
        if (!temporary) origin = position()
        target = where
        pending = where
        selection = null
        extending = false
    }

    fun search() {
        if (query == null) {
            searchStart = position()
            searchTarget = target
            query = ""
        }
    }

    fun endSearch() {
        query = null
        pending = searchStart
        target = searchTarget
        if (searchTarget == null && !external) origin = null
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
        if (!indexReady || temporary || document == null || pending != null || query != null || list.layoutInfo.visibleItemsInfo.isEmpty()) return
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
        if (!s.temporary && s.query == null && s.pending == null) s.pending = s.stable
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
            s.query != null -> s.endSearch()
            s.origin != null -> { s.pending = s.origin; s.origin = null; s.target = null }
            else -> leave(back)
        }
    }
    BackHandler { close() }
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
        }
    }
    LaunchedEffect(doc, s.pending, size, spacing, mono, prefs != null, retry) {
        val where = s.pending ?: return@LaunchedEffect
        if (doc == null || prefs == null) return@LaunchedEffect
        if (where.page !in 1..doc.size) {
            s.error = "原段落已失效"
            return@LaunchedEffect
        }
        if (where.start > 0 || s.list.firstVisibleItemIndex != where.page - 1 || s.list.firstVisibleItemScrollOffset != 0)
            s.list.scrollToItem(where.page - 1)
        val row = snapshotFlow {
            val visible = s.visible[where.page]
            val outside = s.list.layoutInfo.visibleItemsInfo.none { it.index == where.page - 1 }
            visible to (s.list.isScrollInProgress || outside)
        }.first { (line,moved) -> line != null || moved }.first
        withFrameNanos { }
        if (s.pending !== where) return@LaunchedEffect
        val layout = s.layouts[where.page]
        if (row != null && layout != null && where.start > 0 && !s.list.isScrollInProgress) {
            val index = row.display(where.start)
            val y = layout.getLineTop(layout.getLineForOffset(index))
            s.list.scrollToItem(where.page - 1, y.toInt())
        }
        if (s.pending === where) s.pending = null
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
                    s.pages.prepare(next,direction,screen.coerceAtLeast(16),currentCoroutineContext(),true)
                }
            }
        }
    }
    LaunchedEffect(doc, s.pending, s.temporary, s.query != null, s.indexReady) {
        if (!s.indexReady || doc == null || s.pending != null || s.temporary || s.query != null) return@LaunchedEffect
        withFrameNanos { }
        snapshotFlow { !s.list.isScrollInProgress && s.visible.containsKey(s.list.firstVisibleItemIndex+1) }
            .filter { it }.collect { s.attempt { s.commit() } }
    }
    Column(Modifier.fillMaxSize().imePadding()) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            TextButton(onClick = { close() }) { Text(if (s.temporary) "返回" else "返回书架") }
            Text(book.name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (doc != null && !s.temporary && s.indexReady) {
                val page = s.list.firstVisibleItemIndex + 1
                val marked = page in bookmarks
                Action(R.drawable.lc_bookmark, if (marked) "取消第 ${page} 段书签" else "添加第 ${page} 段书签") {
                    act {
                        readingMarks.setBookmark(book.id, page, !marked)
                        bookmarks = readingMarks.bookmarks(book.id)
                    }
                }
            }
            TextButton(onClick = { style = true }) { Text("排版") }
        }
        if (doc != null) {
            if (s.temporary) Row(verticalAlignment = Alignment.CenterVertically) {
                Text("临时查阅 · 续读仍在第 ${s.origin?.page ?: book.page} 段", Modifier.weight(1f).padding(start = 12.dp),
                    style = MaterialTheme.typography.labelMedium)
                TextButton(onClick = {
                    s.external = false; s.origin = null; s.target = null; s.query = null
                }) { Text("从这里继续读") }
            }
            if (!s.indexReady) Text(if (s.indexFailed) "索引失败 · 只读" else "索引重建中 · 暂不保存进度和标记",
                style = MaterialTheme.typography.labelSmall)
            if (s.query != null) SearchText(s)
            LazyColumn(state = s.list, contentPadding = PaddingValues(horizontal = 16.dp),
                modifier = Modifier.weight(1f).fillMaxWidth()) {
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
            HorizontalDivider()
            Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
                if (s.selection != null) {
                    TextButton(onClick = { act { clipboard.setText(AnnotatedString(s.note().quote)); s.selection = null; s.extending = false } }) { Text("复制") }
                    TextButton(enabled = s.indexReady, onClick = {
                        act {
                            val mark = s.note().copy(highlight = true)
                            s.undo = withContext(Dispatchers.IO) { library.saveNote(mark) }
                            s.selection = null
                            s.extending = false
                            s.refresh()
                        }
                    }) { Text("高亮") }
                } else {
                    Text("第 ${s.list.firstVisibleItemIndex + 1} 段", Modifier.padding(start = 12.dp))
                    s.undo?.let { item ->
                        TextButton(onClick = { act {
                            withContext(Dispatchers.IO) { library.deleteNote(item) }
                            s.undo = null
                            s.refresh()
                        } }) { Text("撤销高亮") }
                    }
                    TextButton(onClick = { s.search() }) { Text("搜索") }
                }
                TextButton(enabled = s.indexReady, onClick = { act { s.edit = s.note() } }) { Text("记笔记") }
                if (s.selection != null) TextButton(onClick = { s.extending = !s.extending }) {
                    Text(if (s.extending) "结束扩选" else "跨段扩选")
                }
                TextButton(enabled = s.indexReady, onClick = { s.showNotes = true }) { Text("本书笔记") }
                if (book.format != BookFormat.TXT) TextButton(enabled = s.indexReady, onClick = { contents = true }) { Text("目录") }
                TextButton(enabled = s.indexReady, onClick = { convert = true }) { Text("格式转换") }
            }
        } else if (s.error == null) CircularProgressIndicator(Modifier.align(Alignment.CenterHorizontally))
    }
    if (contents && doc != null) TextContents(s, doc) { contents = false }
    if (convert && doc != null) ConvertDialog(book, s.pages.file, close = { convert = false })
    if (s.showNotes) BookNotes(book, library, onReference = { note ->
        s.showNotes = false
        note.location()?.let { s.jump(it) } ?: run { s.error = "原段落已失效" }
    }, onClose = { s.showNotes = false; act { s.refresh() } })
    s.edit?.let { note ->
        NoteEditor(book, library, note) { s.edit = null; s.selection = null; s.extending = false; act { s.refresh() } }
    }
    if (style) AlertDialog(onDismissRequest = ::finishStyle, title = { Text("阅读排版") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            Text("字号 $size")
            Slider(size.toFloat(), onValueChange = { value ->
                preview(TypographyDraft(value.toInt(),spacing,mono))
            }, valueRange = 14f..30f, steps = 15, onValueChangeFinished = ::saveStyle)
            Text("行距 $spacing%")
            Slider(spacing.toFloat(), onValueChange = { value ->
                preview(TypographyDraft(size,value.toInt(),mono))
            }, valueRange = 120f..220f, steps = 9, onValueChangeFinished = ::saveStyle)
            AppearanceButton()
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("等宽字体",Modifier.weight(1f))
                Switch(mono,onCheckedChange = { value ->
                    preview(TypographyDraft(size,spacing,value))
                    saveStyle()
                })
            }
            if (bookmarks.isNotEmpty()) {
                Text("书签", style = MaterialTheme.typography.titleMedium)
                for (page in bookmarks) TextButton(onClick = {
                    finishStyle()
                    s.pending = TextLocation(page)
                }) { Text("第 ${page} 段") }
            }
        }
    }, confirmButton = { TextButton(onClick = ::finishStyle) { Text("完成") } })
    s.error?.let { message ->
        AlertDialog(onDismissRequest = { s.error = null }, text = { Text(message) }, confirmButton = {
            if (s.indexFailed) TextButton(onClick = { s.error = null; back() }) { Text("返回书架") }
            else TextButton(onClick = { s.error = null; retry++ }) { Text("重试") }
        }, dismissButton = {
            TextButton(onClick = { s.error = null; if (doc == null) back() }) { Text("关闭") }
        })
    }
}

@Composable
private fun SearchText(s: ReadingText) {
    val query = s.query.orEmpty()
    val hits = remember(query) { mutableStateListOf<TextLocation>() }
    var index by remember(query) { mutableIntStateOf(0) }
    var complete by remember(query) { mutableStateOf(false) }
    var limited by remember(query) { mutableStateOf(false) }
    var scanned by remember(query) { mutableIntStateOf(0) }
    val next = remember(query) { Channel<Unit>(1) }
    LaunchedEffect(query) {
        if (query.isEmpty()) return@LaunchedEffect
        delay(80)
        s.attempt {
            withContext(Dispatchers.IO) {
                val job = currentCoroutineContext()
                s.source.cursor().use { cursor ->
                    val scan = TextDocument(cursor.size) { page ->
                        job.ensureActive()
                        if (page % 4096 == 0 || page == 2) scanned = page - 1
                        cursor[page].project(s.book.format)
                    }
                    val results = ArrayList<TextLocation>(100)
                    var count = 0
                    suspend fun publish(done: Boolean = false, more: Boolean = false) {
                        withContext(Dispatchers.Main) {
                            if (s.query != query) throw CancellationException()
                            if (hits.isEmpty() && results.isNotEmpty()) s.jump(results.first())
                            hits.addAll(results)
                            results.clear()
                            limited = more
                            complete = done
                        }
                    }
                    // A suspended iterator retains the partial KMP match and original source offsets.
                    for (hit in scan.matches(query) { job.ensureActive() }) {
                        if (count > 0 && count % 1000 == 0) {
                            publish(more = true)
                            next.receive()
                        }
                        results.add(hit)
                        count++
                        if (count == 1 || count % 100 == 0) publish()
                    }
                    runInterruptible { cursor.awaitComplete() }
                    publish(done = true)
                }
            }
        }
    }
    OutlinedTextField(value = query, onValueChange = { s.query = it }, label = { Text("书内搜索") },
        maxLines = 2, modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp))
    Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
        Text(when {
            query.isEmpty() -> ""
            hits.isEmpty() -> if (complete) "无匹配" else "搜索中"
            else -> "${index + 1}/${hits.size}" + if (complete) "" else " · 部分结果"
        }, Modifier.padding(start = 12.dp))
        if (!complete && query.isNotEmpty() && scanned > 0) Text("已扫描至第 ${scanned} 段")
        for (step in listOf(-1, 1)) TextButton(enabled = hits.isNotEmpty(), onClick = {
            index = (index + step + hits.size) % hits.size
            s.jump(hits[index])
        }) { Text(if (step < 0) "上一处" else "下一处") }
        if (limited) TextButton(onClick = { next.trySend(Unit); limited = false }) { Text("更多结果") }
        TextButton(onClick = s::endSearch) { Text("关闭") }
    }
    hits.getOrNull(index)?.let { hit ->
        val line = s.visible[hit.page] ?: s.pages.cached(hit.page)?.line ?: return@let
        val from = (line.display(hit.start) - 16).coerceAtLeast(0)
        val to = (from + 60).coerceAtMost(line.text.length)
        Text("第 ${hit.page} 段 · " + line.text.substring(from, to), Modifier.padding(horizontal = 12.dp),
            maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
    }
}

private fun TextLocation.part(page: Int, line: ReadLine): TextRange? {
    if (page !in this.page..endPage) return null
    return TextRange(if (page == this.page) line.display(start) else 0,
        if (page == endPage) line.display(end) else line.text.length)
}

@Composable
private fun Paragraph(s: ReadingText, page: Int, model: ParagraphModel, size: Int, spacing: Int, mono: Boolean) {
    val line = model.line
    val block = model.block
    val selection = s.selection?.part(page,line) ?: TextRange.Zero
    val target = s.target?.part(page,line)
    val color = MaterialTheme.colorScheme
    val highlights = s.marks
    val styled = remember(model,selection,target,highlights,color) { buildAnnotatedString {
        append(line.text)
        for (span in line.marks) {
            val style = when(span.kind) {
                InlineMark.Kind.BOLD -> SpanStyle(fontWeight=FontWeight.Bold)
                InlineMark.Kind.ITALIC -> SpanStyle(fontStyle=FontStyle.Italic)
                InlineMark.Kind.CODE -> SpanStyle(fontFamily=FontFamily.Monospace,background=color.surfaceVariant)
                InlineMark.Kind.MATH -> SpanStyle(fontFamily=FontFamily.Serif)
                else -> SpanStyle(color=color.primary,textDecoration=TextDecoration.Underline)
            }
            addStyle(style,span.start,span.end)
        }
        for (range in model.keywords)
            addStyle(SpanStyle(color=color.primary,fontWeight=FontWeight.Bold),range.first,range.last+1)
        fun mark(range: TextRange?, style: SpanStyle) {
            if (range != null && !range.collapsed) addStyle(style,range.min,range.max)
        }
        for (note in highlights.on(page)) mark(note.part(page,line),SpanStyle(background=color.tertiary.copy(alpha=.24f)))
        mark(target,SpanStyle(background=color.primary,color=color.onPrimary))
        mark(selection,SpanStyle(background=color.primary.copy(alpha=.24f)))
    } }
    val scale = when (line.heading) { 0 -> size; 1 -> size + 8; 2 -> size + 5; else -> size + 2 }
    val x = if (line.horizontal) rememberScrollState() else null
    if (x != null && target != null) {
        LaunchedEffect(target) {
            withFrameNanos { }
            val layout = s.layouts[page] ?: return@LaunchedEffect
            x.scrollTo(layout.getHorizontalPosition(target.min, true).toInt().coerceAtLeast(0))
        }
    }
    DisposableEffect(page) {
        s.visible[page] = line
        onDispose { s.layouts.remove(page); s.visible.remove(page) }
    }
    fun select(from: Int, to: Int) {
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
        fontFamily = if (line.horizontal || mono) FontFamily.Monospace else FontFamily.Default,
        fontWeight = if (line.heading > 0) FontWeight.Bold else FontWeight.Normal)
    if (block.kind == TextKind.TABLE && !block.continues && block.lineOffset == 0 && line.text.count { it == '|' } <= 96) {
        TableRow(s,block,styled,style,selection,::select)
        return
    }
    if (block.kind == TextKind.FENCE && page == block.group) CodeCopy(s, page)
    if (target == null && selection.collapsed && !s.extending &&
        (block.kind == TextKind.MATH || line.marks.any { it.kind == InlineMark.Kind.MATH }) &&
        FormulaLine(s,page,styled,model,style)) return
    val modifier = Modifier.fillMaxWidth().padding(start = if (line.list || block.kind == TextKind.QUOTE) 12.dp else 0.dp)
        .then(if (x != null) Modifier.background(color.surfaceVariant).horizontalScroll(x)
        else if (block.kind == TextKind.QUOTE) Modifier.background(color.secondaryContainer.copy(alpha=.3f)) else Modifier)
    val probe = TextFrameProbe.observer
    val measured = if (probe == null) modifier else {
        val view = LocalView.current
        modifier.onGloballyPositioned { coordinates ->
            probe(s, page, view, coordinates)
        }
    }
    SelectableLine(styled,measured,style,selection,::select) { s.layouts[page] = it }
    for (mark in line.marks) when (mark.kind) {
        InlineMark.Kind.LINK -> TextLink(s,requireNotNull(mark.url))
        InlineMark.Kind.IMAGE -> TextPicture(s,requireNotNull(mark.url),line.text.substring(mark.start,mark.end),model.pictures[mark.url])
        else -> Unit
    }
}

/** Leave reading rows light. Only the selected row needs a native editable selection controller. */
@Composable
internal fun SelectableLine(text: AnnotatedString, modifier: Modifier, style: TextStyle, selection: TextRange,
                            select: (Int,Int) -> Unit, onLayout: (TextLayoutResult) -> Unit = {}) {
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    val current by rememberUpdatedState(select)
    val update: (TextLayoutResult) -> Unit = { layout = it; onLayout(it); ReaderPerf.mark("layout") }
    var dragging by remember { mutableStateOf(false) }
    Box(modifier.pointerInput(text.text) {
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
        if (selection.collapsed || dragging) BasicText(text,style=style,onTextLayout=update)
        else {
            BasicTextField(value=TextFieldValue(text,selection),readOnly=true,textStyle=style,
                onValueChange={ select(it.selection.min,it.selection.max) }, onTextLayout=update)
        }
    }
}
