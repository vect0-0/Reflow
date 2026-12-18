package cn.yuegou.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentResolver
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import cn.yuegou.storage.Book
import cn.yuegou.storage.BookFormat
import cn.yuegou.storage.Library
import cn.yuegou.storage.PersonalNote
import cn.yuegou.storage.Topic
import kotlinx.coroutines.*
import java.io.IOException

private fun sourceLine(book: Book, note: PersonalNote): String {
    val title = cleanUrls(book.name).replace('\n',' ')
    val location = when {
        note.page == null && book.format != BookFormat.PDF -> "原文已更新，无法准确定位"
        note.page == null -> "原页已移除"
        book.format == BookFormat.PDF -> "PDF 第 "+note.page+" 页"
        note.endPage != null && note.endPage != note.page -> "第 "+note.page+"–"+note.endPage+" 段"
        else -> "第 "+note.page+" 段"
    }
    return "$title · $location"
}

internal fun noteClipboard(book: Book, note: PersonalNote, sourced: Boolean): String? {
    if (book.encrypted || book.format == BookFormat.LINK || note.bookId != book.id) return null
    if (!sourced) return note.body.takeIf { it.isNotBlank() }
    return buildString {
        if (note.body.isNotBlank()) appendLine("个人笔记：" + cleanUrls(note.body))
        if (note.quote.isNotBlank()) appendLine("引文：" + cleanUrls(note.quote))
        append("出处：" + sourceLine(book, note))
    }
}

// One writer per visible editor. Never cancel an in-progress transaction: the next edit
// must use its returned version, including when the Activity is recreated mid-write.
internal class NoteDraft(initial: PersonalNote, private val scope: CoroutineScope,
                         private val write: suspend (PersonalNote) -> PersonalNote) {
    var saved by mutableStateOf(initial)
        private set
    var text by mutableStateOf(initial.body)
        private set
    var failure by mutableStateOf<String?>(null)
        private set
    var writing by mutableStateOf(false)
        private set
    var leaving by mutableStateOf(false)
        private set
    var done by mutableStateOf(false)
        private set
    private var timer: Job? = null

    fun change(value: String) {
        if (leaving || done) return
        text = value
        failure = null
        timer?.cancel()
        if (value.isNotBlank()) timer = scope.launch { delay(450); flush() }
    }

    fun discard() {
        if (writing) return
        timer?.cancel()
        done = true
    }

    fun finish() {
        if (done || leaving) return
        timer?.cancel()
        leaving = true
        flush()
    }

    private fun flush() {
        if (writing || done) return
        if (text.isBlank() || text == saved.body) {
            if (text.isBlank() && saved.version > 0 && saved.body.isNotBlank()) {
                failure = "原笔记已保留，内容不能为空"
                leaving = false
            } else if (leaving) done = true
            return
        }
        failure = null
        writing = true
        scope.launch {
            try {
                do {
                    saved = write(saved.copy(body = text))
                } while (text.isNotBlank() && text != saved.body)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                failure = "未保存，请重试"
                leaving = false
            } finally {
                writing = false
            }
            if (leaving) flush()
        }
    }
}

private class EditorState : ViewModel() {
    var current: NoteDraft? = null
    fun open(initial: PersonalNote, library: Library): NoteDraft {
        current?.takeIf { it.saved.id == initial.id && !it.done }?.let { return it }
        return NoteDraft(initial, viewModelScope) { withContext(Dispatchers.IO) { library.saveNote(it) } }
            .also { current = it }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun NoteEditor(book: Book, library: Library, initial: PersonalNote, onClose: () -> Unit) {
    if (book.encrypted || book.readOnlyOriginal || initial.bookId != book.id) {
        LaunchedEffect(Unit) { onClose() }
        return
    }
    val holder = viewModel { EditorState() }
    val draft = remember(initial.id) { holder.open(initial,library) }
    val inbox = LocalInbox.current
    DisposableEffect(draft) {
        inbox?.editing = true
        onDispose { inbox?.editing = false }
    }
    LaunchedEffect(draft.done) {
        if (draft.done) {
            holder.current = null
            onClose()
        }
    }
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true, confirmValueChange = {
        if (it == SheetValue.Hidden) draft.finish()
        it != SheetValue.Hidden || draft.done
    })
    ModalBottomSheet(onDismissRequest = draft::finish, sheetState = sheet) {
        Column(Modifier.fillMaxWidth().imePadding().padding(horizontal = 20.dp, vertical = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("个人笔记", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                TextButton(onClick = draft::finish, enabled = !draft.leaving) {
                    Text(if (draft.failure != null && draft.text.isNotBlank()) "重试" else "完成")
                }
            }
            Column(Modifier.weight(1f, false).verticalScroll(rememberScrollState()).padding(top = 10.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text(sourceLine(book,initial), maxLines = 2, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (initial.quote.isNotBlank()) Quote(initial.quote)
                OutlinedTextField(draft.text, draft::change, Modifier.fillMaxWidth().semantics { contentDescription = "我的想法" },
                    placeholder = { Text("我的想法") }, minLines = 4, maxLines = 7, readOnly = draft.leaving,
                    shape = RoundedCornerShape(8.dp))
                val status = draft.failure ?: when {
                    draft.writing -> "保存中"
                    draft.text.isBlank() && draft.saved.version > 0 -> "原笔记已保留"
                    draft.text.isBlank() -> "仅保存在本机"
                    draft.text != draft.saved.body -> "保存中"
                    else -> "已存本机"
                }
                Row(Modifier.fillMaxWidth().heightIn(min = 36.dp),verticalAlignment = Alignment.CenterVertically) {
                    if (status == "已存本机") {
                        CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.primary) {
                            Glyph(R.drawable.lc_check)
                        }
                        Spacer(Modifier.width(6.dp))
                    }
                    Text(status, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
                        color = if (draft.failure == null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
                    if (draft.failure != null) TextButton(onClick = draft::discard) { Text("放弃修改") }
                }
            }
        }
    }
}

@Composable private fun Quote(value: String, primary: Boolean = false) {
    val line = MaterialTheme.colorScheme.primary.copy(alpha = .42f)
    Text(value, Modifier.drawBehind { drawRect(line, size = Size(2.dp.toPx(), size.height)) }.padding(start = 10.dp),
        style = if (primary) MaterialTheme.typography.bodyLarge else MaterialTheme.typography.bodyMedium,
        maxLines = 4, overflow = TextOverflow.Ellipsis,
        color = if (primary) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable internal fun NoteRow(note: PersonalNote, book: Book, library: Library,
                                  onReference: (PersonalNote) -> Unit, refresh: () -> Unit) {
    if (book.encrypted || note.bookId != book.id) return
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var editing by rememberSaveable(note.id) { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    var remove by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val source = sourceLine(book,note)
    fun copy(sourced: Boolean) {
        menu = false
        val value = noteClipboard(book,note,sourced) ?: return
        val label = if (sourced) "含出处的摘录" else "个人想法"
        try {
            context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(label,value))
            if (android.os.Build.VERSION.SDK_INT < 33)
                Toast.makeText(context,"已复制" + label,Toast.LENGTH_SHORT).show()
        } catch (_: Exception) { Toast.makeText(context,"复制失败，请重试",Toast.LENGTH_SHORT).show() }
    }
    Column(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 12.dp, bottom = 4.dp)) {
        Column(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(
            enabled = !note.highlight || note.page != null
        ) {
            if (note.highlight) onReference(note) else editing = true
        }.padding(end = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (note.body.isNotBlank()) Text(note.body, style = MaterialTheme.typography.titleMedium,
                maxLines = 5, overflow = TextOverflow.Ellipsis)
            if (note.quote.isNotBlank()) Quote(note.quote, primary = note.body.isBlank())
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (note.page != null) {
                CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.primary) {
                    Row(Modifier.weight(1f).heightIn(min = 48.dp).semantics { contentDescription = "查看原文" }
                        .clickable { onReference(note) }, verticalAlignment = Alignment.CenterVertically) {
                        Text(source, Modifier.weight(1f,false), style = MaterialTheme.typography.labelLarge,
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Glyph(R.drawable.lc_chevron_right)
                    }
                }
            } else Text(source,Modifier.weight(1f),style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Box {
                Action(R.drawable.lc_ellipsis_vertical, "笔记操作") { menu = true }
                DropdownMenu(menu,{ menu = false }) {
                    if (!note.highlight) DropdownMenuItem({ Text("编辑想法") }, { menu = false; editing = true },
                        leadingIcon = { Glyph(R.drawable.lc_pencil_line) })
                    if (note.body.isNotBlank()) DropdownMenuItem({ Text("复制个人想法") }, { copy(false) },
                        leadingIcon = { Glyph(R.drawable.lc_copy) })
                    DropdownMenuItem({ Text("复制含出处的摘录") }, { copy(true) },
                        leadingIcon = { Glyph(R.drawable.lc_text_quote) })
                    HorizontalDivider()
                    DropdownMenuItem({ Text(if (note.highlight) "移除高亮" else "删除笔记") }, {
                        menu = false; remove = true
                    }, leadingIcon = { Glyph(R.drawable.lc_x) }, colors = MenuDefaults.itemColors(
                        textColor = MaterialTheme.colorScheme.error, leadingIconColor = MaterialTheme.colorScheme.error))
                }
            }
        }
    }
    HorizontalDivider(Modifier.padding(horizontal = 20.dp))
    if (editing) NoteEditor(book,library,note) {
        editing = false
        refresh()
    }
    if (remove) AlertDialog(onDismissRequest = { if (!deleting) remove = false },
        title = { Text(if (note.highlight) "移除这条高亮？" else "删除这条笔记？") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(source)
                Quote(note.body.ifBlank { note.quote })
                if (failed) Text("操作失败，请重试",color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            TextButton(enabled = !deleting,onClick = {
                deleting = true
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) { library.deleteNote(note) }
                        remove = false
                        refresh()
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { failed = true }
                    finally { deleting = false }
                }
            }) { Text(if (note.highlight) "移除高亮" else "删除笔记",color = MaterialTheme.colorScheme.error) }
        }, dismissButton = { TextButton({ remove = false },enabled = !deleting) { Text("取消") } })
}

@Composable internal fun BookNotes(book: Book, library: Library, onReference: (PersonalNote) -> Unit,
                                   onClose: () -> Unit) {
    var cycle by remember { mutableIntStateOf(0) }
    var failed by remember { mutableStateOf(false) }
    val notes by produceState<List<PersonalNote>?>(null, book.id, cycle) {
        failed = false
        try { value = withContext(Dispatchers.IO) { library.notes(book.id) } }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { failed = true }
    }
    Dialog(onDismissRequest = onClose) {
        Surface(shape = MaterialTheme.shapes.large) {
            Column(Modifier.fillMaxWidth().heightIn(max = 640.dp)) {
                Row(Modifier.padding(horizontal = 16.dp),verticalAlignment = Alignment.CenterVertically) {
                    Text("本书笔记",Modifier.weight(1f),style = MaterialTheme.typography.titleLarge)
                    Action(R.drawable.lc_x,"关闭笔记",onClose)
                }
                when {
                    failed -> TextButton({ cycle++ }) { Text("读取失败，重试") }
                    notes == null -> LinearProgressIndicator()
                    notes.isNullOrEmpty() -> Text("暂无个人笔记",Modifier.padding(16.dp))
                    else -> LazyColumn(Modifier.weight(1f,false)) {
                        items(notes.orEmpty(),key = { it.id }) { note ->
                            NoteRow(note,book,library,onReference) { cycle++ }
                        }
                    }
                }
            }
        }
    }
}


// Escape user content as plain text; an imported quote must not become an active
// image or raw HTML when the exported file is opened in a Markdown viewer.
private fun String.plainMarkdown(): String = buildString {
    for (char in cleanUrls(this@plainMarkdown)) {
        when (char) {
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '&' -> append("&amp;")
            '\\', '[', ']', '*', '_', '#', '~' -> append('\\').append(char)
            else -> append(char)
        }
    }
}

internal fun markdownNotes(notes: List<PersonalNote>, books: List<Book>): List<String> {
    val permitted = books.filter { !it.encrypted && it.format != BookFormat.LINK }.associateBy { it.id }
    return notes.filter { it.version > 0 && it.bookId in permitted }.distinctBy { it.id }.map { note ->
        val book = permitted.getValue(note.bookId)
        buildString {
            append("## ").appendLine(sourceLine(book,note).plainMarkdown()).appendLine()
            if (note.body.isNotBlank()) appendLine("个人笔记：").appendLine().appendLine(note.body.plainMarkdown()).appendLine()
            if (note.quote.isNotBlank()) {
                appendLine(if (note.highlight) "个人高亮：" else "引文：").appendLine()
                note.quote.plainMarkdown().lineSequence().forEach { append("> ").appendLine(it) }
                appendLine()
            }
        }
    }
}

internal fun writeMarkdown(output: java.io.OutputStream, preview: List<String>) {
    output.bufferedWriter(Charsets.UTF_8).use { writer ->
        writer.write("# 阅构个人笔记\n\n")
        preview.forEach { writer.write(it) }
    }
}

internal fun countNotes(filter: NoteFilter, notes: Map<String,List<PersonalNote>>, books: List<Book>,
    topics: List<Topic>, term: String): Int {
    val matched = topics.filter { it.name.contains(term,true) }.mapTo(HashSet()) { it.id }
    return books.sumOf { book ->
        if (book.encrypted || book.format == BookFormat.LINK) return@sumOf 0
        val any = term.isEmpty() || book.name.contains(term,true) || book.topicIds.any { it in matched }
        notes[book.id].orEmpty().count { note ->
            filter.accepts(book,note) && (any || note.body.contains(term,true) || note.quote.contains(term,true))
        }
    }
}

@Composable internal fun NoteFilterSheet(
    current: NoteFilter, topics: List<Topic>, books: List<Book>, close: () -> Unit,
    notes: Map<String,List<PersonalNote>>? = null, term: String = "", apply: (NoteFilter) -> Unit
) {
    var draft by remember { mutableStateOf(current) }
    var query by remember { mutableStateOf("") }
    val focus = LocalFocusManager.current
    val count by key(draft, term) {
        produceState<Int?>(null, notes, books, topics) {
            val selected = draft
            value = notes?.let { withContext(Dispatchers.Default) { countNotes(selected,it,books,topics,term) } }
        }
    }
    val available = remember(books,query) {
        books.filter { !it.encrypted && it.format != BookFormat.LINK && it.name.contains(query.trim(),true) }
    }
    val groups = remember(topics,query) { topics.filter { it.name.contains(query.trim(),true) } }
    UiSheet("筛选笔记", close, "关闭筛选", scroll = false, footer = {

        Row(Modifier.padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            FilledTonalButton({ draft = NoteFilter(); query = "" }, shape = RoundedCornerShape(8.dp),
                modifier = Modifier.heightIn(min = 48.dp)) { Text("重置") }
            Button({ apply(draft) }, Modifier.weight(1f).heightIn(min = 48.dp), shape = RoundedCornerShape(8.dp)) {
                Text(if (count == null) "应用" else "查看 $count 条笔记")
            }
        }
    }) {
        LazyColumn(Modifier.weight(1f,fill = false)) {
            item {
                FieldTitle("类型")
                UiSegments(listOf("全部","个人笔记","仅高亮"), draft.kind.ordinal) {
                    focus.clearFocus()
                    draft = draft.copy(kind = NoteKind.entries[it])
                }
                FieldTitle("来源")
                OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(8.dp), placeholder = { Text("查找分类或资料") },
                    leadingIcon = { Glyph(R.drawable.lc_search) }, singleLine = true,
                    trailingIcon = if (query.isEmpty()) null else {
                        { Action(R.drawable.lc_x, "清除来源搜索") { query = "" } }
                    },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }))
                if (query.isBlank()) SourceChoice("全部来源", draft.topicId == null && draft.bookId == null) {
                    draft = NoteFilter(kind = draft.kind)
                }
                if (query.isNotBlank() && groups.isEmpty() && available.isEmpty()) {
                    Text("无匹配来源", Modifier.padding(vertical = 12.dp))
                }
            }
            items(groups, key = { "t:" + it.id }) { topic ->
                SourceChoice(topic.name, draft.topicId == topic.id, R.drawable.lc_folder_open, "分类 · " + topic.name) {
                    draft = NoteFilter(topicId = topic.id, kind = draft.kind)
                }
            }
            items(available, key = { "b:" + it.id }) { book ->
                SourceChoice(book.name, draft.bookId == book.id, when (book.format) {
                    BookFormat.MARKDOWN -> R.drawable.lc_file_code
                    BookFormat.WEB -> R.drawable.lc_globe
                    BookFormat.TXT -> R.drawable.lc_scroll_text
                    else -> R.drawable.lc_file_text
                }, "资料 · " + book.name) {
                    draft = NoteFilter(bookId = book.id, kind = draft.kind)
                }
            }
        }
    }
}

@Composable private fun FieldTitle(title: String) {
    Text(title, Modifier.padding(top = 14.dp,bottom = 8.dp), style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable private fun SourceChoice(label: String, active: Boolean, icon: Int? = null,
    description: String = label, choose: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).semantics { contentDescription = description }
        .clickable(onClick = choose), verticalAlignment = Alignment.CenterVertically) {
        if (icon != null) {
            CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.primary) { Glyph(icon) }
            Spacer(Modifier.width(12.dp))
        }
        Text(label, Modifier.weight(1f), maxLines = 3, overflow = TextOverflow.Ellipsis,
            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
            color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
        RadioButton(active, choose)
    }
}

internal class ExportState : ViewModel() {
    var snapshot by mutableStateOf<List<String>?>(null)
    var writing by mutableStateOf(false)
    var status by mutableStateOf<String?>(null)
    var preparing by mutableStateOf(false)
    var range by mutableStateOf("")
    var firstSource by mutableStateOf("")
    var firstQuote by mutableStateOf("")
    var firstThought by mutableStateOf("")
    fun prepare(notes: List<PersonalNote>, books: List<Book>, description: String) {
        if (preparing || snapshot != null) return
        range = cleanUrls(description)
        preparing = true
        viewModelScope.launch {
            val permitted = books.filter { !it.encrypted && it.format != BookFormat.LINK }.associateBy { it.id }
            val first = notes.firstOrNull { it.version > 0 && it.bookId in permitted }
            if (first != null) {
                firstSource = sourceLine(permitted.getValue(first.bookId),first)
                firstQuote = cleanUrls(first.quote)
                firstThought = cleanUrls(first.body)
            }
            snapshot = withContext(Dispatchers.Default) { markdownNotes(notes,books) }
            preparing = false
        }
    }

    fun export(resolver: ContentResolver, uri: Uri?) {
        val preview = snapshot ?: return
        if (uri == null) { status = "已取消导出"; return }
        writing = true
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val output = resolver.openOutputStream(uri,"wt") ?: throw IOException()
                    writeMarkdown(output,preview)
                }
                status = "已导出 "+preview.size+" 条笔记"
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { status = "导出失败，请重新选择位置" }
            finally { writing = false }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun ExportNotes(state: ExportState) {
    val resolver = LocalContext.current.applicationContext.contentResolver
    val create = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/markdown")) {
        state.export(resolver,it)
    }
    val preview = state.snapshot
    var expanded by rememberSaveable { mutableStateOf(false) }
    val dismiss = {
        if (!state.writing && !state.preparing) {
            state.snapshot = null
            state.status = null
            state.range = ""
            state.firstSource = ""
            state.firstQuote = ""
            state.firstThought = ""
        }
    }
    UiSheet("导出笔记", dismiss, "关闭导出", scroll = false, dismissible = !state.writing && !state.preparing,
        footer = {
            Column {
                state.status?.let { Text(it,Modifier.padding(bottom = 8.dp)) }
                Button(onClick = {
                    state.status = null
                    try { create.launch("阅构笔记.md") }
                    catch (_: Exception) { state.status = "未找到可用的文档选择器" }
                },Modifier.fillMaxWidth().heightIn(min = 48.dp), shape = RoundedCornerShape(8.dp),
                    enabled = !preview.isNullOrEmpty() && !state.writing) {
                    Text(if (state.writing) "导出中" else "选择保存位置")
                }
            }
        }) {
        if (preview == null) LinearProgressIndicator()
        else LazyColumn(Modifier.weight(1f,false), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item {
                FieldTitle("导出范围")
                FlowRow(Modifier.semantics { contentDescription = "范围：" + state.range },
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    state.range.split(" / ").forEach { label ->
                        Surface(shape = RoundedCornerShape(6.dp), color = MaterialTheme.colorScheme.secondaryContainer) {
                            Row(Modifier.padding(horizontal = 8.dp,vertical = 6.dp),verticalAlignment = Alignment.CenterVertically) {
                                Glyph(R.drawable.lc_check)
                                Text(label, Modifier.padding(start = 4.dp), style = MaterialTheme.typography.labelLarge)
                            }
                        }
                    }
                }
                Row(Modifier.fillMaxWidth().padding(vertical = 16.dp).semantics {
                    contentDescription = "去重后 " + preview.size + " 条 · Markdown 明文"
                }, verticalAlignment = Alignment.CenterVertically) {
                    Text("去重后 " + preview.size + " 条", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    Text("Markdown 明文", Modifier.weight(1f,false), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                HorizontalDivider()
                FieldTitle("内容预览")
            }
            if (!expanded) {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (preview.isEmpty()) Text("当前范围没有可导出的笔记")
                        else {
                            Text(state.firstSource,style = MaterialTheme.typography.titleSmall)
                            if (state.firstQuote.isNotBlank()) Quote(state.firstQuote)
                            if (state.firstThought.isNotBlank()) Text(state.firstThought, maxLines = 4,
                                overflow = TextOverflow.Ellipsis)
                            TextButton({ expanded = true }) {
                                Text(if (preview.size > 1) "另有 " + (preview.size - 1) + " 条笔记 · 查看全部" else "查看 Markdown")
                            }
                        }
                    }
                }
            } else items(preview) { text -> Text(text,style = MaterialTheme.typography.bodyMedium) }
        }
    }
}
