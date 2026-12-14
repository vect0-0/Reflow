package cn.yuegou.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas as AndroidCanvas
import android.graphics.Color as AColor
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.pdf.PdfRenderer
import cn.yuegou.engine.PhotoOrientation
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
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
import java.util.UUID
import kotlinx.coroutines.*
import kotlin.math.*

private typealias Point = Pair<Float, Float>
private typealias Strokes = List<List<Point>>
private val strokeKinds = setOf("ink", "drawing", "signature")
private val labels = mapOf("note" to "整页便签", "ink" to "批注笔迹", "text" to "文字", "check" to "勾号",
    "signature" to "手写签名", "drawing" to "绘图", "image" to "图片")

internal data class Source(val file: File, val name: String, val count: Int, val fields: List<FormFieldInfo>, val origin: Uri? = null)
internal data class Leaf(val source: Source, val number: Int, val turn: Int = 0) {
    val key get() = source.file to number
}
private typealias PageKey = Pair<File, Int>
internal data class Insert(
    val page: PageKey, val kind: String, val aspect: Float,
    val id: String = UUID.randomUUID().toString(), val x: Float = .1f, val y: Float = .15f,
    val width: Float = .36f, val height: Float = .07f, val angle: Int = 0, val text: String = "",
    val file: File? = null, val thumb: Bitmap? = null, val lines: Strokes = emptyList(),
    val author: String? = null, val createdAt: Long = System.currentTimeMillis(),
) {
    // Rotate in physical page space. A unit square in normalized coordinates isn't square on paper.
    fun point(u: Float, v: Float): Point {
        val theta = Math.toRadians(angle.toDouble()); val c = cos(theta).toFloat(); val s = sin(theta).toFloat()
        val dx = (u - .5f) * width; val dy = (v - .5f) * height
        return (x + width / 2 + dx * c - dy * s / aspect) to (y + height / 2 + dx * s * aspect + dy * c)
    }
    fun hit(px: Float, py: Float): Boolean {
        val theta = Math.toRadians(angle.toDouble()); val c = cos(theta).toFloat(); val s = sin(theta).toFloat()
        val dx = px - x - width / 2; val dy = py - y - height / 2
        return abs(dx * c + dy * s / aspect) <= width / 2 && abs(-dx * s * aspect + dy * c) <= height / 2
    }
    fun fit(): Insert {
        val theta = Math.toRadians(angle.toDouble()); val c = abs(cos(theta)).toFloat(); val s = abs(sin(theta)).toFloat()
        // Keep the stored (unrotated) rectangle and its rotated preview inside the page.
        val spanX = max(width, width * c + height * s / aspect)
        val spanY = max(height, height * c + width * s * aspect)
        val scale = 1f / maxOf(1f, spanX, spanY)
        val w = width * scale; val h = height * scale
        val rx = min(.5f, spanX * scale / 2); val ry = min(.5f, spanY * scale / 2)
        return copy(x = (x + width / 2).coerceIn(rx, 1f - rx) - w / 2,
            y = (y + height / 2).coerceIn(ry, 1f - ry) - h / 2, width = w, height = h)
    }
    fun addition() = PageAddition(page.second, kind, x, y, width, height, angle, text, file, lines)
    fun mark(): NativeMark {
        val absolute = lines.map { line -> line.map { (u, v) -> point(u, v).let { (a,b) -> a.coerceIn(0f,1f) to b.coerceIn(0f,1f) } } }
        val bounds = if (kind == "ink") strokeBounds(absolute) else ContentRect(x, y, x + width, y + height)
        return NativeMark(id = id, page = page.second, kind = kind, rects = listOf(bounds), body = text.takeIf { kind == "note" },
            color = if (kind == "note") AColor.rgb(255, 196, 64) else AColor.rgb(30, 63, 110), lines = absolute, author = author, createdAt = createdAt)
    }
}

private fun strokeBounds(lines: Strokes): ContentRect {
    var x = 1f; var y = 1f; var r = 0f; var b = 0f
    for (line in lines) for ((a, v) in line) { x = min(x, a); r = max(r, a); y = min(y, v); b = max(b, v) }
    // Even a horizontal/vertical stroke needs a nonzero annotation rectangle.
    return ContentRect((x - .002f).coerceAtLeast(0f), (y - .002f).coerceAtLeast(0f),
        (r + .002f).coerceAtMost(1f), (b + .002f).coerceAtMost(1f))
}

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
    var inserts by mutableStateOf(emptyList<Insert>())
    var fields by mutableStateOf(emptyMap<Pair<File,String>,String>())
    var objectId by mutableStateOf<String?>(null)
    var pen by mutableStateOf<String?>(null)
    var replacing by mutableStateOf<String?>(null)
    var strokes by mutableStateOf<Strokes>(emptyList())
    var tab by mutableIntStateOf(0)
    var aspect by mutableFloatStateOf(0f)
    var status by mutableStateOf("")
    var job by mutableStateOf<Job?>(null)
    val leaf get() = leaves.firstOrNull { it.key == active }
    val chosen get() = inserts.find { it.id == objectId && it.page == active }
    fun open(key: PageKey) { if (key != active) { active = key; aspect = 0f; objectId = null } }
    fun update(obj: Insert) { inserts = inserts.map { if (it.id == obj.id) obj else it } }
    fun add(obj: Insert) { inserts = inserts + obj.fit(); objectId = obj.id }
    fun startPen(kind: String, replace: String? = null) { pen = kind; replacing = replace; strokes = emptyList() }
    fun endPen() { pen = null; replacing = null; strokes = emptyList() }
    fun finishPen() {
        val key = active ?: return; val kind = pen ?: return
        if (strokes.isEmpty() || aspect <= 0f) return
        val b = strokeBounds(strokes); val w = b.right - b.left; val h = b.bottom - b.top
        val obj = Insert(key, kind, aspect, id = replacing ?: UUID.randomUUID().toString(), x = b.left, y = b.top,
            width = w, height = h, lines = strokes.map { line -> line.map { (x,y) -> (x - b.left) / w to (y - b.top) / h } })
        if (replacing != null) { update(obj); objectId = obj.id } else add(obj)
        endPen()
    }
    fun ordered(keys: Set<PageKey>) = leaves.filter { it.key in keys }
    fun move(keys: Set<PageKey>, by: Int) { leaves = moveWorkshopSelection(leaves, by) { it.key in keys } }
    fun removeSelected() {
        leaves = leaves.filterNot { it.key in selected }; inserts = inserts.filterNot { it.page in selected }
        val retained = leaves.mapTo(mutableSetOf()) { it.source.file }
        fields = fields.filterKeys { it.first in retained }
        if (active in selected) open(leaves.first().key)
        selected = emptySet()
    }
    fun snapshot() = WorkPlan(leaves.toList(), inserts.toList(), fields.toMap())
}

internal class WorkshopDraft(val current: File, directory: File) {
    val temps = WorkshopTemps(directory)
    var state = WorkshopState()
    var staged: WorkPlan? = null
    fun restore(page: Int) {
        state = WorkshopState()
        staged?.let { plan ->
            state.leaves = plan.pages
            state.inserts = plan.inserts
            state.fields = plan.fields
            state.open(plan.pages[page.coerceIn(1, plan.pages.size) - 1].key)
        }
    }
}

internal data class WorkPlan(val pages: List<Leaf>, val inserts: List<Insert>, val fields: Map<Pair<File,String>,String>) {
    fun changed(current: File) = inserts.isNotEmpty() || fields.isNotEmpty() ||
        pages.firstOrNull()?.let { first -> first.source.file != current || pages.size != first.source.count ||
            pages.withIndex().any { (index, p) -> p.source.file != current || p.turn != 0 || p.number != index + 1 } } == true
    val complete get() = inserts.none { it.kind in setOf("text", "note") && it.text.isBlank() }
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
                    // Preflight unknown SAF inputs through the engine's encryption/signature policy before offering edits.
                    val checked = temps.newFile(".pdf").also(created::add)
                    check(); PdfWorkshop.decorate(ctx, f, checked, emptyMap(), emptyList()); temps.drop(f)
                    check(); sourceInfo(ctx, checked, pickedName(ctx, uri)).copy(origin = uri)
                } } catch (failure: Throwable) { created.forEach(temps::drop); throw failure }
            }
            val additions = sources.flatMap { src -> (1..src.count).map { Leaf(src, it) } }
            state.leaves = state.leaves + additions; state.open(additions.first().key)
            state.status = "已追加 ${sources.size} 份 PDF，共 ${additions.size} 页。可逐页核对、移位或删除。"
        }
    }
    val image = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val key = state.active; val aspect = state.aspect
        if (uri != null && key != null && aspect > 0) runTask {
            val (file, thumb) = temps.io { check -> loadImage(ctx, uri, temps, check) }
            val width = .4f; val height = width * aspect * thumb.height / thumb.width
            state.add(Insert(key, "image", aspect, width = width, height = height, file = file, thumb = thumb))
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
    val plan = remember(state.leaves, state.inserts, state.fields) { state.snapshot() }
    fun changedFromStage(plan: WorkPlan) = session.staged?.let { it != plan } ?: plan.changed(current)
    val changed = changedFromStage(plan)
    val busy = state.job != null
    fun applyDraft(after: () -> Unit) {
        if (state.pen != null) { if(state.strokes.isNotEmpty()) state.finishPen() else state.endPen() }
        val latest = state.snapshot()
        if (!latest.complete) { state.status="请先完成空白说明或删除该对象"; return }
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
    DisposableEffect(changed, state.pen != null, busy) {
        onLeaveAction(if(changed || state.pen != null || busy) ({ next -> applyBeforeLeave(next) }) else null)
        onDispose { onLeaveAction(null) }
    }
    fun close() { if (changed || state.pen != null) confirmClose = true else dismiss() }
    Dialog(onDismissRequest = { if (!busy) close() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding().padding(horizontal = 12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("PDF 工作台", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                    TextButton(onClick = { if (busy) state.job?.cancel() else close() }) { Text(if (busy) "取消操作" else "关闭") }
                    Button(enabled = !busy && changed && plan.complete && state.pen == null, onClick = { applyDraft {} }) { Text("暂存") }
                }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (state.status.isNotBlank()) Text(state.status, style = MaterialTheme.typography.bodySmall)
                if (!plan.complete) Text("请补全空白的文字或便签，或删除该对象。", color = MaterialTheme.colorScheme.error)
                val leaf = state.leaf
                if (leaf == null) { if (state.status.isEmpty()) Text("正在读取 PDF…"); return@Column }
                TabRow(selectedTabIndex = state.tab) {
                    listOf("原页编辑", "交互表单", "页面整理").forEachIndexed { i, label ->
                        Tab(selected = state.tab == i, enabled = !busy && state.pen == null,
                            onClick = { state.tab = i }, text = { Text(label) })
                    }
                }
                val index = state.leaves.indexOf(leaf)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(enabled = !busy && state.pen == null && index > 0, onClick = { state.open(state.leaves[index - 1].key) }) { Text("上一页") }
                    Text("${index + 1}/${state.leaves.size} · ${leaf.source.name} · 源页 ${leaf.number}", Modifier.weight(1f),
                        maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                    TextButton(enabled = !busy && state.pen == null && index < state.leaves.lastIndex, onClick = { state.open(state.leaves[index + 1].key) }) { Text("下一页") }
                }
                if (state.tab == 1) {
                    WorkshopForms(state, leaf.source, !busy)
                } else {
                    Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                        if (leaf.turn != 0 && state.tab == 0) Text("按来源页方向编辑，整理后将整页旋转 ${leaf.turn}°。", style = MaterialTheme.typography.bodySmall)
                        WorkshopPreview(library, state, leaf, busy)
                        if (state.tab == 0) EditorControls(state, !busy && state.aspect > 0f) {
                            launchPicker { image.launch(arrayOf("image/jpeg", "image/png")) }
                        } else OrganizerControls(state, !busy, plan.complete,
                            merge = { launchPicker { merge.launch(arrayOf("application/pdf")) } }, delete = { confirmDelete = true }, export = ::export)
                    }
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
private fun EditorControls(state: WorkshopState, enabled: Boolean, pickImage: () -> Unit) {
    val key = state.active ?: return
    val prefs = LocalContext.current.getSharedPreferences("reader_ink",Context.MODE_PRIVATE)
    val pen = state.pen
    if (pen != null) {
        Text("${labels[pen]} · 在原页上书写，抬手可另起一笔。")
        Actions {
            Action("撤销一笔", enabled && state.strokes.isNotEmpty()) { state.strokes = state.strokes.dropLast(1) }
            Action("完成笔迹", enabled && state.strokes.isNotEmpty(), state::finishPen)
            Action("取消书写", enabled, state::endPen)
        }
        return
    }
    Actions {
        listOf("note", "text", "check", "image", "ink", "signature", "drawing").forEach { kind ->
            Action(labels.getValue(kind), enabled) {
                when (kind) {
                    in strokeKinds -> state.startPen(kind)
                    "image" -> pickImage()
                    else -> {
                        val w = if (kind == "text") .36f else .065f
                        val h = if (kind == "text") .065f else w * state.aspect
                        state.add(Insert(key, kind, state.aspect, width = w, height = h, author = if(kind=="note") prefs.getString("author", null) else null))
                    }
                }
            }
        }
    }
    val objects = state.inserts.filter { it.page == key }
    if (objects.isEmpty()) return
    Actions {
        objects.forEachIndexed { index, obj ->
            Action("${if (state.objectId == obj.id) "● " else ""}${labels[obj.kind]} ${index + 1}", enabled) { state.objectId = obj.id }
        }
    }
    val obj = state.chosen ?: return
    if (obj.kind == "note") OutlinedTextField(obj.author.orEmpty(), { value ->
        val name=value.take(40); state.update(obj.copy(author=name));prefs.edit().putString("author",name).apply()
    }, label={Text("我的署名（可留空）")}, singleLine=true, enabled=enabled)
    if (obj.kind == "text" || obj.kind == "note") OutlinedTextField(value = obj.text,
        onValueChange = { state.update(obj.copy(text = it)) }, enabled = enabled, modifier = Modifier.fillMaxWidth(),
        label = { Text(if (obj.kind == "note") "便签内容" else "放置到原页的文字") }, singleLine = obj.kind == "text", maxLines = if (obj.kind == "text") 1 else 4)
    Text("拖动对象可移动；点原页空白处可定位所选对象。", style = MaterialTheme.typography.bodySmall)
    Actions {
        fun scale(factor: Float) {
            val w = (obj.width * factor).coerceIn(.005f, 1f); val h = (obj.height * factor).coerceIn(.005f, 1f)
            state.update(obj.copy(x = obj.x + (obj.width - w) / 2, y = obj.y + (obj.height - h) / 2, width = w, height = h).fit())
        }
        Action("缩小", enabled) { scale(.85f) }; Action("放大", enabled) { scale(1f / .85f) }
        if (obj.kind != "note") {
            Action("左转 15°", enabled) { state.update(obj.copy(angle = (obj.angle + 345) % 360).fit()) }
            Action("右转 15°", enabled) { state.update(obj.copy(angle = (obj.angle + 15) % 360).fit()) }
        }
        if (obj.kind in strokeKinds) Action("重绘", enabled) { state.startPen(obj.kind, obj.id) }
        Action("删除对象", enabled) { state.inserts = state.inserts.filterNot { it.id == obj.id }; state.objectId = null }
    }
}

@Composable
private fun WorkshopForms(state: WorkshopState, source: Source, enabled: Boolean) {
    if (source.fields.isEmpty()) { Text("此 PDF 没有可填写的交互字段。扫描表格可在原页编辑中添加文字或勾号。", Modifier.padding(12.dp)); return }
    Text("${source.name} · ${source.fields.size} 个文档字段", Modifier.padding(vertical = 8.dp))
    LazyColumn(Modifier.fillMaxSize()) {
        itemsIndexed(source.fields, key = { _, f -> f.name }) { _, field ->
            val key = source.file to field.name
            val value = state.fields[key] ?: field.value
            val label = field.label.ifBlank { field.name }
            fun set(new: String) { state.fields = if (new == field.value) state.fields - key else state.fields + (key to new) }
            when (field.kind) {
                "check" -> {
                    val checked = value.lowercase() !in setOf("", "off", "false", "0", "no")
                    Row(Modifier.fillMaxWidth().clickable(enabled = enabled) { set(if (checked) "false" else "true") },
                        verticalAlignment = Alignment.CenterVertically) { Checkbox(checked, null); Text(label, Modifier.padding(8.dp)) }
                }
                "choice" -> {
                    var expanded by remember(source.file, field.name) { mutableStateOf(false) }
                    Box { OutlinedButton(enabled = enabled, onClick = { expanded = true }) { Text("$label：${field.labels.getOrNull(field.options.indexOf(value)) ?: value}") }
                        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                            field.options.forEachIndexed { i, option -> DropdownMenuItem(text = { Text(field.labels.getOrNull(i) ?: option) }, onClick = { set(option); expanded = false }) }
                        }
                    }
                }
                "text" -> OutlinedTextField(value = value, onValueChange = ::set, enabled = enabled,
                    label = { Text(label) }, modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp))
            }
        }
    }
}

@Composable
private fun OrganizerControls(state: WorkshopState, enabled: Boolean, complete: Boolean, merge: () -> Unit,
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
        Action("提取所选为一份 PDF", complete && enabled && count > 0) { export(false) }
        Action("拆分为所选与其余两份", complete && enabled && count in 1 until state.leaves.size) { export(true) }
    }
}

private data class PagePreview(val bitmap: Bitmap, val aspect: Float)

@Composable
private fun WorkshopPreview(library: Library, state: WorkshopState, leaf: Leaf, busy: Boolean) {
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
            preview = result; state.aspect = result.aspect
        } catch (e: CancellationException) { throw e } catch (e: Exception) { error = e.localizedMessage ?: "读取失败"; state.aspect = 0f }
    }
    val picture = preview
    if (picture == null) {
        Box(Modifier.fillMaxWidth().height(170.dp), contentAlignment = Alignment.Center) { Text(if (error.isEmpty()) "载入原页…" else "无法预览原页：$error") }
        return
    }
    val turn = if (state.tab == 2) leaf.turn else 0
    val aspect = if (turn % 180 == 0) picture.aspect else 1f / picture.aspect
    var pending by remember(leaf.key, state.pen) { mutableStateOf<List<Point>>(emptyList()) }
    BoxWithConstraints(Modifier.fillMaxWidth().height(if (state.tab == 2) 220.dp else 350.dp)
        .background(MaterialTheme.colorScheme.surfaceVariant), contentAlignment = Alignment.Center) {
        val width = minOf(maxWidth, maxHeight * aspect)
        Canvas(Modifier.size(width, width / aspect).clipToBounds().semantics { contentDescription = "${leaf.source.name} 第 ${leaf.number} 页原页预览" }
            .pointerInput(leaf.key, state.pen, state.tab, busy) {
                if (state.tab != 0 || busy) return@pointerInput
                try { awaitEachGesture {
                    val down = awaitFirstDown(); val startX = (down.position.x / size.width).coerceIn(0f,1f)
                    val startY = (down.position.y / size.height).coerceIn(0f,1f)
                    val drawing = state.pen != null
                    val hit = state.inserts.lastOrNull { it.page == leaf.key && it.hit(startX, startY) }
                    if (drawing || hit != null) down.consume()
                    if (!drawing && hit != null) state.objectId = hit.id
                    val line = mutableListOf(startX to startY); if (drawing) pending = line.toList()
                    var moved = false
                    do {
                        val event = awaitPointerEvent(); val pointer = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (pointer.isConsumed || event.changes.count { it.pressed } > 1) break
                        val px = (pointer.position.x / size.width).coerceIn(0f,1f); val py = (pointer.position.y / size.height).coerceIn(0f,1f)
                        if ((pointer.position - down.position).getDistance() > viewConfiguration.touchSlop) moved = true
                        if (drawing) {
                            pointer.consume()
                            if (line.size < 8192 && (line.last() != (px to py) || line.size == 1)) { line += px to py; pending = line.toList() }
                        } else if (hit != null) {
                            pointer.consume(); state.update(hit.copy(x = hit.x + px - startX, y = hit.y + py - startY).fit())
                        }
                        if (!pointer.pressed) {
                            if (drawing) state.strokes = state.strokes + listOf(line.toList())
                            else if (!moved && hit == null) state.chosen?.let { state.update(it.copy(x = px - it.width/2, y = py - it.height/2).fit()) }
                            break
                        }
                    } while (true)
                    pending = emptyList()
                } } finally { pending = emptyList() }
            }) {
            val c = drawContext.canvas.nativeCanvas; val w = if (turn % 180 == 0) size.width else size.height
            val h = if (turn % 180 == 0) size.height else size.width
            c.save(); c.translate(size.width/2, size.height/2); c.rotate(turn.toFloat()); c.translate(-w/2, -h/2)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            c.drawBitmap(picture.bitmap, null, RectF(0f, 0f, w, h), paint)
            for (obj in state.inserts) if (obj.page == leaf.key && obj.id != state.replacing) drawInsert(c, obj, w, h, state.tab == 0 && obj.id == state.objectId)
            if (state.pen != null) stroke(c, state.strokes + listOf(pending), w, h, max(1.4f, w * .003f))
            c.restore()
        }
    }
}

private fun stroke(c: AndroidCanvas, lines: Strokes, w: Float, h: Float, weight: Float) {
    val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = AColor.rgb(30,63,110); style = Paint.Style.STROKE
        strokeWidth = weight; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    for (line in lines) if (line.isNotEmpty()) {
        val first = line.first(); val path = Path().apply { moveTo(first.first * w, first.second * h)
            for (i in 1 until line.size) lineTo(line[i].first * w, line[i].second * h) }
        c.drawPath(path, p)
        if (line.size == 1 || (line.size == 2 && line.first() == line.last())) c.drawPoint(first.first * w, first.second * h, p)
    }
}

private fun drawInsert(c: AndroidCanvas, obj: Insert, w: Float, h: Float, selected: Boolean) {
    val bw = obj.width * w; val bh = obj.height * h
    c.save(); c.translate(obj.x * w, obj.y * h); c.rotate(obj.angle.toFloat(), bw/2, bh/2)
    val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply { color = AColor.rgb(30,63,110) }
    when (obj.kind) {
        in strokeKinds -> stroke(c, obj.lines, bw, bh, max(1.4f, w * .003f))
        "image" -> obj.thumb?.let { c.drawBitmap(it, null, RectF(0f,0f,bw,bh), p) }
        "note" -> { p.color = AColor.rgb(255,196,64); c.drawRoundRect(0f,0f,bw,bh,bw*.1f,bw*.1f,p)
            p.color = AColor.DKGRAY; p.strokeWidth = max(1f,bw*.05f)
            for (i in 1..3) c.drawLine(bw*.2f,bh*i/4,bw*.8f,bh*i/4,p) }
        "check" -> { p.style = Paint.Style.STROKE; p.strokeWidth = min(bh,bw)*.1f
            c.drawPath(Path().apply { moveTo(.08f*bw,.52f*bh); lineTo(.38f*bw,.84f*bh); lineTo(.93f*bw,.1f*bh) }, p) }
        "text" -> { val text = obj.text.ifEmpty { "文字" }; p.textSize = bh
            p.textSize *= min(bh / (p.descent() - p.ascent()).coerceAtLeast(.001f), bw / p.measureText(text).coerceAtLeast(.001f))
            c.drawText(text,0f,(bh - p.descent() - p.ascent())/2,p) }
    }
    if (selected) { p.style = Paint.Style.STROKE; p.color = AColor.rgb(0,103,175); p.strokeWidth = 2f
        c.drawRect(0f,0f,bw,bh,p) }
    c.restore()
}

/** Delay cleanup until a cancelled blocking PDF operation has actually unwound. */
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
    val fields = PdfWorkshop.fields(ctx, file)
    val count = withRenderer(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)) { it.pageCount }
    require(count > 0) { "PDF 没有可用页" }
    return Source(file, name, count, fields)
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

private fun loadImage(ctx: Context, uri: Uri, temps: WorkshopTemps, check: () -> Unit): Pair<File, Bitmap> {
    val file = temps.newFile(".img")
    try {
        copyPicked(ctx, uri, file, 64L shl 20, check); check()
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }; BitmapFactory.decodeFile(file.path, bounds)
        require(bounds.outMimeType in setOf("image/jpeg", "image/png") && bounds.outWidth > 0 && bounds.outHeight > 0) { "请选择可解码的 JPG 或 PNG 图片" }
        var sample = 1
        while (max(bounds.outWidth, bounds.outHeight) / sample > 512) sample *= 2
        val bmp = BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample }) ?: throw IOException("图片解码失败")
        val orientation = PhotoOrientation.read(file)
        val transform = Matrix().apply { when (orientation) {
            2 -> setScale(-1f,1f); 3 -> setRotate(180f); 4 -> setScale(1f,-1f)
            5 -> { setRotate(90f); postScale(-1f,1f) }; 6 -> setRotate(90f)
            7 -> { setRotate(-90f); postScale(-1f,1f) }; 8 -> setRotate(-90f)
        } }
        val preview = if (transform.isIdentity) bmp else Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, transform, true)
        if (preview !== bmp) bmp.recycle()
        return file to preview
    } catch (failure: Throwable) { temps.drop(file); throw failure }
}

/** Apply to source ordinals before assembling. Rotation then carries content and annotations together. */
private fun buildPdf(ctx: Context, plan: WorkPlan, pages: List<Leaf>, temps: WorkshopTemps, check: () -> Unit): File {
    require(pages.isNotEmpty()); val scratch = mutableListOf<File>()
    fun intermediate() = temps.newFile(".pdf").also(scratch::add)
    try {
        val files = pages.groupBy { it.source }.mapValues { (src, leaves) ->
            check(); var input = src.file
            val keep = leaves.mapTo(mutableSetOf()) { it.key }
            val (marks, decorations) = plan.inserts.filter { it.page in keep }.partition { it.kind == "note" || it.kind == "ink" }
            val fields = plan.fields.filterKeys { it.first == src.file }.mapKeys { it.key.second }
            if (fields.isNotEmpty() || decorations.isNotEmpty()) {
                val next = intermediate(); PdfWorkshop.decorate(ctx, input, next, fields, decorations.map(Insert::addition)); input = next; check()
            }
            if (marks.isNotEmpty()) {
                val next = intermediate(); PdfAnnotations.apply(ctx, input, next, marks.map(Insert::mark), emptySet()); input = next; check()
            }
            input
        }
        val first = pages.first().source
        val identity = files.size == 1 && pages.size == first.count && pages.withIndex().all { (i, p) -> p.number == i + 1 && p.turn == 0 }
        val result = if (identity && files.getValue(first) in scratch) files.getValue(first) else intermediate().also { next ->
            if (identity) first.file.inputStream().use { input -> next.outputStream().use { transfer(input, it, Long.MAX_VALUE, check) } }
            else PdfWorkshop.assemble(ctx, pages.map { Sheet(files.getValue(it.source), it.number, it.turn) }, next)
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
