package cn.yuegou.storage

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.graphics.RectF
import android.system.Os
import android.system.OsConstants
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.io.RandomAccessBufferedFileInputStream
import com.tom_roush.pdfbox.io.ScratchFile
import com.tom_roush.pdfbox.pdfparser.PDFParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption

/** Revision zero is the imported source. Saved revisions keep their own immutable file. */
data class WorkingPdf(val file: File, val revision: Long, val pages: Int, val digest: String = "")

/** Empty rects with a body denotes a whole-page note without a fabricated text anchor. */
data class LegacyMark(val id: String, val page: Int, val rects: List<RectF>, val body: String?)

data class LocalAnnotations(val indexed: List<TextAnnotation>, val legacy: List<LegacyMark>)

/** A complete edit of the annotation index, with rows in destination-page coordinates. */
data class WorkspaceAnnotations(val before: LocalAnnotations, val after: List<TextAnnotation>)

class WorkingPdfStore(context: Context) {
    private val app = context.applicationContext
    private val catalog = LibraryCatalog.get(app)
    private val library = Library(app)

    // Readers and output jobs can retain a File after the catalog has moved on. In this
    // single-process app, conservatively retain every revision issued during this process.
    private companion object {
        val pinned = mutableSetOf<File>()
        val generatedName = Regex("saved-[0-9]+[.]pdf")
    }

    private data class State(val revision: Long, val pages: Int, val asset: String?, val position: Int,
                             val encrypted: Boolean, val digest: String, val length: Long, val modified: Long)

    private fun state(db: SQLiteDatabase, id: String): State = db.rawQuery(
        "SELECT revision,pages,working_asset,position,encrypted,digest,local_length,local_modified FROM books WHERE id=?", arrayOf(id)
    ).use { c ->
        if (!c.moveToFirst()) throw IOException("书架中找不到此文档")
        State(c.getLong(0), c.getInt(1), c.getString(2), c.getInt(3), c.getInt(4) != 0,
            c.getString(5) ?: if (c.getLong(0) == 0L) id else "",
            if (c.isNull(6)) -1L else c.getLong(6), if (c.isNull(7)) -1L else c.getLong(7))
    }

    private fun directory(id: String): File {
        require(Regex("[a-f0-9]{64}").matches(id)) { "无效的文档编号" }
        val directory = File(app.filesDir.canonicalFile, "working/$id")
        check(directory == directory.canonicalFile) { "工作目录无效" }
        return directory
    }

    fun current(book: Book): WorkingPdf = synchronized(LibraryCatalog.lock) {
        if (book.readOnlyOriginal) return@synchronized WorkingPdf(library.file(book.id), 0, book.pages, book.id)
        resolve(book, state(catalog.readableDatabase, book.id))
    }

    /** Resolve the path and the validation stamp from the same revision, also at render time. */
    internal fun checked(book: Book): Pair<WorkingPdf, Boolean> = synchronized(LibraryCatalog.lock) {
        val s = state(catalog.readableDatabase, book.id)
        val current = resolve(book, s)
        current to (s.revision == book.revision && s.digest == book.digest && s.encrypted == book.encrypted &&
            s.pages == book.pages && current.file.length() == s.length && current.file.lastModified() == s.modified)
    }

    private fun resolve(book: Book, s: State): WorkingPdf {
        val file = if (s.revision == 0L) library.file(book.id) else {
            val dir = directory(book.id)
            val asset = File(dir, s.asset ?: throw IOException("工作副本路径缺失"))
            if (asset.canonicalFile.parentFile != dir || !asset.name.startsWith("saved-") || asset.name != s.asset)
                throw IOException("工作副本路径无效")
            asset
        }
        if (!Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) throw IOException("本地副本不存在，请重新导入")
        if (s.revision > 0L) pinned.add(file)
        return WorkingPdf(file, s.revision, s.pages, s.digest)
    }

    /** Only after a validated reopen and under the same lock as publication. If the
     * current revision is missing or corrupt, retain even unpinned versions for recovery. */
    internal fun reclaimAfterValidation(current: WorkingPdf) {
        check(Thread.holdsLock(LibraryCatalog.lock))
        if (current.revision <= 0 || current.file !in pinned) return
        current.file.parentFile?.listFiles()?.forEach { file ->
            if (file !in pinned && generatedName.matches(file.name) &&
                Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                file.delete() // A failed removal is harmless; the next reopen retries it.
            }
        }
    }

    fun stage(book: Book): File = synchronized(LibraryCatalog.lock) {
        check(!book.readOnlyOriginal) { "已保存的修订不可用，原件只能阅读" }
        check(!state(catalog.readableDatabase, book.id).encrypted) { "加密 PDF 不支持保存解密工作副本" }
        val dir = directory(book.id)
        Files.createDirectories(dir.toPath())
        File.createTempFile("stage-", ".tmp", dir)
    }

    /** Called before generating the first saved PDF. Anchored annotations are available separately
     * from AnnotationStore. IDs are stable across aborted saves and each highlight keeps its quads. */
    fun legacyMarks(book: Book): List<LegacyMark> = synchronized(LibraryCatalog.lock) {
        val db = catalog.readableDatabase
        db.transaction { legacy(db, book, state(db, book.id).revision) }
    }

    private fun legacy(db: SQLiteDatabase, book: Book, revision: Long): List<LegacyMark> {
        if (revision != 0L) return emptyList()
        val args = arrayOf(book.id)
        return buildList {
            db.rawQuery("SELECT page,body FROM page_notes WHERE book_id=? ORDER BY page", args).use { c ->
                while (c.moveToNext()) {
                    val page = c.getInt(0)
                    add(LegacyMark("legacy-note-${book.id}-$page", page, emptyList(), c.getString(1)))
                }
            }
            db.rawQuery("SELECT page,mark,l,t,r,b FROM highlights WHERE book_id=? ORDER BY page,mark,seq", args).use { c ->
                var group: LegacyMark? = null
                var rects = mutableListOf<RectF>()
                while (c.moveToNext()) {
                    val page = c.getInt(0)
                    val id = "legacy-highlight-${c.getString(1)}"
                    if (group?.id != id || group.page != page) {
                        rects = mutableListOf()
                        group = LegacyMark(id, page, rects, null)
                        add(group)
                    }
                    rects.add(RectF(c.getFloat(2), c.getFloat(3), c.getFloat(4), c.getFloat(5)))
                }
            }
        }
    }

    /** Pin the immutable file and its local overlays to the same SQLite snapshot. */
    fun openWorkspace(book: Book): Pair<WorkingPdf, LocalAnnotations> = synchronized(LibraryCatalog.lock) {
        check(!book.readOnlyOriginal) { "已保存的修订不可用，原件只能阅读" }
        val db = catalog.readableDatabase
        db.transaction {
            val pdf = current(book)
            pdf to local(db, book, pdf.revision)
        }
    }

    private fun local(db: SQLiteDatabase, book: Book, revision: Long = state(db, book.id).revision) = LocalAnnotations(
        AnnotationStore(app).allRows(db, book.id) {}, legacy(db, book, revision))

    private fun replaceRows(db: SQLiteDatabase, book: Book, pages: Int, before: List<TextAnnotation>,
                            after: List<TextAnnotation>, checkActive: () -> Unit) {
        val old = before.associateBy { it.id }
        val new = after.associateBy { it.id }
        require(new.size == after.size) { "批注编号冲突" }
        val diff = (old.keys + new.keys).mapNotNull { id ->
            if (old[id] == new[id]) null else AnnotationChange(old[id], new[id])
        }
        AnnotationStore(app).applyChanges(db, book.id, pages, diff, checkActive)
    }

    /** Local-only commit. Including unchanged rows in the baseline detects a concurrently added
     * child before deleting its root, and also protects imported legacy page notes and quads. */
    suspend fun saveEncrypted(book: Book, edit: WorkspaceAnnotations) = withContext(Dispatchers.IO) {
        synchronized(LibraryCatalog.lock) {
            val db = catalog.writableDatabase
            db.transaction {
                val state = state(db, book.id)
                check(state.encrypted && state.revision == 0L)
                check(local(db, book) == edit.before) { "批注已被其他操作更改，请重新打开" }
                replaceRows(db, book, state.pages, edit.before.indexed, edit.after) { ensureActive() }
                db.delete("highlights", "book_id=?", arrayOf(book.id))
                db.delete("page_notes", "book_id=?", arrayOf(book.id))
                ensureActive()
            }
        }
    }

    /** changes address pages in expected's coordinate system. pageMap[newPage-1] is the 1-based
     * old ordinal or null for another source. The supplied stage is consumed after any attempt. */
    suspend fun publish(book: Book, expected: Long, staged: File, pages: Int, changes: List<AnnotationChange>, pageMap: List<Int?>,
                        workspace: WorkspaceAnnotations? = null, position: Int? = null,
                        addedBookmarks: Set<Int> = emptySet(), rotations: List<Int> = emptyList()): WorkingPdf = withContext(Dispatchers.IO) {
        check(!book.readOnlyOriginal) { "已保存的修订不可用，原件只能阅读" }
        val dir = directory(book.id)
        require(staged.parentFile?.canonicalFile == dir && staged.name.startsWith("stage-") && staged.name.endsWith(".tmp") &&
            Files.isRegularFile(staged.toPath(), LinkOption.NOFOLLOW_LINKS)) { "不是此文档的暂存文件" }
        var candidate: File? = null
        var committed = false
        try {
            val baseline = state(catalog.readableDatabase, book.id)
            check(!baseline.encrypted) { "加密 PDF 不支持保存解密工作副本" }
            check(baseline.revision == expected) { "工作版本已更改，请重新打开" }
            val mapping = RevisionPageMap(baseline.pages, pages, pageMap.toList())
            val turns = rotations.toList()
            require(turns.isEmpty() || turns.size == pages && turns.all { it % 90 == 0 }) { "页面旋转无效" }
            val batch = changes.map { it.snapshot() }
            // Copy before validation: a caller keeping a writable stage descriptor cannot mutate
            // a validated revision. No published filename (including an older revision) is reused.
            val asset = synchronized(LibraryCatalog.lock) {
                File.createTempFile("saved-", ".pdf", dir).also { pinned.add(it) }
            }
            candidate = asset
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            staged.inputStream().use { input -> asset.outputStream().use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    ensureActive()
                    val n = input.read(buffer)
                    if (n < 0) break
                    output.write(buffer, 0, n)
                    digest.update(buffer, 0, n)
                }
                output.fd.sync()
            } }
            val hash = digest.hex()
            validateGenerated(asset, pages) { ensureActive() }
            synchronized(LibraryCatalog.lock) {
                check(asset.isFile) { "工作副本已移除" }
                syncDirectory(dir)
                val db = catalog.writableDatabase
                val next = Math.addExact(expected, 1L)
                db.transaction {
                    val s = state(db, book.id)
                    check(s.revision == expected && !s.encrypted) { "工作版本已更改，请重新打开" }
                    if (workspace != null) {
                        require(batch.isEmpty())
                        check(local(db, book) == workspace.before) { "批注已被其他操作更改，请重新打开" }
                        replaceRows(db, book, pages, workspace.before.indexed, workspace.after) { ensureActive() }
                    } else {
                        AnnotationStore(app).applyChanges(db, book.id, s.pages, batch) { ensureActive() }
                    }
                    if (!mapping.identity) remapRows(db, book.id, mapping, workspace == null) { ensureActive() }
                    db.execSQL("""UPDATE personal_notes SET revision=?,version=version+1
                        WHERE book_id=? AND revision=?""", arrayOf<Any>(next,book.id,expected))
                    require(position == null || position in 1..pages)
                    for (page in addedBookmarks) {
                        require(page in 1..pages)
                        db.execSQL("INSERT OR IGNORE INTO bookmarks(book_id,page) VALUES(?,?)", arrayOf<Any>(book.id,page))
                    }
                    if (expected == 0L) {
                        db.delete("highlights", "book_id=?", arrayOf(book.id))
                        db.delete("page_notes", "book_id=?", arrayOf(book.id))
                    }
                    val target = position ?: mapping.progress(s.position)
                    val anchor = db.positionFor(book.copy(revision = expected))
                    db.delete("pdf_positions", "book_id=?", arrayOf(book.id))
                    db.execSQL("""UPDATE books SET revision=?,working_asset=?,pages=?,position=?,
                        digest=?,local_length=?,local_modified=? WHERE id=?""",
                        arrayOf(next, asset.name, pages, target, hash, asset.length(), asset.lastModified(), book.id))
                    if (anchor != null && mapping.previous[target - 1] == s.position) {
                        db.savePosition(book.copy(revision = next, pages = pages),
                            anchor.copy(page = target).rotated(turns.getOrNull(target - 1) ?: 0))
                    }
                    ensureActive()
                }
                committed = true
                WorkingPdf(asset, next, pages, hash)
            }
        } finally {
            if (!committed) candidate?.let {
                synchronized(LibraryCatalog.lock) { pinned.remove(it); it.delete() }
            }
            staged.delete()
        }
    }

    private fun remapRows(db: SQLiteDatabase, id: String, mapping: RevisionPageMap, remapAnnotations: Boolean, checkActive: () -> Unit) {
        // The transaction pins one SQLite connection. A mapping table avoids large parameter lists
        // and makes swaps and deletions simultaneous even for books with thousands of pages.
        db.execSQL("CREATE TEMP TABLE work_pages(dest INTEGER PRIMARY KEY, src INTEGER NOT NULL)")
        db.execSQL("CREATE INDEX temp.work_pages_src ON work_pages(src)")
        db.compileStatement("INSERT INTO work_pages(dest,src) VALUES(?,?)").use { st ->
            mapping.previous.forEachIndexed { index, src ->
                if (src != null) {
                    st.bindLong(1, index + 1L)
                    st.bindLong(2, src.toLong())
                    st.executeInsert()
                }
                checkActive()
            }
        }
        val args = arrayOf(id)
        // IDs are unique within a book. Keep the editing anchor on the first surviving copy of
        // a duplicated page. The other copies' embedded annotations remain part of their PDF.
        if (remapAnnotations) {
            db.execSQL("DELETE FROM annotations WHERE book_id=? AND page NOT IN (SELECT src FROM work_pages)", args)
            db.execSQL("UPDATE annotations SET page=(SELECT MIN(dest) FROM work_pages WHERE src=annotations.page) WHERE book_id=?", args)
        }
        // A deleted page has no destination. Keep the note but never attach it to a neighbor.
        db.execSQL("""UPDATE personal_notes SET page=(SELECT MIN(dest) FROM work_pages WHERE src=personal_notes.page)
            WHERE book_id=? AND revision=(SELECT revision FROM books WHERE id=?)""", arrayOf(id,id))
        val marked = db.rawQuery("SELECT dest FROM work_pages JOIN bookmarks ON page=src AND book_id=? ORDER BY dest", args).use { c ->
            buildList { while (c.moveToNext()) add(c.getInt(0)) }
        }
        db.delete("bookmarks", "book_id=?", args)
        for (page in marked) db.execSQL("INSERT INTO bookmarks(book_id,page) VALUES(?,?)", arrayOf<Any>(id,page))
        db.execSQL("DROP TABLE work_pages")
    }

    private fun validateGenerated(file: File, expectedPages: Int, checkActive: () -> Unit) {
        PDFBoxResourceLoader.init(app)
        RandomAccessBufferedFileInputStream(file).use { input ->
            val parser = PDFParser(input, ScratchFile(MemoryUsageSetting.setupMixed(8L * 1024 * 1024).setTempDir(app.cacheDir)))
            parser.isLenient = false // Don't repair a truncated xref, trailer or page tree.
            parser.parse()
            parser.pdDocument.use { doc ->
                require(!doc.isEncrypted && doc.numberOfPages == expectedPages) { "生成的 PDF 页数或加密状态不匹配" }
                val buffer = ByteArray(65536)
                var visited = 0
                for (page in doc.pages) {
                    checkActive()
                    val box = page.cropBox
                    require(box.width.isFinite() && box.height.isFinite() && box.width > 0 && box.height > 0) { "生成的 PDF 页面尺寸无效" }
                    // Strict parse has resolved objects. Force decoding of the contents of every
                    // page as well, including later pages not displayed in the editor.
                    page.contents.use { content -> while (content.read(buffer) != -1) checkActive() }
                    ++visited
                }
                require(visited == expectedPages) { "生成的 PDF 页面树不完整" }
            }
        }
    }

    private fun syncDirectory(dir: File) {
        val fd = Os.open(dir.path, OsConstants.O_RDONLY, 0)
        try { Os.fsync(fd) } finally { Os.close(fd) }
    }

    /** Called after the catalog delete commits, while holding the book lifecycle lock. */
    internal fun removeAssets(id: String) {
        val dir = directory(id)
        if (!dir.exists()) return
        // Working directories are flat. Never traverse or delete the target of a symlink.
        Files.newDirectoryStream(dir.toPath()).use { entries -> entries.forEach { Files.deleteIfExists(it) } }
        Files.deleteIfExists(dir.toPath())
        pinned.removeAll { it.parentFile == dir }
    }
}

internal class RevisionPageMap(oldPages: Int, pages: Int, val previous: List<Int?>) {
    init {
        require(pages > 0 && previous.size == pages && previous.all { it == null || it in 1..oldPages }) { "工作页映射无效" }
    }
    val identity = pages == oldPages && previous.indices.all { previous[it] == it + 1 }

    /** First surviving instance. If the old page was removed, retain the nearest old neighbor,
     * preferring the following page on a tie. An entirely replaced document starts on page one. */
    fun progress(old: Int): Int {
        var best = 0
        var distance = Long.MAX_VALUE
        for ((index, source) in previous.withIndex()) {
            if (source == null) continue
            val delta = kotlin.math.abs(source.toLong() - old)
            if (delta < distance || (delta == distance && source > old && previous[best]!! < old)) {
                best = index
                distance = delta
            }
        }
        return best + 1
    }
}
