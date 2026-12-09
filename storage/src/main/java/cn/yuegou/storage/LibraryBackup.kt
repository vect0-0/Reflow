package cn.yuegou.storage

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import kotlinx.coroutines.*
import java.io.File
import java.io.IOException
import java.nio.file.Files

data class RestoreResult(val added: Int, val matched: Int, val skipped: Int, val missing: List<String>)

class LibraryBackup(context: Context) {
    private val app = context.applicationContext
    private val library = Library(app)
    private val catalog = LibraryCatalog.get(app)
    private val positions = app.getSharedPreferences("library_positions", Context.MODE_PRIVATE)
    private fun <T> SQLiteDatabase.rows(sql: String,id: String, row: (Cursor)->T) = rawQuery(sql,arrayOf(id)).use { c -> buildList { while(c.moveToNext()) add(row(c)) } }
    private fun snapshot(): List<ArchivedBook> = synchronized(LibraryCatalog.lock) {
        val db = catalog.readableDatabase
        db.transaction { library.list().asReversed().map { b ->
            val flags = db.rows("SELECT favorite,hidden FROM item_flags WHERE id=?",b.id) { (it.getInt(0)!=0) to (it.getInt(1)!=0) }.firstOrNull()
            ArchivedBook(b.id,b.name,b.pages,b.page,b.encrypted,flags?.first == true, flags?.second == true,
                db.rows("SELECT page FROM bookmarks WHERE book_id=?",b.id) { it.getInt(0) },
                db.rows("SELECT page,body FROM page_notes WHERE book_id=?",b.id) { it.getInt(0) to it.getString(1) }.toMap(),
                db.rows("SELECT page,mark,seq,l,t,r,b FROM highlights WHERE book_id=?",b.id) { c -> ArchivedRect(c.getInt(0),c.getString(1),c.getInt(2),(3..6).map(c::getFloat)) },
                annotations=db.rows("SELECT $ANNOTATION_COLUMNS FROM annotations WHERE book_id=?",b.id) { it.archivedAnnotation() },
                openedAt=b.openedAt,extended=true)
        } }
    }
    suspend fun write(destination: Uri, includeOriginals: Boolean = true): Int = withContext(Dispatchers.IO) {
        val task = currentCoroutineContext(); val books = snapshot()
        val out = app.contentResolver.openOutputStream(destination,"wt") ?: throw IOException("无法写入备份位置")
        out.buffered().use { ShelfArchive.write(it,books,library::file,{ task.ensureActive() }, includeOriginals) }; books.size
    }
    /** Compatibility entry point: returns only the number of newly installed originals. */
    suspend fun restore(source: Uri): Int = restoreDetailed(source).added

    suspend fun restoreDetailed(source: Uri): RestoreResult = withContext(Dispatchers.IO) {
        val task = currentCoroutineContext(); val stage = Files.createTempDirectory(app.cacheDir.toPath(),"restore-").toFile()
        try {
            val stream = app.contentResolver.openInputStream(source) ?: throw IOException("无法读取备份")
            val books = stream.buffered().use { ShelfArchive.read(it,stage) { task.ensureActive() } }
            synchronized(LibraryCatalog.lock) {
                val db = catalog.writableDatabase; val installed = mutableListOf<File>(); val progress = positions.edit()
                val previous = mutableMapOf<String, Int?>(); var writingProgress = false
                try { db.transaction {
                    val existing = library.list().associateBy { it.id }; var order = db.compileStatement("SELECT COALESCE(MAX(opened),0) FROM books").use { it.simpleQueryForLong() }
                    var added = 0; var matched = 0; var skipped = 0; val missing = mutableListOf<String>()
                    for (b in books) {
                        task.ensureActive()
                        val target = library.file(b.id); val staged = File(stage,target.name)
                        if (!b.hasOriginal) {
                            if (existing[b.id]?.pages != b.pages || !target.isFile || !matches(target,b.id) { task.ensureActive() }) {
                                missing += b.name; continue
                            }
                            matched++
                            if(b.extended) db.delete("annotations","book_id=?",arrayOf(b.id))
                            for (table in listOf("bookmarks", "page_notes", "highlights")) db.delete(table,"book_id=?",arrayOf(b.id))
                        } else {
                            if (b.id in existing) { skipped++; continue }
                            target.parentFile!!.mkdirs()
                            // Same-volume rename; a file without a corresponding book is an orphan from an interrupted import/restore.
                            android.system.Os.rename(staged.path,target.path); installed += target
                            db.execSQL("INSERT INTO books(id,name,pages,opened,encrypted) VALUES(?,?,?,?,?)",arrayOf<Any>(b.id,b.name,b.pages,++order,if(b.encrypted) 1 else 0))
                            added++
                        }
                        db.execSQL("INSERT OR REPLACE INTO item_flags(id,favorite,hidden) VALUES(?,?,?)",arrayOf<Any>(b.id,if(b.favorite) 1 else 0,if(b.hidden) 1 else 0))
                        b.bookmarks.forEach { db.execSQL("INSERT INTO bookmarks(book_id,page) VALUES(?,?)",arrayOf<Any>(b.id,it)) }
                        b.notes.forEach { (p,s) -> db.execSQL("INSERT INTO page_notes(book_id,page,body) VALUES(?,?,?)",arrayOf<Any>(b.id,p,s)) }
                        b.rects.forEach { r -> db.execSQL("INSERT INTO highlights(book_id,page,mark,seq,l,t,r,b) VALUES(?,?,?,?,?,?,?,?)",arrayOf<Any>(b.id,r.page,r.mark,r.seq,r.box[0],r.box[1],r.box[2],r.box[3])) }
                        b.annotations.forEach { db.insertOrThrow("annotations",null,it.values(b.id)) }
                        if(b.extended) db.execSQL("UPDATE books SET opened_at=? WHERE id=?",arrayOf<Any?>(b.openedAt,b.id))
                        previous[b.id] = if (positions.contains(b.id)) positions.getInt(b.id,1) else null
                        progress.putInt(b.id,b.page)
                    }; task.ensureActive(); if(previous.isNotEmpty()) { writingProgress = true; if (!progress.commit()) throw IOException("无法保存续读位置") }; RestoreResult(added,matched,skipped,missing)
                } } catch(e: Exception) {
                    installed.forEach { it.delete() }
                    if (writingProgress) positions.edit().also { undo -> previous.forEach { (id,page) -> if(page == null) undo.remove(id) else undo.putInt(id,page) } }.commit()
                    throw e
                }
            }
        } finally { stage.deleteRecursively() }
    }
    private fun matches(file: File, id: String, check: () -> Unit): Boolean {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val bytes = ByteArray(65536)
            while (true) { check(); val n = input.read(bytes); if (n < 0) break; digest.update(bytes,0,n) }
        }
        return digest.digest().joinToString("") { "%02x".format(it) } == id
    }
}
