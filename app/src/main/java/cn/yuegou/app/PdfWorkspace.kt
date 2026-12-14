package cn.yuegou.app

import android.content.Context
import android.graphics.RectF
import androidx.compose.runtime.*
import cn.yuegou.engine.*
import cn.yuegou.storage.*
import java.io.Closeable
import java.io.File
import java.util.UUID
import kotlinx.coroutines.*

/** All edits address the displayed file. A stage absorbs its input edits and starts a new
 * overlay. The saved snapshot remains available for independent delivery until publication. */
internal class PdfWorkspace private constructor(private val ctx: Context, val source: Book,
        private val versions: WorkingPdfStore, initial: WorkingPdf, baseline: LocalAnnotations) : Closeable {
    var saved by mutableStateOf(initial); private set
    var preview by mutableStateOf<File?>(null); private set
    var previous by mutableStateOf<List<Int?>>((1..initial.pages).toList()); private set
    val file get() = preview ?: saved.file
    val pages get() = previous.size
    private val owned = mutableSetOf<File>()
    private var committed = baseline
    private var index by mutableStateOf(baseline.rows())
    private val pending = mutableStateMapOf<String, NativeMark?>()
    private val newRows = mutableMapOf<String, TextAnnotation>()
    private var saving by mutableStateOf(false)
    var stagedBookmarks by mutableStateOf(emptySet<Int>())
        private set
    fun toggleStagedBookmark(page: Int) {
        if (saving || page !in 1..pages || previous[page - 1] != null) return
        stagedBookmarks = if (page in stagedBookmarks) stagedBookmarks - page else stagedBookmarks + page
    }
    private fun checkIdle() = check(!saving) { "工作版本正在保存" }
    var native by mutableStateOf(emptyList<NativeMark>()); private set
    val dirty get() = preview != null || pending.isNotEmpty()
    val needsLocalEmbedding get() = !source.encrypted && saved.revision == 0L && preview == null && index.isNotEmpty()
    private val overlayLocal get() = saved.revision == 0L && preview == null

    private fun base() = project(native, index, overlayLocal)
    fun visible(): List<NativeMark> = base().apply {
        for ((id, mark) in pending) if (mark == null) remove(id) else put(id, mark)
    }.values.toList()
    fun editable(mark: NativeMark) = !saving && !source.readOnlyOriginal && !mark.locked &&
        (!source.encrypted || mark.id in index || mark.id in newRows)
    fun newPaper(): File = temporary("review-paper-")
    private fun temporary(prefix: String) = File.createTempFile(prefix, ".pdf", ctx.cacheDir).also(owned::add)
    fun loaded(marks: List<NativeMark>) { native = marks }

    fun highlight(selection: ContentSelection, color: Int): NativeMark = selected(selection, "highlight", null, null, color)

    fun discuss(selection: ContentSelection, body: String, author: String?): NativeMark =
        selected(selection, "discussion", body, author, InkColors.overlay(null, true))

    private fun selected(selection: ContentSelection, kind: String, body: String?, author: String?, color: Int): NativeMark {
        require(selection.page in 1..pages && selection.end > selection.start && selection.start >= 0 && selection.bands.isNotEmpty())
        require(kind != "discussion" || !body.isNullOrBlank())
        val mark = NativeMark(UUID.randomUUID().toString(), selection.page, kind, selection.bands, body,
            color, author = author, createdAt = System.currentTimeMillis(), quote = selection.text)
        return add(mark, selection.start, selection.end)
    }

    fun reply(root: NativeMark, body: String, author: String?): NativeMark {
        require(body.isNotBlank() && root.kind in setOf("discussion", "note"))
        check(visible().any { it.id == root.id && it.page == root.page && it.kind == root.kind }) { "讨论已不存在" }
        val mark = NativeMark(UUID.randomUUID().toString(), root.page, "reply", emptyList(), body, root.color,
            author = author, createdAt = System.currentTimeMillis(), parentId = root.id)
        return add(mark, 0, 0)
    }

    private fun add(mark: NativeMark, start: Int, end: Int): NativeMark {
        checkIdle()
        val time = requireNotNull(mark.createdAt)
        newRows[mark.id] = TextAnnotation(mark.id, mark.page, start, end, mark.quote.orEmpty(), mark.boxes(),
            mark.body, time, time, mark.color, mark.kind, mark.author, mark.parentId)
        pending[mark.id] = mark
        return mark
    }

    fun update(mark: NativeMark, replacement: NativeMark?) {
        if (saving || replacement == mark || !editable(mark)) return
        val visible = visible().associateBy { it.id }
        if (visible[mark.id] != mark) return
        if (replacement != null) {
            require(replacement.copy(body = mark.body, color = mark.color) == mark) { "仅支持更改正文或颜色" }
            require(mark.kind != "highlight" || replacement.body == null)
            require(mark.kind !in setOf("discussion", "reply", "note") || !replacement.body.isNullOrBlank())
        }
        val base = base()
        fun change(id: String, after: NativeMark?) {
            if (base[id] == after) pending.remove(id) else pending[id] = after
            if (after == null) newRows.remove(id)
        }
        if (replacement == null && mark.kind in setOf("discussion", "note", "reply")) {
            val children = visible.values.filter { it.kind == "reply" }.groupBy { it.parentId }
            val queue = ArrayDeque(listOf(mark.id))
            val seen = hashSetOf(mark.id)
            while (queue.isNotEmpty()) for (child in children[queue.removeFirst()].orEmpty()) {
                if (!editable(child)) return
                if (seen.add(child.id)) queue.addLast(child.id)
            }
            for (id in seen) change(id, null)
        } else change(mark.id, replacement)
    }

    /** Compute the PDF diff from the actual input, independently of asynchronous paper loading.
     * After the first save, missing embedded IDs must never be resurrected from the search index. */
    private suspend fun prepare(input: File, rows: Map<String, TextAnnotation>, overlay: Boolean,
                                changes: Map<String, NativeMark?>): File {
        check(!source.encrypted) { "不能生成解密工作副本" }
        val physical = withContext(Dispatchers.IO) { PdfAnnotations.read(ctx, input) }
        val known = physical.associateBy { it.id }
        val desired = project(physical, rows, overlay)
        for ((id, mark) in changes) if (mark == null) desired.remove(id) else desired[id] = mark
        val deletes = known.keys - desired.keys
        val upserts = desired.values.filter { known[it.id] != it }
        // apply() also splits a writable legacy Highlight+Contents (including its /IRT tree).
        if (deletes.isEmpty() && upserts.isEmpty()) {
            if (physical.none { it.kind == "discussion" && it.id.startsWith(legacyDiscussionId("")) }) return input
            // Read-only/signed originals may be delivered intact even when they contain an
            // old combined annotation. Never swallow a failure when there are edits to write.
            return try {
                rewrite(input, emptyList(), emptySet())
            } catch (_: SecurityException) { input } catch (_: IllegalArgumentException) { input }
        }
        return rewrite(input, upserts, deletes)
    }

    private suspend fun rewrite(input: File, upserts: List<NativeMark>, deletes: Set<String>): File {
        val output = temporary("pending-")
        withContext(Dispatchers.IO) { PdfAnnotations.apply(ctx, input, output, upserts, deletes) }
        return output
    }

    suspend fun savedForDelivery(): File = if (source.encrypted) saved.file else
        prepare(saved.file, committed.rows(), saved.revision == 0L, emptyMap())

    suspend fun materialize(): File = prepare(file, index, overlayLocal, pending.toMap())

    /** Fold the visible edits into index rows using the current page coordinate system. */
    private fun editedRows(): Map<String, TextAnnotation> {
        val rows = index.toMutableMap().apply { putAll(newRows) }
        for ((id, mark) in pending) {
            if (mark == null) { rows.remove(id); continue }
            val row = rows[id] ?: continue // edits to native-only marks live in their PDF
            if (mark.body != row.body || mark.color != row.asMark().color) {
                rows[id] = row.copy(body = mark.body, color = if (mark.color == row.asMark().color) row.color else mark.color,
                    updatedAt = System.currentTimeMillis())
            }
        }
        return rows
    }

    private var workshop: WorkshopDraft? = null
    private var workshopBase: Map<String, TextAnnotation>? = null

    suspend fun workshopInput(page: Int): WorkshopDraft {
        val draft = workshop
        if (draft != null && pending.isEmpty()) {
            draft.restore(page)
            return draft
        }
        val prepared = materialize()
        draft?.temps?.close()
        workshopBase = editedRows()
        return WorkshopDraft(prepared, ctx.cacheDir).also { workshop = it }
    }

    fun restage(draft: WorkshopDraft, result: File, map: List<Int?>, page: Int): Int {
        val oldPages = draft.staged?.pages
        val newPages = draft.state.leaves
        if (oldPages == null) {
            stage(result, map)
            return map.indexOf(page).takeIf { it >= 0 }?.plus(1) ?: 1
        }
        val pendingBookmarks = stagedBookmarks.mapNotNull { oldPages.getOrNull(it - 1)?.key }
        val oldPositions = oldPages.mapIndexed { i, leaf -> leaf.key to previous[i] }.toMap()
        val base = requireNotNull(workshopBase)
        val originalCount = oldPages.firstOrNull { it.source.file == draft.current }?.source?.count
            ?: newPages.firstOrNull { it.source.file == draft.current }?.source?.count ?: 0
        val originalPages = (1..originalCount).map { oldPositions[draft.current to it] }
        val origin = oldPages.getOrNull(page - 1)?.key
        check(result.isFile && result.canonicalFile.toPath().startsWith(ctx.cacheDir.canonicalFile.toPath()))
        index = base
        previous = originalPages
        stage(result, map)
        stagedBookmarks = newPages.mapIndexedNotNull { i, leaf -> (i + 1).takeIf { leaf.key in pendingBookmarks } }.toSet()
        return newPages.indexOfFirst { it.key == origin }.takeIf { it >= 0 }?.plus(1) ?: 1
    }

    fun stage(result: File, map: List<Int?>) {
        checkIdle()
        check(!source.encrypted)
        require(map.isNotEmpty() && map.all { it == null || it in 1..pages })
        require(result.isFile && result.canonicalFile.toPath().startsWith(ctx.cacheDir.canonicalFile.toPath())) { "暂存文件必须来自缓存目录" }
        val destination = mutableMapOf<Int, Int>()
        map.forEachIndexed { i, old -> if (old != null) destination.putIfAbsent(old, i + 1) }
        index = editedRows().values.mapNotNull { row -> destination[row.page]?.let { row.copy(page = it) } }.associateBy { it.id }
        owned.add(result)
        stagedBookmarks = stagedBookmarks.mapNotNullTo(mutableSetOf()) { destination[it] }
        previous = map.map { i -> i?.let { previous[it - 1] } }
        preview = result
        native = emptyList()
        pending.clear(); newRows.clear()
    }

    suspend fun save(position: Int? = null) {
        check(!source.readOnlyOriginal)
        checkIdle()
        saving = true
        try { commit(position) } finally { saving = false }
    }

    private suspend fun commit(position: Int?) {
        var rows = editedRows().values.toList()
        if (source.encrypted) {
            check(preview == null)
            versions.saveEncrypted(source, WorkspaceAnnotations(committed, rows))
        } else {
            val prepared = materialize()
            // A workshop may drop, move, rotate or duplicate pages and may discard annotations.
            // Bind retained index entries to their actual embedded identity and resulting geometry.
            val actual = withContext(Dispatchers.IO) { PdfAnnotations.read(ctx, prepared) }.associateBy { it.id }
            rows = rows.mapNotNull { row -> actual[row.id]?.takeIf { it.kind == row.kind }?.let { mark ->
                val mapped = if (preview == null) row else row.copy(page = mark.page, rects = mark.boxes())
                mapped.copy(body = mark.body, parentId = mark.parentId)
            } }
            val edit = WorkspaceAnnotations(committed, rows)
            val expected = saved.revision; val count = pages; val map = previous
            val next = withContext(Dispatchers.IO) {
                val temp = versions.stage(source)
                try { prepared.copyTo(temp, overwrite = true); versions.publish(source, expected, temp, count, emptyList(), map, edit, position, stagedBookmarks) }
                finally { temp.delete() }
            }
            // Preserve the visibility filtering of reviewPaper while the new reader opens.
            val shown = visible().mapTo(hashSetOf()) { it.id }
            native = actual.values.filter { it.id in shown }
            workshop?.temps?.close(); workshop = null; workshopBase = null
            saved = next; stagedBookmarks = emptySet(); preview = null; previous = (1..count).toList()
        }
        committed = LocalAnnotations(rows.sortedWith(compareBy({ it.page }, { it.createdAt }, { it.id })), emptyList())
        index = rows.associateBy { it.id }
        pending.clear(); newRows.clear()
    }

    override fun close() { workshop?.temps?.close(); owned.forEach { it.delete() }; owned.clear() }

    companion object {
        suspend fun open(context: Context, book: Book): PdfWorkspace {
            val ctx = context.applicationContext
            val versions = WorkingPdfStore(ctx)
            val (current, local) = withContext(Dispatchers.IO) {
                if (book.readOnlyOriginal) versions.current(book) to LocalAnnotations(emptyList(),emptyList())
                else versions.openWorkspace(book)
            }
            return PdfWorkspace(ctx, book, versions, current, local)
        }
    }
}

private fun NativeMark.boxes() = rects.map { RectF(it.left, it.top, it.right, it.bottom) }
private fun TextAnnotation.asMark() = NativeMark(id, page, kind, rects.map { ContentRect(it.left,it.top,it.right,it.bottom) }, body,
    color ?: InkColors.overlay(null, kind == "discussion"), author = author, createdAt = createdAt.takeUnless { it == 0L },
    parentId = parentId, quote = quote.takeIf { it.isNotEmpty() })

private fun LocalAnnotations.rows(): Map<String, TextAnnotation> = buildMap {
    for (row in indexed) put(row.id, row)
    for (mark in legacy) {
        val note = mark.rects.isEmpty()
        put(mark.id, TextAnnotation(mark.id, mark.page, 0, 0, "", mark.rects.ifEmpty { listOf(RectF(.04f,.04f,.08f,.08f)) },
            mark.body, 0, 0, InkColors.common.first().second, if (note) "note" else "highlight"))
    }
}

private fun project(physical: List<NativeMark>, rows: Map<String, TextAnnotation>, overlay: Boolean): MutableMap<String, NativeMark> {
    val result = physical.associateByTo(linkedMapOf()) { it.id }
    for (row in rows.values) {
        val embedded = result[row.id]
        if (overlay) {
            val local = row.asMark()
            result[row.id] = if (embedded?.kind == local.kind) local.copy(
                locked = embedded.locked, author = local.author ?: embedded.author, createdAt = local.createdAt ?: embedded.createdAt,
                quote = local.quote ?: embedded.quote) else local
        } else if (embedded != null && embedded.kind == row.kind && embedded.page == row.page) {
            // Older saved revisions carried their selection quote/time only in SQLite. The PDF
            // is authoritative for geometry/body/color and for whether an annotation still exists.
            result[row.id] = embedded.copy(quote = embedded.quote ?: row.quote.takeIf(String::isNotEmpty),
                createdAt = embedded.createdAt ?: row.createdAt.takeUnless { it == 0L }, author = embedded.author ?: row.author)
        }
    }
    return result
}
