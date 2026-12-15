package cn.yuegou.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color as AColor
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import cn.yuegou.engine.*
import cn.yuegou.storage.Book
import cn.yuegou.storage.Library
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.*
import kotlin.math.*

internal data class Source(val file: File, val name: String, val count: Int, val origin: Uri? = null)
internal data class Leaf(val source: Source, val number: Int, val turn: Int = 0) {
    val key get() = source.file to number
}
private typealias PageKey = Pair<File, Int>
internal fun <T> moveWorkshopSelection(pages: List<T>, by: Int, selected: (T) -> Boolean): List<T> {
    require(by == -1 || by == 1)
    val order = pages.toMutableList()
    val range = if (by < 0) order.indices else order.indices.reversed()
    for (i in range) {
        val j = i + by
        if (j in order.indices && selected(order[i]) && !selected(order[j])) java.util.Collections.swap(order, i, j)
    }
    return order
}

internal fun workshopPageMap(current: File, pages: List<Pair<File, Int>>): List<Int?> =
    pages.map { (source, ordinal) -> ordinal.takeIf { source == current } }

internal class WorkshopState {
    var leaves by mutableStateOf(emptyList<Leaf>())
    var active by mutableStateOf<PageKey?>(null)
    var selected by mutableStateOf(emptySet<PageKey>())
    var status by mutableStateOf("")
    var job by mutableStateOf<Job?>(null)
    val leaf get() = leaves.firstOrNull { it.key == active }
    fun open(key: PageKey) { active = key }
    fun ordered(keys: Set<PageKey>) = leaves.filter { it.key in keys }
    fun move(keys: Set<PageKey>, by: Int) { leaves = moveWorkshopSelection(leaves, by) { it.key in keys } }
    fun removeSelected() {
        leaves = leaves.filterNot { it.key in selected }
        if (active in selected) open(leaves.first().key)
        selected = emptySet()
    }
    fun snapshot() = WorkPlan(leaves.toList())
}

internal class WorkshopDraft(val current: File, directory: File) {
    val temps = WorkshopTemps(directory)
    var state = WorkshopState()
    var staged: WorkPlan? = null
    fun restore(page: Int) {
        state = WorkshopState()
        staged?.let { plan ->
            state.leaves = plan.pages
            state.open(plan.pages[page.coerceIn(1, plan.pages.size) - 1].key)
        }
    }
}

internal data class WorkPlan(val pages: List<Leaf>) {
    fun changed(current: File) = pages.firstOrNull()?.let { first -> first.source.file != current || pages.size != first.source.count ||
            pages.withIndex().any { (index, p) -> p.source.file != current || p.turn != 0 || p.number != index + 1 } } == true

}

/** The staging callback takes ownership of exactly one new private file. The current input stays owned by the reader. */
@Composable
internal fun WorkshopDialog(draft: WorkshopDraft, book: Book, page: Int, library: Library, dismiss: () -> Unit,
                   stage: (File, List<Int?>) -> Unit, showError: (String) -> Unit,
                    onLeaveAction: (LeaveGuard?) -> Unit) {
    if (book.encrypted) {
        AlertDialog(onDismissRequest = dismiss, title = { Text("加密 PDF") }, text = {
            Text("暂不支持安全保留加密及权限的编辑副本。此文档只能使用允许的阅读功能。")
        }, confirmButton = { TextButton(onClick = dismiss) { Text("关闭") } })
        return
    }
    key(draft, book.id) { WorkshopSession(draft, book, page, library, dismiss, stage, showError, onLeaveAction) }
}

@Composable
private fun WorkshopSession(session: WorkshopDraft, book: Book, page: Int, library: Library, dismiss: () -> Unit,
                            stage: (File, List<Int?>) -> Unit, showError: (String) -> Unit,
                    onLeaveAction: (LeaveGuard?) -> Unit) {
    val ctx = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val current = session.current
    val state = session.state
    val temps = session.temps
    var confirmClose by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var exportGroups by remember { mutableStateOf<List<List<Leaf>>?>(null) }
    val latestError by rememberUpdatedState(showError)
    fun fail(e: Exception) { state.status = e.localizedMessage ?: "文件处理失败"; latestError(state.status) }
    fun runTask(task: suspend () -> Unit) {
        if (state.job != null) return
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try { state.status = ""; task() }
            catch (e: CancellationException) { state.status = "操作已取消"; throw e }
            catch (e: Exception) { fail(e) }
            finally { state.job = null }
        }
        state.job = job; job.start()
    }
    LaunchedEffect(current) {
        if (state.leaves.isNotEmpty()) return@LaunchedEffect
        try {
            val source = withContext(Dispatchers.IO) { sourceInfo(ctx, current, book.name) }
            state.leaves = (1..source.count).map { Leaf(source, it) }
            state.open(current to page.coerceIn(1, source.count))
        } catch (e: CancellationException) { throw e } catch (e: Exception) { fail(e) }
    }
    val merge = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) runTask {
            val sources = temps.io { check ->
                val created = mutableListOf<File>()
                try { uris.distinct().map { uri ->
                    val f = temps.newFile(".pdf").also(created::add); copyPicked(ctx, uri, f, 512L shl 20, check)
                    check(); sourceInfo(ctx, f, pickedName(ctx, uri)).copy(origin = uri)
                } } catch (failure: Throwable) { created.forEach(temps::drop); throw failure }
            }
            val additions = sources.flatMap { src -> (1..src.count).map { Leaf(src, it) } }
            state.leaves = state.leaves + additions; state.open(additions.first().key)
            state.status = "已追加 ${sources.size} 份 PDF，共 ${additions.size} 页。可逐页核对、移位或删除。"
        }
    }
    val treePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val groups = exportGroups; exportGroups = null
        if (uri != null && !groups.isNullOrEmpty()) runTask {
            val plan = state.snapshot()
            val count = temps.io { check -> exportPages(ctx, uri, groups, plan, temps, book, check) }
            state.status = "已在所选文件夹新建 $count 份 PDF。"
        }
    }
    fun launchPicker(block: () -> Unit) { try { block() } catch (e: Exception) { exportGroups = null; fail(e) } }
    fun export(split: Boolean) {
        val groups = mutableListOf(state.ordered(state.selected))
        if (split) groups += state.leaves.filter { it.key !in state.selected }
        exportGroups = groups
        launchPicker { treePicker.launch(null) }
    }
    val plan = remember(state.leaves) { state.snapshot() }
    fun changedFromStage(plan: WorkPlan) = session.staged?.let { it != plan } ?: plan.changed(current)
    val changed = changedFromStage(plan)
    val busy = state.job != null
    fun applyDraft(after: () -> Unit) {
        val latest = state.snapshot()
        if (!changedFromStage(latest)) { after(); return }
        runTask {
            val draft = temps.io { check -> buildPdf(ctx, latest, latest.pages, temps, check) }
            val pageMap = latest.pages.map { if(it.source.file == current) it.number else null }
            temps.release(draft)
            try { stage(draft, pageMap) } catch(e: Throwable) { draft.delete(); throw e }
            session.staged = latest
            dismiss(); after()
        }
    }
    val applyBeforeLeave by rememberUpdatedState<LeaveGuard> { after ->
        if(state.job != null) state.status="操作进行中，请稍后再切换" else applyDraft(after)
    }
    DisposableEffect(changed, busy) {
        onLeaveAction(if(changed || busy) ({ next -> applyBeforeLeave(next) }) else null)
        onDispose { onLeaveAction(null) }
    }
    fun close() { if (changed) confirmClose = true else dismiss() }
    Dialog(onDismissRequest = { if (!busy) close() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding().padding(horizontal = 12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("页面整理", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                    TextButton(onClick = { if (busy) state.job?.cancel() else close() }) { Text(if (busy) "取消操作" else "关闭") }
                    Button(enabled = !busy && changed, onClick = { applyDraft {} }) { Text("暂存") }
                }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (state.status.isNotBlank()) Text(state.status, style = MaterialTheme.typography.bodySmall)
                val leaf = state.leaf
                if (leaf == null) { if (state.status.isEmpty()) Text("正在读取 PDF…"); return@Column }
                val index = state.leaves.indexOf(leaf)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(enabled = !busy && index > 0, onClick = { state.open(state.leaves[index - 1].key) }) { Text("上一页") }
                    Text("${index + 1}/${state.leaves.size} · ${leaf.source.name} · 源页 ${leaf.number}", Modifier.weight(1f),
                        maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                    TextButton(enabled = !busy && index < state.leaves.lastIndex, onClick = { state.open(state.leaves[index + 1].key) }) { Text("下一页") }
                }
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                    WorkshopPreview(library, leaf)
                    OrganizerControls(state, !busy,
                        merge = { launchPicker { merge.launch(arrayOf("application/pdf")) } }, delete = { confirmDelete = true }, export = ::export)
                }
            }
        }
    }
    if (confirmClose) AlertDialog(onDismissRequest = { confirmClose = false }, title = { Text("放弃工作台内的修改？") },
        confirmButton = { TextButton(onClick = dismiss) { Text("放弃修改") } },
        dismissButton = { TextButton(onClick = { confirmClose = false }) { Text("继续编辑") } })
    if (confirmDelete) AlertDialog(onDismissRequest = { confirmDelete = false }, title = { Text("从工作副本删除 ${state.selected.size} 页？") },
        text = { Text(state.ordered(state.selected).take(10).joinToString("\n") { "${it.source.name} · 源页 ${it.number}" }) },
        confirmButton = { TextButton(onClick = { state.removeSelected(); confirmDelete = false }) { Text("删除所选") } },
        dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("取消") } })
}

@Composable
private fun Actions(content: @Composable RowScope.() -> Unit) {
    Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically, content = content)
}

@Composable
private fun Action(label: String, enabled: Boolean, onClick: () -> Unit) {
    TextButton(enabled = enabled, onClick = onClick) { Text(label) }
}

@Composable
private fun OrganizerControls(state: WorkshopState, enabled: Boolean, merge: () -> Unit,
                              delete: () -> Unit, export: (Boolean) -> Unit) {
    val selected = state.selected; val count = selected.size
    Text("最终页序 · 已选 $count / ${state.leaves.size} 页", style = MaterialTheme.typography.titleSmall)
    Actions {
        Action("添加多份 PDF", enabled, merge)
        Action("选中本来源", enabled) { state.selected = selected + state.leaves.filter { it.source == state.leaf?.source }.map { it.key } }
        Action("全选", enabled) { state.selected = state.leaves.mapTo(mutableSetOf()) { it.key } }
        Action("清空选择", enabled && count > 0) { state.selected = emptySet() }
    }
    LazyColumn(Modifier.fillMaxWidth().height(215.dp)) {
        itemsIndexed(state.leaves, key = { _, p -> "${p.source.file.path}/${p.number}" }) { index, p ->
            val background = if (p.key == state.active) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent
            Row(Modifier.fillMaxWidth().height(48.dp).background(background).clickable(enabled = enabled) { state.open(p.key) },
                verticalAlignment = Alignment.CenterVertically) {
                Checkbox(p.key in selected, enabled = enabled, onCheckedChange = { state.selected = if (it) selected + p.key else selected - p.key })
                Text("${index + 1}. ${p.source.name} · ${p.number}/${p.source.count}${if (p.turn != 0) " · ${p.turn}°" else ""}",
                    Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                Text("拖动", Modifier.pointerInput(p.key, enabled) {
                    if (!enabled) return@pointerInput
                    var dy = 0f
                    detectDragGesturesAfterLongPress(onDragStart = { dy = 0f }, onDragEnd = {
                        val all = state.leaves.toMutableList(); val from = all.indexOfFirst { it.key == p.key }
                        if (from >= 0) {
                            val to = (from + (dy / 48.dp.toPx()).roundToInt()).coerceIn(all.indices)
                            all.add(to, all.removeAt(from)); state.leaves = all
                        }
                    }) { change, delta -> dy += delta.y; change.consume() }
                }.padding(10.dp), style = MaterialTheme.typography.labelSmall)
            }
        }
    }
    Actions {
        val any = enabled && count > 0
        Action("前移", any) { state.move(selected, -1) }; Action("后移", any) { state.move(selected, 1) }
        Action("移到开头", any) { state.leaves = state.ordered(selected) + state.leaves.filterNot { it.key in selected } }
        Action("移到末尾", any) { state.leaves = state.leaves.filterNot { it.key in selected } + state.ordered(selected) }
        Action("右转 90°", any) { state.leaves = state.leaves.map { if (it.key in selected) it.copy(turn = (it.turn + 90) % 360) else it } }
        Action("删除所选", any && count < state.leaves.size, delete)
    }
    Actions {
        Action("提取所选为一份 PDF", enabled && count > 0) { export(false) }
        Action("拆分为所选与其余两份", enabled && count in 1 until state.leaves.size) { export(true) }
    }
}

private data class PagePreview(val bitmap: Bitmap, val aspect: Float)

@Composable
private fun WorkshopPreview(library: Library, leaf: Leaf) {
    var preview by remember(leaf.key) { mutableStateOf<PagePreview?>(null) }
    var error by remember(leaf.key) { mutableStateOf("") }
    LaunchedEffect(leaf.key) {
        try {
            val result = runInterruptible(Dispatchers.IO) {
                withRenderer(library.openReader(leaf.source.file)) { doc -> doc.openPage(leaf.number - 1).use { page ->
                    val scale = 1280f / max(page.width, page.height).coerceAtLeast(1)
                    val w = (page.width * scale).roundToInt().coerceIn(1, 1280); val h = (page.height * scale).roundToInt().coerceIn(1, 1280)
                    val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    try { bmp.eraseColor(AColor.WHITE); page.render(bmp, null, Matrix().apply { setScale(w.toFloat()/page.width, h.toFloat()/page.height) }, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        PagePreview(bmp, page.width.toFloat() / page.height)
                    } catch (failure: Throwable) { bmp.recycle(); throw failure }
                } }
            }
            preview = result
        } catch (e: CancellationException) { throw e } catch (e: Exception) { error = e.localizedMessage ?: "读取失败" }
    }
    val picture = preview
    if (picture == null) {
        Box(Modifier.fillMaxWidth().height(170.dp), contentAlignment = Alignment.Center) { Text(if (error.isEmpty()) "载入原页…" else "无法预览原页：$error") }
        return
    }
    val turn = leaf.turn
    val aspect = if (turn % 180 == 0) picture.aspect else 1f / picture.aspect
    BoxWithConstraints(Modifier.fillMaxWidth().height(220.dp).background(MaterialTheme.colorScheme.surfaceVariant),
        contentAlignment = Alignment.Center) {
        val width = minOf(maxWidth, maxHeight * aspect)
        Canvas(Modifier.size(width, width / aspect).clipToBounds().semantics {
            contentDescription = "${leaf.source.name} 第 ${leaf.number} 页原页预览"
        }) {
            val canvas = drawContext.canvas.nativeCanvas
            canvas.save()
            canvas.translate(size.width / 2, size.height / 2)
            canvas.rotate(turn.toFloat())
            val w = if (turn % 180 == 0) size.width else size.height
            val h = if (turn % 180 == 0) size.height else size.width
            canvas.drawBitmap(picture.bitmap, null, RectF(-w / 2, -h / 2, w / 2, h / 2), Paint(Paint.FILTER_BITMAP_FLAG))
            canvas.restore()
        }
    }
}

internal class WorkshopTemps(private val directory: File) {
    private val files = mutableSetOf<File>()
    private var users = 0
    private var closed = false
    @Synchronized fun newFile(suffix: String): File {
        check(!closed) { "工作台已关闭" }
        return File.createTempFile("workshop-", suffix, directory).also(files::add)
    }
    @Synchronized fun release(file: File) { check(files.remove(file)) }
    @Synchronized fun drop(file: File) { if (file in files && (!file.exists() || file.delete())) files.remove(file) }
    @Synchronized fun close() { closed = true; cleanup() }
    @Synchronized private fun cleanup() { if (closed && users == 0) { files.forEach { it.delete() }; files.clear() } }
    suspend fun <T> io(block: (() -> Unit) -> T): T {
        val task = currentCoroutineContext()
        return runInterruptible(Dispatchers.IO) {
            synchronized(this) { task.ensureActive(); check(!closed); users++ }
            try { block { task.ensureActive() } } finally { synchronized(this) { users--; cleanup() } }
        }
    }
}

private inline fun <T> withRenderer(fd: ParcelFileDescriptor, action: (PdfRenderer) -> T): T {
    val doc = try { PdfRenderer(fd) } catch (failure: Throwable) { fd.close(); throw failure }
    return doc.use(action)
}

private fun sourceInfo(ctx: Context, file: File, name: String): Source {
    PdfWorkshop.validateSource(ctx, file)
    val count = withRenderer(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)) { it.pageCount }
    require(count > 0) { "PDF 没有可用页" }
    return Source(file, name, count)
}

private fun requireSaf(uri: Uri) {
    require(uri.scheme == "content" && !uri.authority.isNullOrBlank()) { "请通过系统文件选择器选择文档" }
}

private fun pickedName(ctx: Context, uri: Uri): String {
    val name = try { ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
        if (it.moveToFirst()) it.getString(0) else null
    } } catch (e: RuntimeException) { if (e is CancellationException) throw e else null }
    return name?.substringAfterLast('/')?.substringAfterLast('\\')?.filterNot { it.isISOControl() }?.take(180)?.ifBlank { null } ?: "合并文档.pdf"
}

private fun transfer(input: InputStream, output: OutputStream, limit: Long, check: () -> Unit): Long {
    var total = 0L; val buf = ByteArray(64 * 1024)
    while (true) {
        check(); val n = input.read(buf); if (n < 0) return total
        total += n; require(total <= limit) { "来源文件过大（上限 ${limit shr 20} MiB）" }; output.write(buf, 0, n)
    }
}

private fun copyPicked(ctx: Context, uri: Uri, dest: File, limit: Long, check: () -> Unit) {
    requireSaf(uri)
    require(ctx.packageManager.resolveContentProvider(requireNotNull(uri.authority), 0)?.packageName != ctx.packageName) { "不能从应用内部提供方导入文件" }
    val asset = ctx.contentResolver.openAssetFileDescriptor(uri, "r") ?: throw IOException("无法打开来源")
    asset.use { fd ->
        val expected = fd.length; require(expected <= limit) { "来源文件过大（上限 ${limit shr 20} MiB）" }
        fd.createInputStream().use { input -> dest.outputStream().use { out ->
            val size = transfer(input, out, limit, check); fd.parcelFileDescriptor.checkError()
            require(size > 0 && (expected < 0 || expected == size)) { "来源文件为空或传输不完整" }
        } }
    }
}

private fun buildPdf(ctx: Context, plan: WorkPlan, pages: List<Leaf>, temps: WorkshopTemps, check: () -> Unit): File {
    require(pages.isNotEmpty()); val scratch = mutableListOf<File>()
    fun intermediate() = temps.newFile(".pdf").also(scratch::add)
    try {
        val first = pages.first().source
        val identity = pages.size == first.count && pages.withIndex().all { (i, p) -> p.source == first && p.number == i + 1 && p.turn == 0 }
        val result = intermediate().also { next ->
            if (identity) first.file.inputStream().use { input -> next.outputStream().use { transfer(input, it, Long.MAX_VALUE, check) } }
            else PdfWorkshop.assemble(ctx, pages.map { Sheet(it.source.file, it.number, it.turn) }, next)
        }
        check()
        val actual = withRenderer(ParcelFileDescriptor.open(result, ParcelFileDescriptor.MODE_READ_ONLY)) { it.pageCount }
        require(actual == pages.size) { "生成的页数不符，未交付此文件" }
        check(); scratch.remove(result); return result
    } finally { scratch.forEach(temps::drop) }
}

private fun docIdentity(uri: Uri): Pair<String?, String> = uri.authority to
    try { DocumentsContract.getDocumentId(uri) } catch (_: IllegalArgumentException) { uri.toString() }

private fun exportPages(ctx: Context, tree: Uri, groups: List<List<Leaf>>, plan: WorkPlan, temps: WorkshopTemps, book: Book, check: () -> Unit): Int {
    requireSaf(tree); require(DocumentsContract.isTreeUri(tree)) { "请选择输出文件夹" }
    val resolver = ctx.contentResolver
    val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
    val protected = (book.sources.map { Uri.parse(it.id) } + plan.pages.mapNotNull { it.source.origin } + parent).map(::docIdentity).toMutableSet()
    val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
    val names = mutableSetOf<String>()
    val columns = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME)
    (resolver.query(children, columns, null, null, null) ?: throw IOException("无法核对目标目录")).use { cursor ->
        require(!cursor.extras.getBoolean(DocumentsContract.EXTRA_LOADING)) { "目录正在加载，请重试" }
        while (cursor.moveToNext()) { check(); protected += tree.authority to cursor.getString(0); names += cursor.getString(1).orEmpty().lowercase() }
    }
    val created = mutableListOf<Uri>(); val prepared = mutableListOf<File>()
    val prefix = book.name.substringAfterLast('/').substringAfterLast('\\').substringBeforeLast('.').filter { it.isLetterOrDigit() || it in " -_" }.take(48).ifBlank { "PDF" }
    try {
        // Finish and validate every part locally before creating any user-visible documents.
        groups.forEach { prepared += buildPdf(ctx, plan, it, temps, check) }
        for ((i, file) in prepared.withIndex()) {
            check(); val suffix = if (groups.size == 1) "提取" else if (i == 0) "拆分-所选" else "拆分-其余"
            var name = "$prefix-$suffix.pdf"; var serial = 2
            while (!names.add(name.lowercase())) name = "$prefix-$suffix (${serial++}).pdf"
            val dest = DocumentsContract.createDocument(resolver, parent, "application/pdf", name) ?: throw IOException("无法创建 PDF")
            requireSaf(dest)
            require(dest.authority == parent.authority && DocumentsContract.isDocumentUri(ctx, dest) && docIdentity(dest) !in protected && created.none { docIdentity(it) == docIdentity(dest) }) { "输出位置异常，已停止写入" }
            created += dest
            val fd = resolver.openFileDescriptor(dest,"w") ?: throw IOException("无法写入新文档")
            ParcelFileDescriptor.AutoCloseOutputStream(fd).use { target ->
                file.inputStream().use { input -> require(transfer(input,target,Long.MAX_VALUE,check)==file.length()) { "PDF 写入不完整" } }
                target.flush(); fd.checkError()
            }
            check()
        }
        return created.size
    } catch (e: Throwable) {
        val leftovers = created.filterNot { uri -> try { DocumentsContract.deleteDocument(resolver, uri) } catch (_: Exception) { false } }
        if (leftovers.isNotEmpty()) throw IOException("输出未完成；文件提供方未能移除 ${leftovers.size} 份新文档，请检查所选目录", e)
        throw e
    } finally { prepared.forEach(temps::drop) }
}
