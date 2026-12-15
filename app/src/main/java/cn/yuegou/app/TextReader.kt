package cn.yuegou.app

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import cn.yuegou.engine.InlineMark
import cn.yuegou.engine.ReadLine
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

internal class ReadingText(val book: Book, val library: Library, reference: PersonalNote?) : ViewModel() {
    lateinit var source: TextIndex
    var selectionReady by mutableStateOf(book.offset > 0 || reference != null)
    private var opening = false
    fun open() {
        if (opening || document != null) return
        opening = true
        val first = pending?.page ?: book.page
        viewModelScope.launch {
            var loaded: TextIndex? = null
            try {
                withContext(Dispatchers.IO) {
                    loaded = library.textIndex(book)
                    loaded?.get(first)
                }
                val index = requireNotNull(loaded)
                source = index
                document = TextDocument(index.size) { page ->
                    val block = index[page]
                    when {
                        book.format == BookFormat.TXT -> ReadLine(block.text,continues=block.continues)
                        block.kind == TextKind.CODE || block.kind == TextKind.FENCE || block.kind == TextKind.TABLE ->
                            ReadLine(block.text,horizontal=true,continues=block.continues)
                        else -> TextDocument.markdown(block.text,block.continues)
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
    var marks by mutableStateOf<List<PersonalNote>>(emptyList())
    var error by mutableStateOf<String?>(null)
    private var opened = false
    private val writer = Mutex()
    val temporary get() = external || origin != null

    init { open() }

    fun position(): TextLocation {
        val page = list.firstVisibleItemIndex + 1
        val layout = layouts[page]
        val line = layout?.getLineForVerticalPosition(list.firstVisibleItemScrollOffset.toFloat())
        val offset = if (line != null) layout.getLineStart(line) else 0
        val row = document?.get(page)
        return TextLocation(page,row?.source(offset.coerceAtMost(row.text.length)) ?: 0)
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

    fun note(): PersonalNote {
        val s = selection
        return PersonalNote(book.id, s?.page ?: position().page, book.revision,
            quote = s?.let { requireNotNull(document?.selection(it)) { "原选区已失效" } }.orEmpty(),
            start = s?.start, end = s?.end, endPage = s?.endPage?.takeIf { it != s.page })
    }

    suspend fun refresh() {
        marks = withContext(Dispatchers.IO) { library.notes(book.id).filter { it.highlight && it.page != null } }
    }

    suspend fun commit() {
        if (temporary || document == null || pending != null || query != null || list.layoutInfo.visibleItemsInfo.isEmpty()) return
        val at = position()
        stable = at
        writer.withLock {
            withContext(Dispatchers.IO + NonCancellable) {
                if (!opened) library.markOpened(book)
                library.progress(book, at.page, at.start)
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
    val size = prefs?.get(sizeKey) ?: 18
    val spacing = prefs?.get(spacingKey) ?: 160
    val mono = prefs?.get(monoKey) ?: false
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
    val width = LocalConfiguration.current.screenWidthDp
    LaunchedEffect(width,size,spacing,mono) {
        if (!s.temporary && s.query == null && s.pending == null) s.pending = s.stable
    }
    fun act(block: suspend () -> Unit) { scope.launch { s.attempt(block) } }
    fun leave(next: () -> Unit) {
        if (s.edit != null) {
            leaveCancelled()
            s.error = "请先完成当前笔记"
        } else act {
            try { s.commit() }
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
            if (event == Lifecycle.Event.ON_STOP) s.background()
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
            if (retry != 0) s.open()
            s.refresh()
            bookmarks = readingMarks.bookmarks(book.id)
        }
    }
    LaunchedEffect(doc, s.pending, size, spacing, mono, prefs != null) {
        val where = s.pending ?: return@LaunchedEffect
        if (doc == null || prefs == null) return@LaunchedEffect
        if (where.page !in 1..doc.size) {
            s.error = "原段落已失效"
            return@LaunchedEffect
        }
        if (where.start > 0 || s.list.firstVisibleItemIndex != where.page - 1 || s.list.firstVisibleItemScrollOffset != 0)
            s.list.scrollToItem(where.page - 1)
        withFrameNanos { }
        val layout = s.layouts[where.page]
        if (layout != null && where.start > 0) {
            val index = doc[where.page].display(where.start)
            val y = layout.getLineTop(layout.getLineForOffset(index))
            s.list.scrollToItem(where.page - 1, y.toInt())
        }
        s.pending = null
    }
    LaunchedEffect(doc) {
        if (doc != null && !s.selectionReady) {
            withFrameNanos { }
            s.selectionReady = true
        }
    }
    LaunchedEffect(doc, s.pending, s.temporary, s.query != null) {
        if (doc == null || s.pending != null || s.temporary || s.query != null) return@LaunchedEffect
        withFrameNanos { }
        snapshotFlow { s.list.isScrollInProgress }.filter { !it }.collect { s.attempt { s.commit() } }
    }
    Column(Modifier.fillMaxSize().imePadding()) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            TextButton(onClick = { close() }) { Text(if (s.temporary) "返回" else "返回书架") }
            Text(book.name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (doc != null && !s.temporary) {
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
            if (s.query != null) SearchText(doc, s)
            LazyColumn(state = s.list, contentPadding = PaddingValues(horizontal = 16.dp),
                modifier = Modifier.weight(1f).fillMaxWidth()) {
                items(doc.size) { index -> Paragraph(s, index + 1, doc[index + 1], size, spacing, mono) }
            }
            HorizontalDivider()
            Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
                if (s.selection != null) {
                    TextButton(onClick = { act { clipboard.setText(AnnotatedString(s.note().quote)); s.selection = null; s.extending = false } }) { Text("复制") }
                    TextButton(onClick = {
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
                TextButton(onClick = { act { s.edit = s.note() } }) { Text("记笔记") }
                if (s.selection != null) TextButton(onClick = { s.extending = !s.extending }) {
                    Text(if (s.extending) "结束扩选" else "跨段扩选")
                }
                TextButton(onClick = { s.showNotes = true }) { Text("本书笔记") }
                if (book.format != BookFormat.TXT) TextButton(onClick = { contents = true }) { Text("目录") }
                TextButton(onClick = { convert = true }) { Text("格式转换") }
            }
        } else if (s.error == null) CircularProgressIndicator(Modifier.align(Alignment.CenterHorizontally))
    }
    if (contents && doc != null) TextContents(s, doc) { contents = false }
    if (convert) ConvertDialog(book, library.file(book), close = { convert = false })
    if (s.showNotes) BookNotes(book, library, onReference = { note ->
        s.showNotes = false
        note.location()?.let { s.jump(it) } ?: run { s.error = "原段落已失效" }
    }, onClose = { s.showNotes = false; act { s.refresh() } })
    s.edit?.let { note ->
        NoteEditor(book, library, note) { s.edit = null; s.selection = null; s.extending = false; act { s.refresh() } }
    }
    if (style) AlertDialog(onDismissRequest = { style = false }, title = { Text("阅读排版") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            Text("字号 $size")
            Slider(size.toFloat(), onValueChange = { value ->
                s.pending = s.position()
                act { settings.edit { it[sizeKey] = value.toInt() } }
            }, valueRange = 14f..30f, steps = 15)
            Text("行距 $spacing%")
            Slider(spacing.toFloat(), onValueChange = { value ->
                s.pending = s.position()
                act { settings.edit { it[spacingKey] = value.toInt() } }
            }, valueRange = 120f..220f, steps = 9)
            AppearanceButton()
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("等宽字体",Modifier.weight(1f))
                Switch(mono,onCheckedChange = { value ->
                    s.pending = s.position()
                    act { settings.edit { it[monoKey] = value } }
                })
            }
            if (bookmarks.isNotEmpty()) {
                Text("书签", style = MaterialTheme.typography.titleMedium)
                for (page in bookmarks) TextButton(onClick = {
                    style = false
                    s.pending = TextLocation(page)
                }) { Text("第 ${page} 段") }
            }
        }
    }, confirmButton = { TextButton(onClick = { style = false }) { Text("完成") } })
    s.error?.let { message ->
        AlertDialog(onDismissRequest = { s.error = null }, text = { Text(message) }, confirmButton = {
            TextButton(onClick = { s.error = null; retry++ }) { Text("重试") }
        }, dismissButton = {
            TextButton(onClick = { s.error = null; if (doc == null) back() }) { Text("关闭") }
        })
    }
}

@Composable
private fun SearchText(doc: TextDocument, s: ReadingText) {
    val query = s.query.orEmpty()
    var hits by remember(query) { mutableStateOf(emptyList<TextLocation>()) }
    var index by remember(query) { mutableIntStateOf(0) }
    var complete by remember(query) { mutableStateOf(false) }
    var limited by remember(query) { mutableStateOf(false) }
    var limit by remember(query) { mutableIntStateOf(1000) }
    LaunchedEffect(query, limit) {
        if (query.isEmpty()) return@LaunchedEffect
        delay(180)
        s.attempt {
            withContext(Dispatchers.Default) {
                val job = currentCoroutineContext()
                val results = mutableListOf<TextLocation>()
                for (hit in doc.matches(query) { job.ensureActive() }) {
                    if (results.size >= limit) {
                        withContext(Dispatchers.Main) { limited = true }
                        return@withContext
                    }
                    results.add(hit)
                    if (results.size == 1 || results.size % 100 == 0) withContext(Dispatchers.Main) {
                        if (s.query == query && results.size > hits.size) {
                            if (hits.isEmpty()) s.jump(hit)
                            hits = results.toList()
                        }
                    }
                }
                withContext(Dispatchers.Main) {
                    hits = results.toList()
                    complete = true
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
        for (step in listOf(-1, 1)) TextButton(enabled = hits.isNotEmpty(), onClick = {
            index = (index + step + hits.size) % hits.size
            s.jump(hits[index])
        }) { Text(if (step < 0) "上一处" else "下一处") }
        if (limited) TextButton(onClick = { limit += 1000; limited = false }) { Text("更多结果") }
        TextButton(onClick = s::endSearch) { Text("关闭") }
    }
    hits.getOrNull(index)?.let { hit ->
        val line = doc[hit.page]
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

private val keywords = Regex("""\b(val|var|fun|def|return|if|else|for|while|class|in|int|void|public|private|const|let|new|true|false|null|from|import)\b""")

@Composable
private fun Paragraph(s: ReadingText, page: Int, line: ReadLine, size: Int, spacing: Int, mono: Boolean) {
    val selection = s.selection?.part(page,line) ?: TextRange.Zero
    val target = s.target?.part(page,line)
    val color = MaterialTheme.colorScheme
    val block = s.source[page]
    val styled = buildAnnotatedString {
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
        if (block.kind == TextKind.CODE) for (m in keywords.findAll(line.text))
            addStyle(SpanStyle(color=color.primary,fontWeight=FontWeight.Bold),m.range.first,m.range.last+1)
        fun mark(range: TextRange?, style: SpanStyle) {
            if (range != null && !range.collapsed) addStyle(style,range.min,range.max)
        }
        for (note in s.marks) mark(note.location()?.part(page,line),SpanStyle(background=color.tertiary.copy(alpha=.24f)))
        mark(target,SpanStyle(background=color.primary,color=color.onPrimary))
        mark(selection,SpanStyle(background=color.primary.copy(alpha=.24f)))
    }
    val scale = when (line.heading) { 0 -> size; 1 -> size + 8; 2 -> size + 5; else -> size + 2 }
    val x = if (line.horizontal) rememberScrollState() else null
    if (x != null && target != null) {
        LaunchedEffect(target) {
            withFrameNanos { }
            val layout = s.layouts[page] ?: return@LaunchedEffect
            x.scrollTo(layout.getHorizontalPosition(target.min, true).toInt().coerceAtLeast(0))
        }
    }
    DisposableEffect(page) { onDispose { s.layouts.remove(page) } }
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
        FormulaLine(s,page,styled,line,style)) return
    val modifier = Modifier.fillMaxWidth().padding(start = if (line.list || block.kind == TextKind.QUOTE) 12.dp else 0.dp)
        .then(if (x != null) Modifier.background(color.surfaceVariant).horizontalScroll(x)
        else if (block.kind == TextKind.QUOTE) Modifier.background(color.secondaryContainer.copy(alpha=.3f)) else Modifier)
    // Draw the same annotated text while the read-only selection controllers wait for the next frame.
    if (!s.selectionReady && selection.collapsed && target == null) {
        BasicText(styled,modifier,style,onTextLayout = { s.layouts[page] = it })
    } else {
        BasicTextField(value = TextFieldValue(styled, selection), readOnly = true,
            onValueChange = { select(it.selection.min,it.selection.max) },
            onTextLayout = { s.layouts[page] = it }, modifier = modifier, textStyle = style)
    }
    for (mark in line.marks) when (mark.kind) {
        InlineMark.Kind.LINK -> TextLink(s,requireNotNull(mark.url))
        InlineMark.Kind.IMAGE -> TextPicture(s,requireNotNull(mark.url),line.text.substring(mark.start,mark.end))
        else -> Unit
    }
}
