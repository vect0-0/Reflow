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

enum class BookFormat { PDF, MARKDOWN, TXT, LINK }

data class Topic(val id: String, val name: String)

class LinkConflictException(val existing: Book) : IOException("该文件已在书架中，合并将保留文档进度、笔记和双方分类")

data class Book(val id: String, val name: String, val page: Int, val pages: Int, val encrypted: Boolean = false,
    val opened: Long = 0, val openedAt: Long? = null, val modifiedAt: Long? = null, val sources: List<BookSource> = emptyList(),
    val readOnlyOriginal: Boolean = false, val revision: Long = 0,
    val itemId: String = id, val format: BookFormat = BookFormat.PDF, val url: String? = null,
    val topicIds: Set<String> = emptySet(), val encoding: String = "UTF-8",
    val offset: Int = 0, val added: Long = 0) {
    val lastOpened: Long get() = opened
}

class Library(context: Context) {
    private val app = context.applicationContext
    private val resolver = app.contentResolver
    private val directory = File(app.filesDir, "library")
    private val db = LibraryCatalog.get(app)

    fun file(id: String): File {
        require(idPattern.matches(id)) { "无效的文档编号" }
        return File(directory, "$id.txt").takeIf { it.isFile } ?: File(directory, "$id.pdf")
    }

    fun list(): List<Book> = synchronized(catalogLock) {
        val pending = db.readableDatabase.rawQuery(
            "SELECT book_id FROM pending_cleanup WHERE NOT EXISTS (SELECT 1 FROM books WHERE id=book_id)", null
        ).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
        pending.forEach { cleanup(it) }
        books(null)
    }

    private fun books(id: String?): List<Book> {
        val sources = mutableMapOf<String, MutableList<BookSource>>()
        val sql = db.readableDatabase
        val args = id?.let { arrayOf(it) }
        sql.query("book_sources", arrayOf("book_id","id","name","modified"), id?.let { "book_id=?" },args,null,null,"id").use { c ->
            while (c.moveToNext()) sources.getOrPut(c.getString(0)) { mutableListOf() }.add(BookSource(c.getString(1),c.getString(2),if(c.isNull(3)) null else c.getLong(3)))
        }
        val topics = mutableMapOf<String, MutableSet<String>>()
        sql.rawQuery("""SELECT i.item_id,t.topic_id FROM items i JOIN item_topics t ON i.item_id=t.item_id""" +
            if (id == null) "" else " WHERE COALESCE(i.book_id,i.item_id)=?", args).use { c ->
            while (c.moveToNext()) topics.getOrPut(c.getString(0)) { mutableSetOf() }.add(c.getString(1))
        }
        val filter = if (id == null) "" else "WHERE COALESCE(i.book_id,i.item_id)=?"
        return sql.rawQuery("""SELECT COALESCE(i.book_id,i.item_id),i.title,b.pages,b.encrypted,b.opened,
            b.opened_at,b.position,b.revision,i.item_id,i.url,i.added,b.format,b.encoding,b.text_offset
            FROM items i LEFT JOIN books b ON b.id=i.book_id $filter
            ORDER BY COALESCE(b.opened,0) DESC,i.added DESC,i.item_id""",args).use { c -> buildList {
            while(c.moveToNext()) {
                val key = c.getString(0); val pages = c.getInt(2).coerceAtLeast(1); val links = sources[key].orEmpty()
                val itemId = c.getString(8)
                add(Book(key,c.getString(1),c.getInt(6).coerceIn(1,pages),pages,c.getInt(3)!=0,c.getLong(4),
                    if(c.isNull(5)) null else c.getLong(5),links.mapNotNull { it.modifiedAt }.maxOrNull(),links,
                    revision = c.getLong(7), itemId = itemId, url = c.getString(9), added = c.getLong(10),
                    format = if (c.isNull(11)) BookFormat.LINK else BookFormat.valueOf(c.getString(11)),
                    encoding = c.getString(12) ?: "UTF-8", offset = c.getInt(13), topicIds = topics[itemId].orEmpty()))
            }
        } }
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

    fun addTopic(name: String): Topic = synchronized(catalogLock) {
        val topic = Topic(UUID.randomUUID().toString(), validTitle(name))
        db.writableDatabase.execSQL("INSERT INTO topics(id,name) VALUES(?,?)",arrayOf(topic.id,topic.name))
        topic
    }

    fun deleteTopic(id: String) = synchronized(catalogLock) {
        db.writableDatabase.delete("topics","id=?",arrayOf(id))
        Unit
    }

    fun renameTopic(id: String, name: String) = synchronized(catalogLock) {
        check(db.writableDatabase.update("topics",ContentValues().apply { put("name",validTitle(name)) },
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

    suspend fun importPdf(uri: Uri, password: CharArray? = null): Book =
        collect(uri, password, pdfOnly = true)

    suspend fun collect(uri: Uri, password: CharArray? = null, linkItemId: String? = null,
                        merge: Boolean = false, encoding: String? = null, topicIds: Set<String> = emptySet(),
                        title: String? = null, pdfOnly: Boolean = false): Book {
        val task = currentCoroutineContext()
        task.ensureActive()
        if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) throw IOException("无法创建本地书架目录")
        val tmp = localWrite { File.createTempFile("import-", ".part", directory) }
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
                digest.digest().joinToString("") { "%02x".format(it) }
            }
            task.ensureActive()
            val mime = if (!pdfOnly && uri.scheme == "content") runCatching { resolver.getType(uri) }.getOrNull() else null
            val format = if (pdfOnly || tmp.hasPdfHeader()) BookFormat.PDF else candidateFormat(name, mime) ?: BookFormat.PDF
            val decoded = if (format == BookFormat.PDF) null else tmp.readDocument(encoding)
            val (count, encrypted) = if (decoded == null) validate(tmp, password) else decoded.lines to false
            synchronized(catalogLock) {
                task.ensureActive()
                val old = books(hash).firstOrNull()
                val target = File(directory, if ((old?.format ?: format) == BookFormat.PDF) "$hash.pdf" else "$hash.txt")
                val sql = db.writableDatabase
                val link = linkItemId?.let { key ->
                    books(key).singleOrNull()?.takeIf { it.format == BookFormat.LINK }
                        ?: throw IOException("原链接已移除或已关联，请重新选择")
                }
                if (old != null && link != null) {
                    if (old.url != null) throw IOException("该文件已关联其他链接，已保留两份资料")
                    if (!merge) throw LinkConflictException(old)
                }
                if (old == null && db.readableDatabase.rawQuery("SELECT 1 FROM pending_cleanup WHERE book_id=?",arrayOf(hash)).use { it.moveToFirst() }) {
                    if (!cleanup(hash)) throw IOException("上次移除尚未清理完成，请稍后重试")
                }
                task.ensureActive()
                // 以刚验证过的副本替换旧文件，也能修复丢失或损坏的本地副本。
                localWrite { android.system.Os.rename(tmp.path, target.path) }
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
                        sql.changeTopics(setOf(itemId),topicIds)
                        sql.execSQL("INSERT OR REPLACE INTO book_sources(id,book_id,name,modified,size) VALUES(?,?,?,?,?)",arrayOf<Any?>(sourceId,hash,name,modified,target.length()))
                        sql.transferFavorite(sourceId,hash)
                        task.ensureActive()
                    }
                } catch (e: Exception) {
                    if (old == null) target.delete()
                    throw e
                }
                return books(hash).single()
            }
        } catch (e: Exception) {
            // 来源读取被取消时也可能抛出 IOException；优先保留取消语义。
            task.ensureActive()
            throw e
        } finally {
            tmp.delete()
        }
    }

    private fun android.database.sqlite.SQLiteDatabase.transferFavorite(sourceId: String, hash: String) {
        execSQL("INSERT OR IGNORE INTO item_flags(id,hidden,favorite) SELECT ?,0,0 FROM item_flags WHERE id=? AND favorite=1",arrayOf(hash,sourceId))
        execSQL("UPDATE item_flags SET favorite=1 WHERE id=? AND EXISTS (SELECT 1 FROM item_flags WHERE id=? AND favorite=1)",arrayOf(hash,sourceId))
        execSQL("UPDATE item_flags SET favorite=0 WHERE id=?",arrayOf(sourceId))
    }

    fun text(book: Book): String {
        require(book.format == BookFormat.MARKDOWN || book.format == BookFormat.TXT)
        return file(book.id).readDocument(book.encoding).text
    }

    fun previewText(uri: Uri, encoding: String): String {
        val bytes = source {
            resolver.openInputStream(uri)?.use { it.readDocumentBytes() } ?: throw IOException("来源不可用")
        }
        return decodeDocument(bytes,encoding).text.take(1024)
    }

    fun reopen(id: String, password: CharArray? = null): Book = synchronized(catalogLock) {
        val book = books(id).firstOrNull() ?: throw IOException("书架中找不到此文档")
        if (book.format == BookFormat.LINK) throw IOException("尚未关联本地资料")
        if (book.format != BookFormat.PDF) {
            if (!file(id).isFile) throw IOException("本地副本不存在，请重新导入")
            return@synchronized book
        }
        try {
            val store = WorkingPdfStore(app)
            val working = store.current(book)
            val (count, encrypted) = validate(working.file, password)
            if (count != book.pages || encrypted != book.encrypted) throw IOException("本地副本与记录不一致")
            store.reclaimAfterValidation(working)
            book
        } catch (e: IOException) {
            if (book.revision == 0L || book.encrypted) throw e
            val original = file(id)
            if (!original.isFile) throw IOException("已保存的修订和原件均不可用，请重新导入原件", e)
            val (count, encrypted) = validate(original, password)
            if (encrypted) throw e
            book.copy(pages = count, page = 1, readOnlyOriginal = true)
        }
    }

    /** Opening/validating is speculative. Only a displayed first frame commits recency. */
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

    private fun validate(pdf: File, password: CharArray?): Pair<Int, Boolean> {
        try {
            val (descriptor, encrypted) = PasswordReader.open(app, pdf, password)
            val count = descriptor.use {
                if (android.os.Build.VERSION.SDK_INT <= 27) OreoPdfProbe.pages(app, it)
                else PdfRenderer(it).use { renderer -> renderer.pageCount }
            }
            if (count <= 0) throw IOException("文档没有可读取的页面")
            return count to encrypted
        } catch (e: PdfPasswordException) { throw e
        } catch (e: PdfPolicyException) { throw e
        } catch (e: Exception) {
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
        val catalogLock = LibraryCatalog.lock
        val idPattern = Regex("[0-9a-f]{64}")
    }
}
