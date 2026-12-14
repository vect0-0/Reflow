package cn.yuegou.app

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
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

private class ReadingText(val book: Book, val library: Library, reference: PersonalNote?) : ViewModel() {
    var document by mutableStateOf<TextDocument?>(null)
    val list = LazyListState(((reference?.page ?: book.page) - 1).coerceAtLeast(0))
    val layouts = mutableMapOf<Int, TextLayoutResult>()
    var external by mutableStateOf(reference != null)
    var origin by mutableStateOf<TextLocation?>(null)
    var target by mutableStateOf<TextLocation?>(reference?.location())
    var pending by mutableStateOf<TextLocation?>(target ?: TextLocation(book.page, book.offset))
    var selection by mutableStateOf<TextLocation?>(null)
    var showNotes by mutableStateOf(false)
    var edit by mutableStateOf<PersonalNote?>(null)
    var query by mutableStateOf<String?>(null)
    var searchStart: TextLocation? = null
    var searchTarget: TextLocation? = null
    var marks by mutableStateOf<Map<Int?, List<PersonalNote>>>(emptyMap())
    var error by mutableStateOf<String?>(null)
    private var opened = false
    private val writer = Mutex()
    val temporary get() = external || origin != null

    fun position(): TextLocation {
        val page = list.firstVisibleItemIndex + 1
        val layout = layouts[page]
        val line = layout?.getLineForVerticalPosition(list.firstVisibleItemScrollOffset.toFloat())
        val offset = if (line != null) layout.getLineStart(line) else 0
        return TextLocation(page, (document?.get(page)?.sourceStart ?: 0) + offset)
    }

    fun jump(where: TextLocation) {
        if (!temporary) origin = position()
        target = where
        pending = where
        selection = null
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
            quote = s?.let { document?.selection(it.page, it.start, it.end) }.orEmpty(),
            start = s?.start, end = s?.end)
    }

    suspend fun refresh() {
        marks = withContext(Dispatchers.IO) { library.notes(book.id).filter { it.highlight }.groupBy { it.page } }
    }

    suspend fun commit() {
        if (external || document == null || pending != null) return
        writer.withLock {
            val at = origin ?: position()
            withContext(Dispatchers.IO + NonCancellable) {
                if (!opened) library.markOpened(book.id)
                library.progress(book.id, at.page, at.start)
            }
            opened = true
        }
    }

    suspend fun attempt(block: suspend () -> Unit) {
        try { block() }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = e.message ?: "操作失败，请重试" }
    }
}

private fun PersonalNote.location() = page?.let { TextLocation(it, start ?: 0, end ?: 0) }

@Composable
internal fun TextReader(book: Book, library: Library, reference: PersonalNote?,
                        registerLeaveGuard: (LeaveGuard?) -> Unit = {}, back: () -> Unit) {
    val s = viewModel<ReadingText> { ReadingText(book, library, reference) }
    val settings = LocalContext.current.settings
    val prefs by settings.data.collectAsState(null)
    val size = prefs?.get(sizeKey) ?: 18
    val spacing = prefs?.get(spacingKey) ?: 160
    val scope = rememberCoroutineScope()
    var style by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    val clipboard = LocalClipboardManager.current
    val leaveCancelled = LocalLeaveCancelled.current
    val context = LocalContext.current
    val readingMarks = remember { ReadingMarks(context.applicationContext) }
    var bookmarks by remember { mutableStateOf(emptyList<Int>()) }
    val doc = s.document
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
            s.selection != null -> s.selection = null
            s.query != null -> s.endSearch()
            s.origin != null -> { s.pending = s.origin; s.origin = null; s.target = null }
            else -> leave(back)
        }
    }
    BackHandler { close() }
    DisposableEffect(registerLeaveGuard) {
        registerLeaveGuard { next -> leave(next) }
        onDispose { registerLeaveGuard(null) }
    }
    LaunchedEffect(retry) {
        s.attempt {
            if (s.document == null) s.document = withContext(Dispatchers.IO) {
                TextDocument.open(library.text(book), book.format == BookFormat.MARKDOWN)
            }
            s.refresh()
            bookmarks = readingMarks.bookmarks(book.id)
        }
    }
    LaunchedEffect(doc, s.pending, size, spacing, prefs != null) {
        val where = s.pending ?: return@LaunchedEffect
        if (doc == null || prefs == null) return@LaunchedEffect
        if (where.page !in 1..doc.size) {
            s.error = "原段落已失效"
            return@LaunchedEffect
        }
        s.list.scrollToItem(where.page - 1)
        withFrameNanos { }
        val layout = s.layouts[where.page]
        if (layout != null && where.start > 0) {
            val index = (where.start - doc[where.page].sourceStart).coerceIn(0, doc[where.page].text.length)
            val y = layout.getLineTop(layout.getLineForOffset(index))
            s.list.scrollToItem(where.page - 1, y.toInt())
        }
        s.pending = null
    }
    LaunchedEffect(doc, s.pending, s.temporary) {
        if (doc == null || s.pending != null || s.temporary) return@LaunchedEffect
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
                items(doc.size) { index -> Paragraph(s, index + 1, doc[index + 1], size, spacing) }
            }
            HorizontalDivider()
            Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
                if (s.selection != null) {
                    TextButton(onClick = { clipboard.setText(AnnotatedString(s.note().quote)); s.selection = null }) { Text("复制") }
                    TextButton(onClick = {
                        val mark = s.note().copy(highlight = true)
                        act { withContext(Dispatchers.IO) { library.saveNote(mark) }; s.selection = null; s.refresh() }
                    }) { Text("高亮") }
                } else {
                    Text("第 ${s.list.firstVisibleItemIndex + 1} 段", Modifier.padding(start = 12.dp))
                    TextButton(onClick = { s.search() }) { Text("搜索") }
                }
                TextButton(onClick = { s.edit = s.note() }) { Text("记笔记") }
                TextButton(onClick = { s.showNotes = true }) { Text("本书笔记") }
            }
        } else if (s.error == null) CircularProgressIndicator(Modifier.align(Alignment.CenterHorizontally))
    }
    if (s.showNotes) BookNotes(book, library, onReference = { note ->
        s.showNotes = false
        note.location()?.let { s.jump(it) } ?: run { s.error = "原段落已失效" }
    }, onClose = { s.showNotes = false; act { s.refresh() } })
    s.edit?.let { note ->
        NoteEditor(book, library, note) { s.edit = null; s.selection = null; act { s.refresh() } }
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
    LaunchedEffect(query) {
        if (query.isEmpty()) return@LaunchedEffect
        delay(180)
        hits = withContext(Dispatchers.Default) { doc.search(query) }
        hits.firstOrNull()?.let { s.jump(it) }
    }
    OutlinedTextField(value = query, onValueChange = { s.query = it }, label = { Text("书内搜索") },
        singleLine = true, modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp))
    Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
        Text(if (hits.isEmpty()) "无匹配" else "${index + 1}/${hits.size}", Modifier.padding(start = 12.dp))
        for (step in listOf(-1, 1)) TextButton(enabled = hits.isNotEmpty(), onClick = {
            index = (index + step + hits.size) % hits.size
            s.jump(hits[index])
        }) { Text(if (step < 0) "上一处" else "下一处") }
        TextButton(onClick = s::endSearch) { Text("关闭") }
    }
    hits.getOrNull(index)?.let { hit ->
        val line = doc[hit.page]
        val from = (hit.start - line.sourceStart - 16).coerceAtLeast(0)
        val to = (hit.end - line.sourceStart + 16).coerceAtMost(line.text.length)
        Text("第 ${hit.page} 段 · " + line.text.substring(from, to), Modifier.padding(horizontal = 12.dp),
            maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun Paragraph(s: ReadingText, page: Int, line: ReadLine, size: Int, spacing: Int) {
    val selected = s.selection?.takeIf { it.page == page }
    val target = s.target?.takeIf { it.page == page }
    val color = MaterialTheme.colorScheme
    val styled = buildAnnotatedString {
        append(line.text)
        fun mark(from: Int?, to: Int?, style: SpanStyle) {
            if (from != null && to != null && from >= line.sourceStart && from < to && to - line.sourceStart <= length)
                addStyle(style, from - line.sourceStart, to - line.sourceStart)
        }
        for (note in s.marks[page].orEmpty())
            mark(note.start, note.end, SpanStyle(background = color.tertiary.copy(alpha = .24f)))
        mark(target?.start, target?.end, SpanStyle(background = color.primary, color = color.onPrimary))
    }
    val selection = selected?.let { TextRange(it.start - line.sourceStart, it.end - line.sourceStart) } ?: TextRange.Zero
    val scale = when (line.heading) { 0 -> size; 1 -> size + 8; 2 -> size + 5; else -> size + 2 }
    val x = rememberScrollState()
    LaunchedEffect(target, line.horizontal) {
        if (line.horizontal && target != null) {
            withFrameNanos { }
            val layout = s.layouts[page] ?: return@LaunchedEffect
            val offset = (target.start - line.sourceStart).coerceIn(0, line.text.length)
            x.scrollTo(layout.getHorizontalPosition(offset, true).toInt().coerceAtLeast(0))
        }
    }
    DisposableEffect(page) { onDispose { s.layouts.remove(page) } }
    BasicTextField(value = TextFieldValue(styled, selection), readOnly = true,
        onValueChange = {
            if (it.selection.collapsed) s.selection = null
            else s.selection = TextLocation(page, it.selection.min + line.sourceStart, it.selection.max + line.sourceStart)
        }, onTextLayout = { s.layouts[page] = it },
        modifier = Modifier.fillMaxWidth().padding(start = if (line.list) 8.dp else 0.dp)
            .then(if (line.horizontal) Modifier.background(color.surfaceVariant).horizontalScroll(x) else Modifier),
        textStyle = TextStyle(color = color.onSurface, fontSize = scale.sp, lineHeight = (scale * spacing / 100f).sp,
            fontFamily = if (line.horizontal) FontFamily.Monospace else FontFamily.Default,
            fontWeight = if (line.heading > 0) FontWeight.Bold else FontWeight.Normal))
}
