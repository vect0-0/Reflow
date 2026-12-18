package cn.yuegou.storage

import android.content.ContentValues
import android.content.Context
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.OsConstants
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible

/** 页码从 1 开始，与书架显示和阅读器跳页保持一致。 */
data class BookSource(val id: String, val name: String, val modifiedAt: Long?)

enum class BookFormat { PDF, MARKDOWN, TXT, LINK, WEB }

data class Topic(val id: String, val name: String)

class LinkConflictException(val existing: Book) : IOException("该文件已在书架中，合并将保留文档进度、笔记和双方分类")

data class Book(val id: String, val name: String, val page: Int, val pages: Int, val encrypted: Boolean = false,
    val opened: Long = 0, val openedAt: Long? = null, val modifiedAt: Long? = null, val sources: List<BookSource> = emptyList(),
    val readOnlyOriginal: Boolean = false, val revision: Long = 0,
    val itemId: String = id, val format: BookFormat = BookFormat.PDF, val url: String? = null,
    val topicIds: Set<String> = emptySet(), val encoding: String = "UTF-8",
    val offset: Int = 0, val added: Long = 0, val missing: List<String> = emptyList(),
    val digest: String = id) {
    val lastOpened: Long get() = opened
}

internal const val ITEM_BY_ID = "(i.book_id=?1 OR (i.item_id=?1 AND i.book_id IS NULL))"

interface OpenProbe {
    fun start(stage: String): Long
    fun end(stage: String, start: Long)
    fun count(name: String)
    /** Aggregate counters or durations (nanoseconds), never document data. */
    fun total(name: String, value: Long) {}
}

class Library(context: Context, private val probe: OpenProbe? = null) {
    private inline fun <T> measured(name: String, block: () -> T): T {
        val sink = probe ?: return block()
        val start = sink.start(name)
        try { return block() } finally { sink.end(name, start) }
    }
    private val app = context.applicationContext
    private val resolver = app.contentResolver
    private val directory = File(app.filesDir, "library")
    private val db = LibraryCatalog.get(app)

    fun file(id: String): File {
        require(idPattern.matches(id)) { "无效的文档编号" }
        val text = File(directory, "$id.txt")
        if (text.isFile) return text
        val pdf = File(directory, "$id.pdf")
        if (pdf.isFile) return pdf
        return db.readableDatabase.rawQuery("SELECT folder FROM snapshots WHERE book_id=?", arrayOf(id)).use { c ->
            if (c.moveToFirst()) snapshotBody(app, id, c.getString(0)) else pdf
        }
    }

    fun file(book: Book): File = synchronized(catalogLock) {
        require(idPattern.matches(book.id)) { "无效的文档编号" }
        if (book.format != BookFormat.WEB) return@synchronized file(book.id)
        db.readableDatabase.rawQuery("""SELECT s.folder FROM snapshots s JOIN books b ON s.book_id=b.id
            WHERE b.id=? AND b.revision=?""", arrayOf(book.id, book.revision.toString())).use { c ->
            check(c.moveToFirst()) { "快照已更新或移除，请重新打开" }
            snapshotBody(app, book.id, c.getString(0))
        }
    }

    fun list(): List<Book> = synchronized(catalogLock) {
        reclaimSnapshots()
        val pending = db.readableDatabase.rawQuery(
            "SELECT book_id FROM pending_cleanup WHERE NOT EXISTS (SELECT 1 FROM books WHERE id=book_id)", null
        ).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
        pending.forEach { cleanup(it) }
        books(null)
    }

    private fun reclaimSnapshots() {
        if (snapshotsChecked) return
        db.writableDatabase.reclaimReplacedSnapshots(app)
        snapshotsChecked = true
    }

    fun find(id: String): Book? = synchronized(catalogLock) { books(id).singleOrNull() }

    private fun books(id: String?): List<Book> {
        val sources = mutableMapOf<String, MutableList<BookSource>>()
        val sql = db.readableDatabase
        val args = id?.let { arrayOf(it) }
        sql.query("book_sources", arrayOf("book_id","id","name","modified"), id?.let { "book_id=?" },args,null,null,"id").use { c ->
            while (c.moveToNext()) sources.getOrPut(c.getString(0)) { mutableListOf() }.add(BookSource(c.getString(1),c.getString(2),if(c.isNull(3)) null else c.getLong(3)))
        }
        val topics = mutableMapOf<String, MutableSet<String>>()
        sql.rawQuery("""SELECT i.item_id,t.topic_id FROM items i JOIN item_topics t ON i.item_id=t.item_id""" +
            if (id == null) "" else " WHERE $ITEM_BY_ID", args).use { c ->
            while (c.moveToNext()) topics.getOrPut(c.getString(0)) { mutableSetOf() }.add(c.getString(1))
        }
        val filter = if (id == null) "" else "WHERE $ITEM_BY_ID"
        return sql.rawQuery("""SELECT COALESCE(i.book_id,i.item_id),i.title,b.pages,b.encrypted,b.opened,
            b.opened_at,b.position,b.revision,i.item_id,i.url,i.added,b.format,b.encoding,b.text_offset,b.digest,s.missing
            FROM items i LEFT JOIN books b ON b.id=i.book_id LEFT JOIN snapshots s ON s.book_id=b.id $filter
            ORDER BY COALESCE(b.opened,0) DESC,i.added DESC,i.item_id""",args).use { c -> buildList {
            while(c.moveToNext()) {
                val key = c.getString(0); val pages = c.getInt(2).coerceAtLeast(1); val links = sources[key].orEmpty()
                val itemId = c.getString(8)
                add(Book(key,c.getString(1),c.getInt(6).coerceIn(1,pages),pages,c.getInt(3)!=0,c.getLong(4),
                    if(c.isNull(5)) null else c.getLong(5),links.mapNotNull { it.modifiedAt }.maxOrNull(),links,
                    revision = c.getLong(7), itemId = itemId, url = c.getString(9), added = c.getLong(10),
                    format = if (c.isNull(11)) BookFormat.LINK else BookFormat.valueOf(c.getString(11)),
                    encoding = c.getString(12) ?: "UTF-8", offset = c.getInt(13), topicIds = topics[itemId].orEmpty(),
                    digest = c.getString(14) ?: key, missing = c.getString(15)?.let(::missingItems).orEmpty()))
            }
        } }
    }

    fun setFavorite(id: String, favorite: Boolean) = synchronized(catalogLock) {
        val sql = db.writableDatabase
        if (favorite) sql.execSQL("""INSERT OR REPLACE INTO item_flags(id,hidden,favorite)
            SELECT COALESCE(book_id,item_id),0,1 FROM items WHERE COALESCE(book_id,item_id)=?""", arrayOf(id))
        else sql.delete("item_flags", "id=?", arrayOf(id))
        Unit
    }

    fun favoriteIds(): Set<String> =
        db.readableDatabase.rawQuery("SELECT id FROM item_flags WHERE favorite=1", null).use { c ->
            buildSet { while (c.moveToNext()) add(c.getString(0)) }
        }

    fun topics(): List<Topic> = db.readableDatabase.rawQuery("SELECT id,name FROM topics ORDER BY rowid",null).use { c ->
        buildList { while (c.moveToNext()) add(Topic(c.getString(0), c.getString(1))) }
    }

    fun notes(bookId: String? = null): List<PersonalNote> = db.readableDatabase.notesFor(bookId)

    fun saveNote(note: PersonalNote): PersonalNote = synchronized(catalogLock) {
        db.writableDatabase.commitNote(note)
    }

    fun deleteNote(note: PersonalNote) = synchronized(catalogLock) {
        db.writableDatabase.removeNote(note)
    }

    /** Topic names are UNIQUE COLLATE NOCASE; look them up the same way before inserting. */
    private fun findTopic(name: String, exceptId: String? = null): Topic? {
        val sql = "SELECT id,name FROM topics WHERE name = ? COLLATE NOCASE" +
            (if (exceptId != null) " AND id <> ?" else "") + " LIMIT 1"
        val args = if (exceptId != null) arrayOf(name, exceptId) else arrayOf(name)
        return db.readableDatabase.rawQuery(sql, args).use { c ->
            if (c.moveToFirst()) Topic(c.getString(0), c.getString(1)) else null
        }
    }

    fun addTopic(name: String): Topic = synchronized(catalogLock) {
        val title = validTitle(name)
        findTopic(title)?.let { return@synchronized it }
        val topic = Topic(UUID.randomUUID().toString(), title)
        db.writableDatabase.execSQL("INSERT INTO topics(id,name) VALUES(?,?)",arrayOf(topic.id,topic.name))
        topic
    }

    fun deleteTopic(id: String) = synchronized(catalogLock) {
        db.writableDatabase.delete("topics","id=?",arrayOf(id))
        Unit
    }

    fun renameTopic(id: String, name: String) = synchronized(catalogLock) {
        val title = validTitle(name)
        require(findTopic(title, id) == null) { "已有同名分类：$title" }
        check(db.writableDatabase.update("topics",ContentValues().apply { put("name",title) },
            "id=?",arrayOf(id)) == 1) { "分类不存在" }
    }

    fun rename(itemId: String, name: String) = synchronized(catalogLock) {
        check(db.writableDatabase.update("items", ContentValues().apply { put("title",validTitle(name)) },
            "item_id=?", arrayOf(itemId)) == 1) { "资料不存在" }
    }

    private fun validTitle(value: String) = value.trim().also {
        require(it.isNotBlank() && it.length <= 1024) { "名称不能为空或超过 1024 个字符" }
    }

    fun setTopics(itemId: String, topicIds: Set<String>) = synchronized(catalogLock) {
        val sql = db.writableDatabase
        sql.transaction {
            sql.delete("item_topics", "item_id=?", arrayOf(itemId))
            sql.changeTopics(setOf(itemId), topicIds)
        }
    }

    fun addToTopics(itemIds: Set<String>, topicIds: Set<String>, remove: Boolean = false) = synchronized(catalogLock) {
        val sql = db.writableDatabase
        sql.transaction { sql.changeTopics(itemIds, topicIds, remove) }
    }

    private fun android.database.sqlite.SQLiteDatabase.changeTopics(
        itemIds: Set<String>, topicIds: Set<String>, remove: Boolean = false
    ) {
        for (item in itemIds) for (topic in topicIds) {
            val args = arrayOf(item, topic)
            if (remove) delete("item_topics", "item_id=? AND topic_id=?", args)
            else execSQL("INSERT OR IGNORE INTO item_topics(item_id,topic_id) VALUES(?,?)",args)
        }
    }

    fun addLink(url: String, title: String = url, topicIds: Set<String> = emptySet()): Book = synchronized(catalogLock) {
        val address = url.trim()
        val parsed = runCatching { java.net.URI(address) }.getOrNull()
        require(parsed != null && (parsed.scheme.equals("http",true) || parsed.scheme.equals("https",true)) &&
            !parsed.host.isNullOrEmpty() && parsed.rawUserInfo == null && parsed.port <= 65535 &&
            address.length <= 16384) { "请使用不含用户名和密码的 HTTP(S) 网址" }
        val sql = db.writableDatabase
        sql.transaction {
            val existing = sql.rawQuery("SELECT item_id,COALESCE(book_id,item_id) FROM items WHERE url=?",arrayOf(address))
                .use { c -> if (c.moveToFirst()) c.getString(0) to c.getString(1) else null }
            val item = existing?.first ?: UUID.randomUUID().toString()
            if (existing == null) {
                val label = if (title.trim() == address || title.isBlank()) parsed.host else validTitle(title)
                sql.execSQL("INSERT INTO items(item_id,title,url,added) VALUES(?,?,?,?)",
                    arrayOf<Any>(item,label,address,System.currentTimeMillis()))
            }
            sql.changeTopics(setOf(item),topicIds)
            books(existing?.second ?: item).single()
        }
    }

    /** 仅接收已主动下载的本地文件。原链接、分类、收藏和正在阅读的旧版在提交前不变。 */
    fun publishSnapshot(link: Book, staged: File, missing: List<String>): Book {
        require(link.url != null && (link.format == BookFormat.LINK || link.format == BookFormat.WEB))
        val candidate = SnapshotCandidate(app, link, staged)
        val missingJson = org.json.JSONArray(missing.distinct()).toString()
        require(missingJson.length < 128 * 1024) { "缺失资源清单过长" }
        var committed = false
        try {
            candidate.prepare(staged)
            TextIndex.open(candidate.body, "UTF-8", app.cacheDir, candidate.digest, true).use { index ->
                if ((1..index.size).none { index[it].text.isNotBlank() }) throw IOException("未找到可读正文")
                repeat(4) {
                checkInterrupted()
                val plan = if (link.format == BookFormat.WEB && (link.digest != candidate.digest || link.pages != index.size)) {
                    val anchors = synchronized(catalogLock) {
                        val old = find(link.id)
                        check(old != null && old.revision == link.revision && old.digest == link.digest) { "资料已更新，请重试" }
                        db.readableDatabase.anchors(old)
                    }
                    textIndex(link).use { before -> anchors.plan(before, index) }
                } else null
                synchronized(catalogLock) {
                    val sql = db.writableDatabase
                    reclaimSnapshots()
                    val current = books(link.id).singleOrNull()
                    check(current != null && current.itemId == link.itemId && current.url == link.url &&
                        current.revision == link.revision && current.format == link.format) { "链接已移除或更新，请重试" }
                    val result = sql.transaction {
                        if (plan != null && plan.source != sql.anchors(current)) return@transaction null
                        val id = candidate.id
                        if (link.format == BookFormat.LINK) {
                            save(id, current.name, index.size, false, BookFormat.WEB, index.encoding)
                            sql.execSQL("UPDATE items SET book_id=? WHERE item_id=?", arrayOf(id, current.itemId))
                            sql.transferFavorite(current.itemId, id)
                            sql.delete("item_flags", "id=?", arrayOf(current.itemId))
                        } else {
                            val next = Math.addExact(current.revision, 1L)
                            val (page, offset) = if (current.digest == candidate.digest && current.pages == index.size) {
                                sql.execSQL("UPDATE personal_notes SET revision=?,version=version+1 WHERE book_id=?",
                                    arrayOf(next, id))
                                current.page to current.offset
                            } else sql.remapText(current, requireNotNull(plan), next)
                            sql.execSQL("""UPDATE books SET revision=?,pages=?,position=?,text_offset=? WHERE id=?""",
                                arrayOf(next, index.size, page, offset, id))
                        }
                        sql.recordValidation(id, candidate.digest, candidate.body)
                        sql.execSQL("""INSERT INTO retired_snapshots(book_id,folder)
                            SELECT book_id,folder FROM snapshots WHERE book_id=?""", arrayOf(id))
                        sql.execSQL("INSERT OR REPLACE INTO snapshots(book_id,folder,missing) VALUES(?,?,?)",
                            arrayOf(id, candidate.folder, missingJson))
                        val published = books(id).single()
                        checkInterrupted()
                        published
                    }
                    if (result == null) return@repeat
                    committed = true
                    return result
                }
                }
                throw IOException("阅读位置或标记仍在变化，已保留旧快照，请重试")
            }
        } finally {
            if (!committed) candidate.discard()
        }
    }

    suspend fun importPdf(uri: Uri, password: CharArray? = null): Book =
        collect(uri, password, pdfOnly = true)

    suspend fun collect(uri: Uri, password: CharArray? = null, linkItemId: String? = null,
                        merge: Boolean = false, encoding: String? = null, topicIds: Set<String> = emptySet(),
                        title: String? = null, pdfOnly: Boolean = false, expectedMergeId: String? = null,
                        protectedSession: ProtectedPdfSession? = null): Book {
        val task = currentCoroutineContext()
        task.ensureActive()
        if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) throw IOException("无法创建本地书架目录")
        val tmp = localWrite { File.createTempFile("import-", ".part", directory) }
        val candidate = protectedSession?.staging()
        var previous: TextIndex? = null
        var prepared: TextIndex? = null
        try {
            val name = displayName(uri)
            val modified = sourceModified(uri)
            val sourceId = if (android.provider.DocumentsContract.isDocumentUri(app, uri)) {
                android.provider.DocumentsContract.buildDocumentUri(requireNotNull(uri.authority), android.provider.DocumentsContract.getDocumentId(uri)).toString()
            } else uri.toString()
            val hash = runInterruptible(Dispatchers.IO) {
                val digest = MessageDigest.getInstance("SHA-256")
                source { resolver.openAssetFileDescriptor(uri, "r") ?: throw IOException("来源不可用") }.use { asset ->
                    source { asset.createInputStream() }.use { input ->
                        localWrite { tmp.outputStream() }.use { output ->
                            var copied = 0L
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                task.ensureActive()
                                val n = source { input.read(buffer) }
                                if (n == -1) break
                                localWrite { output.write(buffer, 0, n) }
                                digest.update(buffer, 0, n)
                                copied += n
                            }
                            // 可靠管道在读到末尾时仍可能报告来源传输失败。
                            source { asset.parcelFileDescriptor.checkError() }
                            val expected = asset.length
                            if (expected >= 0 && copied != expected) throw IOException("来源文件读取不完整，请重试")
                            localWrite { output.fd.sync() }
                        }
                    }
                }
                digest.hex()
            }
            task.ensureActive()
            val mime = if (!pdfOnly && uri.scheme == "content") runCatching { resolver.getType(uri) }.getOrNull() else null
            val format = if (pdfOnly || tmp.hasPdfHeader()) BookFormat.PDF else candidateFormat(name, mime) ?: BookFormat.PDF
            val existing = if (format == BookFormat.PDF) null else synchronized(catalogLock) { books(hash).firstOrNull() }
            val reliable = if (format == BookFormat.PDF) 0 else runInterruptible(Dispatchers.IO) {
                // Both indexes describe the same verified bytes. Rebuild outside the catalog transaction.
                val markdown = (existing?.format ?: format) == BookFormat.MARKDOWN
                prepared = TextIndex.open(tmp, encoding ?: existing?.encoding, app.cacheDir, hash, markdown)
                if (existing != null && existing.encoding != prepared?.encoding) {
                    previous = TextIndex.open(tmp, existing.encoding, app.cacheDir, hash, markdown)
                }
                if (existing == null) 0 else requireNotNull(previous ?: prepared).reliableThrough(existing.pages)
            }
            val decoded = prepared
            val (count, encrypted) = if (decoded == null) runInterruptible(Dispatchers.IO) {
                validate(tmp, password, candidate, hash)
            } else decoded.size to false
            synchronized(catalogLock) {
                task.ensureActive()
                if (encrypted) protectedSession?.checkActive()
                val old = books(hash).firstOrNull()
                if (decoded != null && (old?.revision != existing?.revision || old?.encoding != existing?.encoding))
                    throw IOException("资料版本已更改，请重新选择")
                val target = File(directory, if ((old?.format ?: format) == BookFormat.PDF) "$hash.pdf" else "$hash.txt")
                val sql = db.writableDatabase
                val link = linkItemId?.let { key ->
                    books(key).singleOrNull()?.takeIf { it.format == BookFormat.LINK }
                        ?: throw IOException("原链接已移除或已关联，请重新选择")
                }
                if (old != null && link != null) {
                    if (old.url != null) throw IOException("该文件已关联其他链接，已保留两份资料")
                    if (!merge || expectedMergeId != old.id) throw LinkConflictException(old)
                }
                if (merge && expectedMergeId != hash) throw IOException("来源内容已更改，请重新确认")
                if (old == null && db.readableDatabase.rawQuery("SELECT 1 FROM pending_cleanup WHERE book_id=?",arrayOf(hash)).use { it.moveToFirst() }) {
                    if (!cleanup(hash)) throw IOException("上次移除尚未清理完成，请稍后重试")
                }
                task.ensureActive()
                // 同内容不改写原件。即使发现意外占位文件，也须先验证，不能覆盖。
                val created = !target.exists()
                if (created) localWrite { java.nio.file.Files.move(tmp.toPath(), target.toPath()) }
                else if (target.length() != tmp.length() || target.sha256() != hash)
                    throw IOException("本地原件与记录不符，已保留文件，请先备份检查")
                try {
                    sql.transaction {
                        val itemId = link?.itemId ?: old?.itemId ?: hash
                        if (old == null) {
                            save(hash, name, count, encrypted, format, decoded?.encoding ?: "UTF-8")
                            if (link == null) {
                                val label = title?.trim()?.takeIf { it.isNotEmpty() && !it.equals("untitled",true) }
                                    ?.let(::validTitle) ?: name
                                sql.execSQL("INSERT INTO items(item_id,book_id,title,added) VALUES(?,?,?,?)",
                                    arrayOf<Any>(itemId,hash,label,System.currentTimeMillis()))
                            }
                        } else if (decoded != null && old.format in setOf(BookFormat.TXT, BookFormat.MARKDOWN)) {
                            sql.syncTextIndex(old, decoded, reliable, previous ?: decoded)
                        }
                        if (link != null) {
                            if (old != null) {
                                sql.changeTopics(setOf(itemId), old.topicIds)
                                sql.delete("items","item_id=?",arrayOf(old.itemId))
                            }
                            sql.execSQL("UPDATE items SET book_id=? WHERE item_id=?",arrayOf(hash,itemId))
                            sql.transferFavorite(itemId, hash)
                            sql.delete("item_flags","id=?",arrayOf(itemId))
                        }
                        if (old == null || old.revision == 0L || old.format != BookFormat.PDF)
                            sql.recordValidation(hash, hash, target)
                        sql.changeTopics(setOf(itemId),topicIds)
                        sql.execSQL("INSERT OR REPLACE INTO book_sources(id,book_id,name,modified,size) VALUES(?,?,?,?,?)",arrayOf<Any?>(sourceId,hash,name,modified,target.length()))
                        task.ensureActive()
                    }
                } catch (e: Exception) {
                    if (created && old == null) target.delete()
                    throw e
                }
                val result = books(hash).single()
                if (encrypted && candidate != null) protectedSession.accept(candidate)
                return result
            }
        } catch (e: Exception) {
            // 来源读取被取消时也可能抛出 IOException；优先保留取消语义。
            task.ensureActive()
            throw e
        } finally {
            candidate?.close()
            previous?.close()
            prepared?.close()
            tmp.delete()
        }
    }

    private fun android.database.sqlite.SQLiteDatabase.transferFavorite(sourceId: String, hash: String) {
        execSQL("INSERT OR IGNORE INTO item_flags(id,hidden,favorite) SELECT ?,0,0 FROM item_flags WHERE id=? AND favorite=1",arrayOf(hash,sourceId))
        execSQL("UPDATE item_flags SET favorite=1 WHERE id=? AND EXISTS (SELECT 1 FROM item_flags WHERE id=? AND favorite=1)",arrayOf(hash,sourceId))
        execSQL("UPDATE item_flags SET favorite=0 WHERE id=?",arrayOf(sourceId))
    }

    fun textIndex(book: Book): TextIndex {
        require(book.format in setOf(BookFormat.TXT, BookFormat.MARKDOWN, BookFormat.WEB))
        return TextIndex.open(file(book), book.encoding, app.cacheDir, book.digest, book.format != BookFormat.TXT)
    }

    /** Reading may use verified windows during a rebuild. Imports and conversions require the full index. */
    fun readingTextIndex(book: Book, first: Int): TextIndex {
        require(book.format in setOf(BookFormat.TXT, BookFormat.MARKDOWN, BookFormat.WEB))
        return TextIndex.open(file(book),book.encoding,app.cacheDir,book.digest,book.format != BookFormat.TXT,
            book.pages,first)
    }

    private fun android.database.sqlite.SQLiteDatabase.syncTextIndex(old: Book, current: TextIndex, reliable: Int,
                                                                     before: TextIndex = current) {
        if (current.size == old.pages && current.encoding == old.encoding) return
        val revision = old.revision + 1
        run {
            val stale = old.pages != before.size
            fun map(page: Int, offset: Int) = if (page <= reliable) current.mapFrom(before, page, offset) else null
            val position = map(old.page, old.offset) ?: (1 to 0)
            for (note in notesFor(old.id)) {
                if (note.revision != old.revision) continue
                if (note.page == null) {
                    execSQL("UPDATE personal_notes SET revision=?,version=version+1 WHERE book_id=? AND id=?",
                        arrayOf<Any>(revision, old.id, note.id))
                    continue
                }
                val start = map(note.page, note.start ?: 0)
                val last = note.endPage ?: note.page
                val end = note.end?.let { map(last, it) }
                // Block-only records cannot represent an offset inside a merged block.
                val valid = start != null && (if (note.start == null) start.second == 0 else (end != null &&
                    before.selected(note.page to note.start, last to requireNotNull(note.end))?.let {
                        it == current.selected(start, end) && (!stale || old.format != BookFormat.TXT || it == note.quote)
                    } == true))
                if (valid && start != null) {
                    execSQL("""UPDATE personal_notes SET page=?,start=?,end_page=?,end=?,revision=?,version=version+1
                        WHERE book_id=? AND id=?""", arrayOf<Any?>(start.first, note.start?.let { start.second },
                        end?.first?.takeIf { it != start.first }, end?.second, revision, old.id, note.id))
                } else {
                    execSQL("""UPDATE personal_notes SET page=NULL,end_page=NULL,revision=?,version=version+1
                        WHERE book_id=? AND id=?""", arrayOf<Any>(revision,old.id,note.id))
                }
            }
            val bookmarks = rawQuery("SELECT page FROM bookmarks WHERE book_id=?", arrayOf(old.id)).use { rows ->
                buildList { while (rows.moveToNext()) add(rows.getInt(0)) }
            }
            delete("bookmarks","book_id=?", arrayOf(old.id))
            for (page in bookmarks) {
                val dest = map(page, 0)
                if (dest != null && dest.second == 0) execSQL("INSERT INTO bookmarks(book_id,page) VALUES(?,?)",
                    arrayOf<Any>(old.id, dest.first))
                else execSQL("INSERT OR IGNORE INTO unmapped_bookmarks(book_id,revision,page) VALUES(?,?,?)",
                    arrayOf<Any>(old.id, old.revision, page))
            }
            execSQL("""UPDATE books SET pages=?,encoding=?,position=?,text_offset=?,revision=?
                WHERE id=? AND revision=?""",arrayOf<Any>(current.size,current.encoding,position.first,
                position.second,revision,old.id,old.revision))
        }
    }

    fun previewText(uri: Uri, encoding: String): String = source {
        resolver.openInputStream(uri)?.use { it.documentPreview(encoding) } ?: throw IOException("来源不可用")
    }

    private fun android.database.sqlite.SQLiteDatabase.recordValidation(id: String, digest: String, file: File) {
        execSQL("UPDATE books SET digest=?,local_length=?,local_modified=? WHERE id=?",
            arrayOf(digest, file.length(), file.lastModified(), id))
    }

    private fun unchanged(book: Book, file: File): Boolean =
        db.readableDatabase.rawQuery("""SELECT local_length,local_modified,digest FROM books
            WHERE id=? AND revision=?""", arrayOf(book.id, book.revision.toString())).use { c ->
            c.moveToFirst() && c.getString(2) == book.digest && file.length() == c.getLong(0) &&
                file.lastModified() == c.getLong(1) && file.isFile
        }

    fun reopen(id: String, password: CharArray? = null, protectedSession: ProtectedPdfSession? = null): Book {
        val book = validated(id,password,protectedSession)
        if (book.format == BookFormat.PDF) return book
        // An absent cache is not evidence of a changed count. Let the reader prioritize its target.
        if (measured("header") { TextIndex.matchesCount(file(book), book.encoding, app.cacheDir, book.digest,
                book.format != BookFormat.TXT, book.pages,allowMissing = true) }) return book
        // A conflicting header may require anchor repair; only do so against a complete verified index.
        measured("index") { textIndex(book) }.use { rebuilt ->
            probe?.count(if (rebuilt.cacheHit) "repair_hit" else "index_miss")
            if (rebuilt.size == book.pages) return book
            val reliable = rebuilt.reliableThrough(book.pages)
            return synchronized(catalogLock) {
                val latest = books(id).singleOrNull() ?: throw IOException("书架中找不到此文档")
                check(latest.revision == book.revision && latest.digest == book.digest) { "资料版本已更改，请重新打开" }
                val sql = db.writableDatabase
                sql.transaction { sql.syncTextIndex(latest, rebuilt, reliable) }
                books(id).single()
            }
        }
    }

    private fun validated(id: String, password: CharArray?, session: ProtectedPdfSession?): Book {
        val candidate = session?.staging() ?: ProtectedPdfSession()
        candidate.use {
            val request = synchronized(catalogLock) {
                val book = measured("db") { books(id).firstOrNull() } ?: throw IOException("书架中找不到此文档")
                if (book.format == BookFormat.LINK) throw IOException("尚未关联本地资料")
                if (!book.encrypted || book.format != BookFormat.PDF)
                    return measured("validate") { validateLocal(book, password) }
                candidate.checkActive()
                val (working, cached) = WorkingPdfStore(app).checked(book)
                probe?.count(if (cached) "file_hit" else "file_miss")
                UnlockRequest(book, working, cached, identity(working.file), UnlockInput(working.file, candidate))
            }
            return request.input.use {
                measured("validate") { unlock(request, password, candidate, session) }
            }
        }
    }

    private data class UnlockRequest(val book: Book, val working: WorkingPdf, val cached: Boolean,
                                     val identity: FileIdentity, val input: UnlockInput)
    private data class FileIdentity(val device: Long, val inode: Long, val size: Long,
                                    val modified: Long, val changed: Long)

    private fun identity(file: File): FileIdentity = try {
        val stat = android.system.Os.stat(file.path)
        if (android.os.Build.VERSION.SDK_INT >= 27) {
            FileIdentity(stat.st_dev, stat.st_ino, stat.st_size,
                stat.st_mtime * 1_000_000_000L + stat.st_mtim.tv_nsec,
                stat.st_ctime * 1_000_000_000L + stat.st_ctim.tv_nsec)
        } else FileIdentity(stat.st_dev, stat.st_ino, stat.st_size, file.lastModified(), stat.st_ctime)
    } catch (e: ErrnoException) { throw IOException("本地副本不可用，请重新打开", e) }

    private fun unlock(request: UnlockRequest, password: CharArray?, candidate: ProtectedPdfSession,
                       session: ProtectedPdfSession?): Book {
        val (book, working, cached, stamp, input) = request
        val start = probe?.start("unlock")
        var success = false
        val metrics = if (start != null && start != 0L) UnlockMetrics(probe) else null
        try {
            val (count, encrypted) = validate(working.file, password, candidate, book.id, input, metrics)
            if (count != book.pages || !encrypted || (!cached && working.file.sha256(candidate::checkActive) != book.digest))
                throw IOException("本地副本与记录不一致")
            return synchronized(catalogLock) {
                val latest = books(book.id).singleOrNull() ?: throw IOException("书架中找不到此文档")
                val current = WorkingPdfStore(app).current(latest)
                if (latest.itemId != book.itemId || latest.format != book.format || !latest.encrypted ||
                    latest.digest != book.digest || current != working || identity(current.file) != stamp)
                    throw IOException("资料版本或文件已变更，请重新打开")
                session?.checkActive()
                checkInterrupted()
                if (!cached) db.writableDatabase.recordValidation(book.id, book.digest, working.file)
                session?.accept(candidate)
                success = true
                latest
            }
        } finally {
            if (metrics != null) {
                (if (success && session != null) session else candidate).stopMetrics()
                metrics.report()
            }
            if (start != null) probe.end(if (success) "unlock" else "auth_prompt", start)
        }
    }

    private fun validateLocal(book: Book, password: CharArray?): Book {
        val id = book.id
        if (book.format != BookFormat.PDF) {
            val local = file(book)
            if (!local.isFile) throw IOException("本地副本不存在，请重新导入")
            if (!unchanged(book, local)) {
                if (local.sha256() != book.digest) throw IOException("本地副本与记录不一致，请检查")
                db.writableDatabase.recordValidation(id, book.digest, local)
            }
            return book
        }
        return try {
            val store = WorkingPdfStore(app)
            val (working, cached) = store.checked(book)
            probe?.count(if (cached) "file_hit" else "file_miss")
            if (!cached) {
                val (count, encrypted) = validate(working.file, password)
                if (count != book.pages || encrypted != book.encrypted) throw IOException("本地副本与记录不一致")
            }
            val hash = if (cached) book.digest else working.file.sha256().also {
                if (working.digest.isNotEmpty() && it != working.digest) throw IOException("本地副本与记录不一致")
                db.writableDatabase.recordValidation(id, it, working.file)
            }
            store.reclaimAfterValidation(working)
            book.copy(digest = hash)
        } catch (e: IOException) {
            if (book.revision == 0L || book.encrypted) throw e
            val original = file(id)
            if (!original.isFile) throw IOException("已保存的修订和原件均不可用，请重新导入原件", e)
            val (count, encrypted) = validate(original, password)
            if (encrypted) throw e
            if (original.sha256() != book.id) throw IOException("导入原件与记录不一致")
            book.copy(pages = count, page = 1, readOnlyOriginal = true, digest = book.id)
        }
    }

    /** Opening/validating is speculative. Only a displayed first frame commits recency. */
    fun markOpened(book: Book) = synchronized(catalogLock) {
        check(!book.readOnlyOriginal)
        db.writableDatabase.compileStatement("""UPDATE books SET opened=(SELECT COALESCE(MAX(opened),0)+1 FROM books),
            opened_at=? WHERE id=? AND revision=?""").use {
            it.bindLong(1, System.currentTimeMillis())
            it.bindString(2, book.id)
            it.bindLong(3, book.revision)
            check(it.executeUpdateDelete() == 1) { "资料版本已更改，请重新打开" }
        }
    }

    fun pdfPosition(book: Book): PdfPosition? = db.readableDatabase.positionFor(book)

    fun progress(book: Book, position: PdfPosition) = synchronized(catalogLock) {
        db.writableDatabase.savePosition(book, position)
    }

    fun progress(book: Book, page: Int, offset: Int = 0) = synchronized(catalogLock) {
        db.writableDatabase.advance(book, page, offset)
    }

    fun markOpened(id: String) = synchronized(catalogLock) {
        db.writableDatabase.execSQL("""UPDATE books SET opened=(SELECT COALESCE(MAX(opened),0)+1 FROM books),
            opened_at=? WHERE id=?""", arrayOf<Any>(System.currentTimeMillis(), id))
    }

    fun progress(id: String, page: Int, offset: Int = 0) {
        require(offset >= 0)
        if (page > 0) db.writableDatabase.execSQL("""UPDATE books SET position=MIN(?,pages),text_offset=?
            WHERE id=? AND (position<>MIN(?,pages) OR text_offset<>?)""", arrayOf<Any>(page,offset,id,page,offset))
    }

    /** Returns false only after a successful catalog removal with file cleanup still pending. */
    fun remove(id: String): Boolean = synchronized(catalogLock) {
        val sql = db.writableDatabase
        if (!idPattern.matches(id)) {
            sql.transaction {
                check(sql.delete("items", "item_id=? AND book_id IS NULL",arrayOf(id)) == 1) { "链接已移除或已关联" }
                sql.delete("item_flags","id=?",arrayOf(id))
            }
            return@synchronized true
        }
        sql.transaction {
            sql.delete("books", "id=?", arrayOf(id))
            sql.delete("item_flags", "id=?", arrayOf(id))
            sql.execSQL("INSERT OR IGNORE INTO pending_cleanup(book_id) VALUES(?)",arrayOf(id))
        }
        cleanup(id)
    }

    private fun cleanup(id: String): Boolean = try {
        java.nio.file.Files.deleteIfExists(file(id).toPath())
        WorkingPdfStore(app).removeAssets(id)
        check(removeSnapshotFiles(app, id))
        File(app.cacheDir, "pdf-pages/$id").deleteRecursively()
        db.writableDatabase.delete("pending_cleanup", "book_id=?", arrayOf(id))
        true
    } catch (_: Exception) {
        // The journal survives process death. Never report a committed removal as cancelled.
        false
    }

    private fun save(id: String, name: String, count: Int, encrypted: Boolean, format: BookFormat, encoding: String) = localWrite {
        val sql = db.writableDatabase
        val values = ContentValues().apply {
            put("id", id); put("name", name); put("pages", count); put("opened", 0); put("encrypted", encrypted)
            put("format", format.name); put("encoding", encoding)
        }
        sql.insertOrThrow("books", null, values)
    }

    private fun sourceModified(uri: Uri): Long? {
        if (uri.scheme == "file") return uri.path?.let { File(it).lastModified().takeIf { t -> t > 0 } }
        val column = android.provider.DocumentsContract.Document.COLUMN_LAST_MODIFIED
        return try {
            resolver.query(uri,arrayOf(column),null,null,null)?.use { c ->
                val index = c.getColumnIndex(column)
                if (index >= 0 && c.moveToFirst() && !c.isNull(index)) c.getLong(index).takeIf { it > 0 } else null
            }
        } catch(e: RuntimeException) { if(e is CancellationException) throw e; null }
    }

    private fun displayName(uri: Uri): String {
        val queried = try {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
        } catch (e: RuntimeException) {
            if (e is CancellationException) throw e
            null // 名称可缺省；文件类型由实际内容决定，不依赖扩展名或 MIME。
        }
        return queried?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: "未命名 PDF"
    }

    /** For the in-process PDF display only; caller closes or transfers ownership to PdfRenderer. */
    fun openReader(file: File, password: CharArray? = null): ParcelFileDescriptor =
        PasswordReader.open(app, file, password).first

    fun openReader(book: Book, file: File, password: CharArray? = null,
                   protectedSession: ProtectedPdfSession? = null): ParcelFileDescriptor {
        require(book.format == BookFormat.PDF && !book.readOnlyOriginal)
        val valid = synchronized(catalogLock) {
            val (current, unchanged) = WorkingPdfStore(app).checked(book)
            unchanged && current.file == file
        }
        if (!valid) throw IOException("资料版本或文件已变更，请重新打开")
        return if (book.encrypted) protectedSession?.reader(app, book.id) ?: openReader(file, password)
        else ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    private fun validate(pdf: File, password: CharArray?, session: ProtectedPdfSession? = null,
                         digest: String = "", pinned: UnlockInput? = null, metrics: UnlockMetrics? = null): Pair<Int, Boolean> {
        try {
            val (descriptor, encrypted) = PasswordReader.open(app, pdf, password, session, digest, pinned, metrics)
            val count = descriptor.use { fd ->
                measured("pdf_renderer") {
                    if (android.os.Build.VERSION.SDK_INT <= 27) OreoPdfProbe.pages(app, fd)
                    else PdfRenderer(fd).use { renderer -> renderer.pageCount }
                }
            }
            if (count <= 0) throw IOException("文档没有可读取的页面")
            return count to encrypted
        } catch (e: PdfPasswordException) { throw e
        } catch (e: PdfPolicyException) { throw e
        } catch (e: CancellationException) { throw e
        } catch (e: java.io.InterruptedIOException) { throw e
        } catch (e: Exception) {
            session?.checkActive()
            val header = ByteArray(1024)
            val n = pdf.inputStream().use { it.read(header) }.coerceAtLeast(0)
            val hasHeader = String(header, 0, n, Charsets.ISO_8859_1).contains("%PDF-")
            throw IOException(if (hasHeader) "PDF 文件已损坏或不受支持" else "文件不是有效的 PDF", e)
        }
    }

    private inline fun <T> source(block: () -> T): T = try { block() } catch (e: Exception) {
        if (e is CancellationException) throw e
        throw IOException("无法读取来源文件，请确认文件可用后重试", e)
    }

    private inline fun <T> localWrite(block: () -> T): T = try { block() } catch (e: Exception) {
        val full = generateSequence<Throwable>(e) { it.cause }.any {
            it is android.database.sqlite.SQLiteFullException || (it is ErrnoException && it.errno == OsConstants.ENOSPC) ||
                it.message.orEmpty().contains("ENOSPC")
        }
        throw IOException(if (full) "本地存储空间不足" else "无法保存本地副本或书架记录", e)
    }

    private companion object {
        var snapshotsChecked = false
        val catalogLock = LibraryCatalog.lock
        val idPattern = Regex("[0-9a-f]{64}")
    }
}
