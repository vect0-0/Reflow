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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible

/** 页码从 1 开始，与书架显示和阅读器跳页保持一致。 */
data class BookSource(val id: String, val name: String, val modifiedAt: Long?)

data class Book(val id: String, val name: String, val page: Int, val pages: Int, val encrypted: Boolean = false,
    val opened: Long = 0, val openedAt: Long? = null, val modifiedAt: Long? = null, val sources: List<BookSource> = emptyList())

class Library(context: Context) {
    private val app = context.applicationContext
    private val resolver = app.contentResolver
    private val directory = File(app.filesDir, "library")
    private val db = LibraryCatalog.get(app)
    // apply() 异步落盘，滚动时不需要打开 PDF 或写入书架数据库。
    private val positions = app.getSharedPreferences("library_positions", Context.MODE_PRIVATE)

    fun file(id: String): File {
        require(idPattern.matches(id)) { "无效的文档编号" }
        return File(directory, "$id.pdf")
    }

    fun list(): List<Book> = synchronized(catalogLock) { books(null) }

    private fun books(id: String?): List<Book> {
        val sources = mutableMapOf<String, MutableList<BookSource>>()
        val sql = db.readableDatabase
        val args = id?.let { arrayOf(it) }
        sql.query("book_sources", arrayOf("book_id","id","name","modified"), id?.let { "book_id=?" },args,null,null,"id").use { c ->
            while (c.moveToNext()) sources.getOrPut(c.getString(0)) { mutableListOf() }.add(BookSource(c.getString(1),c.getString(2),if(c.isNull(3)) null else c.getLong(3)))
        }
        return sql.query("books", arrayOf("id","name","pages","encrypted","opened","opened_at"),id?.let { "id=?" },args,null,null,"opened DESC,id").use { c -> buildList {
            while(c.moveToNext()) {
                val key = c.getString(0); val pages = c.getInt(2); val links = sources[key].orEmpty()
                add(Book(key,c.getString(1),positions.getInt(key,1).coerceIn(1,pages),pages,c.getInt(3)!=0,c.getLong(4),
                    if(c.isNull(5)) null else c.getLong(5),links.mapNotNull { it.modifiedAt }.maxOrNull(),links))
            }
        } }
    }

    suspend fun importPdf(uri: Uri, password: CharArray? = null): Book {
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
            val (count, encrypted) = validate(tmp, password)
            synchronized(catalogLock) {
                task.ensureActive()
                val target = file(hash)
                val old = books(hash).firstOrNull()
                task.ensureActive()
                // 以刚验证过的副本替换旧文件，也能修复丢失或损坏的本地副本。
                localWrite { android.system.Os.rename(tmp.path, target.path) }
                try {
                    val sql = db.writableDatabase
                    sql.transaction {
                        save(hash, old?.name ?: name, count, encrypted)
                        sql.execSQL("INSERT OR REPLACE INTO book_sources(id,book_id,name,modified,size) VALUES(?,?,?,?,?)",arrayOf<Any?>(sourceId,hash,name,modified,target.length()))
                        // A favorite made before fingerprinting now follows the content, not the URI.
                        sql.execSQL("INSERT OR IGNORE INTO item_flags(id,hidden,favorite) SELECT ?,0,0 FROM item_flags WHERE id=? AND favorite=1",arrayOf(hash,sourceId))
                        sql.execSQL("UPDATE item_flags SET favorite=1 WHERE id=? AND EXISTS (SELECT 1 FROM item_flags WHERE id=? AND favorite=1)",arrayOf(hash,sourceId))
                        sql.execSQL("UPDATE item_flags SET favorite=0 WHERE id=?",arrayOf(sourceId))
                    }
                } catch (e: Exception) {
                    if (old == null) target.delete()
                    throw e
                }
                synchronized(progressLock) {
                    if (!positions.contains(hash)) positions.edit().putInt(hash, 1).apply()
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

    fun reopen(id: String, password: CharArray? = null): Book = synchronized(catalogLock) {
        val book = books(id).firstOrNull() ?: throw IOException("书架中找不到此文档")
        val target = file(id)
        if (!target.isFile) throw IOException("本地副本不存在，请重新导入")
        val (count, encrypted) = validate(target, password)
        save(id, book.name, count, encrypted)
        books(id).single()
    }

    fun progress(id: String, page: Int) = synchronized(progressLock) {
        if (page > 0 && positions.contains(id) && positions.getInt(id, 1) != page) {
            positions.edit().putInt(id, page).apply()
        }
    }

    fun remove(id: String) = synchronized(catalogLock) {
        val target = file(id)
        if (target.exists() && !target.delete()) throw IOException("无法移除本地副本")
        val sql = db.writableDatabase
        sql.transaction {
            sql.delete("books", "id=?", arrayOf(id))
            sql.delete("item_flags", "id=?", arrayOf(id))
        }
        synchronized(progressLock) { positions.edit().remove(id).apply() }
    }

    private fun save(id: String, name: String, count: Int, encrypted: Boolean) = localWrite {
        val sql = db.writableDatabase
        // 用递增序号记录成功打开的顺序，不受时钟回拨或同一毫秒多次打开影响。
        val next = sql.compileStatement("SELECT COALESCE(MAX(opened), 0) + 1 FROM books").use { it.simpleQueryForLong() }
        val values = ContentValues().apply {
            put("id", id); put("name", name); put("pages", count); put("opened", next); put("opened_at",System.currentTimeMillis()); put("encrypted", encrypted)
        }
        // REPLACE 会触发外键级联删除；重开或重复导入必须保留书签和便签。
        if (sql.update("books", values, "id=?", arrayOf(id)) == 0) sql.insertOrThrow("books", null, values)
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
        val progressLock = Any()
        val idPattern = Regex("[0-9a-f]{64}")
    }
}
