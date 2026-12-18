package cn.yuegou.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentResolver
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalContext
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
        Column(Modifier.fillMaxWidth().imePadding().padding(horizontal = 18.dp, vertical = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("个人笔记", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                TextButton(onClick = draft::finish, enabled = !draft.leaving) {
                    Text(if (draft.failure != null && draft.text.isNotBlank()) "重试" else "完成")
                }
            }
            Column(Modifier.weight(1f, false).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(sourceLine(book,initial), maxLines = 2, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                if (initial.quote.isNotBlank()) Quote(initial.quote)
                OutlinedTextField(draft.text, draft::change, Modifier.fillMaxWidth(),
                    label = { Text("我的想法") }, minLines = 3, maxLines = 7, readOnly = draft.leaving)
                val status = draft.failure ?: when {
                    draft.writing -> "保存中"
                    draft.text.isBlank() && draft.saved.version > 0 -> "原笔记已保留"
                    draft.text.isBlank() -> "仅保存在本机"
                    draft.text != draft.saved.body -> "保存中"
                    else -> "已存本机"
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(status, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
                        color = if (draft.failure == null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error)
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
    fun copy(value: String) {
        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("个人笔记",value))
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp,vertical = 10.dp)) {
        Column(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(
            enabled = !note.highlight || note.page != null
        ) {
            if (note.highlight) onReference(note) else editing = true
        }, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (note.body.isNotBlank()) Text(note.body, style = MaterialTheme.typography.titleMedium,
                maxLines = 5, overflow = TextOverflow.Ellipsis)
            if (note.quote.isNotBlank()) Quote(note.quote, primary = note.body.isBlank())
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(source, Modifier.weight(1f), style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (note.body.isNotBlank()) Action(R.drawable.lc_copy, "复制笔记正文") { copy(note.body) }
            Box {
                Action(R.drawable.lc_ellipsis_vertical, "笔记操作") { menu = true }
                DropdownMenu(menu,{ menu = false }) {
                    DropdownMenuItem({ Text("复制含出处的摘录") }, {
                        menu = false
                        copy(buildString {
                            if (note.body.isNotBlank()) appendLine("个人笔记："+note.body)
                            if (note.quote.isNotBlank()) appendLine("引文："+note.quote)
                            append("出处："+source)
                        })
                    })
                    DropdownMenuItem({ Text(if (note.highlight) "取消高亮" else "删除笔记") }, {
                        menu = false
                        remove = true
                    })
                }
            }
        }
        if (note.page != null) TextButton({ onReference(note) }, Modifier.align(Alignment.End)) { Text("查看原文") }
        else Text(if (book.format == BookFormat.PDF) "原页已移除" else "原文已更新，无法准确定位",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    HorizontalDivider()
    if (editing) NoteEditor(book,library,note) {
        editing = false
        refresh()
    }
    if (remove) AlertDialog(onDismissRequest = { if (!deleting) remove = false },
        title = { Text(if (note.highlight) "取消这条高亮？" else "删除这条笔记？") },
        text = { Text(if (failed) "删除失败，请重试" else source) },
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
            }) { Text("确认删除") }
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

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable internal fun NoteFilterSheet(
    current: NoteFilter, topics: List<Topic>, books: List<Book>, close: () -> Unit, apply: (NoteFilter) -> Unit
) {
    var draft by remember { mutableStateOf(current) }
    val available = remember(books) { books.filter { !it.encrypted && it.format != BookFormat.LINK } }
    ModalBottomSheet(close, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("筛选笔记", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                Action(R.drawable.lc_x, "关闭筛选", close)
            }
            LazyColumn(Modifier.weight(1f, fill = false)) {
                item {
                    Text("类型", style = MaterialTheme.typography.titleSmall)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        NoteKind.entries.forEach { kind ->
                            FilterChip(selected = draft.kind == kind, onClick = { draft = draft.copy(kind = kind) },
                                label = { Text(kind.label) })
                        }
                    }
                    Text("来源", style = MaterialTheme.typography.titleSmall)
                    SourceChoice("所有来源", draft.topicId == null && draft.bookId == null) {
                        draft = NoteFilter(kind = draft.kind)
                    }
                }
                items(topics, key = { "t:" + it.id }) { topic ->
                    SourceChoice("分类 · " + topic.name, draft.topicId == topic.id) {
                        draft = NoteFilter(topicId = topic.id, kind = draft.kind)
                    }
                }
                items(available, key = { "b:" + it.id }) { book ->
                    SourceChoice("资料 · " + book.name, draft.bookId == book.id) {
                        draft = NoteFilter(bookId = book.id, kind = draft.kind)
                    }
                }
            }
            Row(Modifier.padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                TextButton({ draft = NoteFilter() }) { Text("重置") }
                Button({ apply(draft) }, Modifier.weight(1f)) { Text("应用") }
            }
        }
    }
}

@Composable private fun SourceChoice(label: String, active: Boolean, choose: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(onClick = choose),
        verticalAlignment = Alignment.CenterVertically) {
        RadioButton(active, choose)
        Text(label)
    }
}

internal class ExportState : ViewModel() {
    var snapshot by mutableStateOf<List<String>?>(null)
    var writing by mutableStateOf(false)
    var status by mutableStateOf<String?>(null)
    var preparing by mutableStateOf(false)
    var range by mutableStateOf("")
    fun prepare(notes: List<PersonalNote>, books: List<Book>, description: String) {
        if (preparing || snapshot != null) return
        range = description
        preparing = true
        viewModelScope.launch {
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

@Composable internal fun ExportNotes(state: ExportState) {
    val resolver = LocalContext.current.applicationContext.contentResolver
    val create = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/markdown")) {
        state.export(resolver,it)
    }
    val preview = state.snapshot
    val dismiss = {
        if (!state.writing && !state.preparing) {
            state.snapshot = null
            state.status = null
            state.range = ""
        }
    }
    Dialog(onDismissRequest = dismiss) {
        Surface(shape = MaterialTheme.shapes.large) {
            Column(Modifier.fillMaxWidth().padding(16.dp),verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("导出笔记",Modifier.weight(1f),style = MaterialTheme.typography.titleLarge)
                    Action(R.drawable.lc_x, "关闭导出",dismiss)
                }
                if (preview == null) LinearProgressIndicator()
                else {
                    Text("去重后 "+preview.size+" 条 · Markdown 明文",style = MaterialTheme.typography.labelLarge)
                    LazyColumn(Modifier.weight(1f,false)) {
                        item {
                            Text("范围：" + state.range, Modifier.padding(bottom = 12.dp),
                                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        items(preview) { text -> Text(text,style = MaterialTheme.typography.bodyMedium) }
                    }
                    state.status?.let { Text(it) }
                    Button(onClick = {
                        state.status = null
                        try { create.launch("阅构笔记.md") }
                        catch (_: Exception) { state.status = "未找到可用的文档选择器" }
                    },Modifier.fillMaxWidth(), enabled = preview.isNotEmpty() && !state.writing) {
                        Text(if (state.writing) "导出中" else "选择保存位置")
                    }
                }
            }
        }
    }
}
