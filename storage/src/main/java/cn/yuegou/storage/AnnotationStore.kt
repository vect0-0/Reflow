package cn.yuegou.storage

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.graphics.RectF
import java.nio.ByteBuffer
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** One-based page, normalized display geometry. A zero/zero range means no known text offsets. */
data class TextAnnotation(val id: String, val page: Int, val start: Int, val end: Int, val quote: String,
    val rects: List<RectF>, val body: String?, val createdAt: Long, val updatedAt: Long, val color: Int? = null,
    val kind: String = if (body == null) "highlight" else "discussion", val author: String? = null, val parentId: String? = null)

/** A migrated whole-page note has no text anchor. Null after deletes the local note. */
data class PageNoteChange(val page: Int, val before: String, val after: String?)

class AnnotationStore(context: Context) {
    private val catalog = LibraryCatalog.get(context)

    suspend fun add(bookId: String, page: Int, start: Int, end: Int, quote: String, rects: List<RectF>, body: String? = null, color: Int? = null): String = withContext(Dispatchers.IO) {
        val stamp = System.currentTimeMillis()
        val item = StoredTextAnnotation(UUID.randomUUID().toString(),page,start,end,quote,encodeRects(rects),body,stamp,stamp,color)
        val sql = catalog.writableDatabase
        sql.transaction {
            val pages = sql.rawQuery("SELECT pages FROM books WHERE id=?", arrayOf(bookId)).use { if(it.moveToFirst()) it.getInt(0) else 0 }
            item.validate(pages)
            ensureActive()
            sql.insertOrThrow("annotations",null,item.values(bookId))
            ensureActive()
        }
        item.id
    }

    suspend fun page(bookId: String, page: Int): List<TextAnnotation> = withContext(Dispatchers.IO) {
        catalog.readableDatabase.rawQuery("SELECT $ANNOTATION_COLUMNS FROM annotations WHERE book_id=? AND page=? ORDER BY created,id", arrayOf(bookId,page.toString())).use { c -> buildList {
            while (c.moveToNext()) {
                ensureActive()
                add(c.storedTextAnnotation().asText())
            }
        } }
    }

    suspend fun all(bookId: String): List<TextAnnotation> = withContext(Dispatchers.IO) {
        allRows(catalog.readableDatabase, bookId) { ensureActive() }
    }

    internal fun allRows(sql: android.database.sqlite.SQLiteDatabase, bookId: String, checkActive: () -> Unit): List<TextAnnotation> =
        sql.rawQuery("SELECT $ANNOTATION_COLUMNS FROM annotations WHERE book_id=? ORDER BY page,created,id", arrayOf(bookId)).use { c ->
            buildList { while(c.moveToNext()) { checkActive(); add(c.storedTextAnnotation().asText()) } }
        }

    suspend fun edit(bookId: String, id: String, body: String): Unit = withContext(Dispatchers.IO) {
        require(body.isNotBlank() && body.toByteArray().size <= 1048576)
        val values = ContentValues().apply { put("body",body); put("updated",System.currentTimeMillis()) }
        check(catalog.writableDatabase.update("annotations",values,"book_id=? AND id=? AND kind IN ('discussion','reply','note')",arrayOf(bookId,id)) == 1) { "讨论不存在" }
    }

    suspend fun setColor(bookId: String, id: String, color: Int): Unit = withContext(Dispatchers.IO) {
        val values = ContentValues().apply { put("color",color); put("updated",System.currentTimeMillis()) }
        check(catalog.writableDatabase.update("annotations",values,"book_id=? AND id=?",arrayOf(bookId,id)) == 1) { "批注不存在" }
    }

    suspend fun remove(bookId: String, id: String): Unit = withContext(Dispatchers.IO) {
        catalog.writableDatabase.execSQL("""WITH RECURSIVE deleted(id) AS (
            SELECT id FROM annotations WHERE book_id=? AND id=?
            UNION SELECT child.id FROM annotations child JOIN deleted ON child.parent_id=deleted.id WHERE child.book_id=?
        ) DELETE FROM annotations WHERE book_id=? AND id IN deleted""", arrayOf(bookId,id,bookId,bookId))
    }

    /** Apply the whole diff, or none. Stale/deleted baselines cause a conflict, never an upsert. */
    suspend fun commit(bookId: String, changes: List<AnnotationChange>, notes: List<PageNoteChange> = emptyList()): Unit = withContext(Dispatchers.IO) {
        if (changes.isEmpty() && notes.isEmpty()) return@withContext
        val sql = catalog.writableDatabase
        sql.transaction {
            val pages = sql.rawQuery("SELECT pages FROM books WHERE id=?", arrayOf(bookId)).use {
                check(it.moveToFirst()) { "书架中找不到此文档" }; it.getInt(0)
            }
            applyChanges(sql, bookId, pages, changes) { ensureActive() }
            for (note in notes) {
                require(note.page in 1..pages && (note.after == null || note.after.isNotBlank()))
                val args = arrayOf(bookId,note.page.toString(),note.before)
                val where = "book_id=? AND page=? AND body=?"
                val affected = if (note.after == null) sql.delete("page_notes",where,args) else
                    sql.update("page_notes",ContentValues().apply { put("body",note.after) },where,args)
                check(affected == 1) { "整页批注已被其他操作更改" }
                ensureActive()
            }
        }
    }

    internal fun applyChanges(sql: android.database.sqlite.SQLiteDatabase, bookId: String, pages: Int, changes: List<AnnotationChange>, checkActive: () -> Unit) {
        val seen = mutableSetOf<String>()
        for (change in changes) {
            checkActive()
            val id = change.key
            require(seen.add(id)) { "批次中有重复标记" }
            val args = arrayOf(bookId, id)
            val existing = sql.rawQuery("SELECT $ANNOTATION_COLUMNS FROM annotations WHERE book_id=? AND id=?", args).use {
                if (it.moveToFirst()) it.storedTextAnnotation().asText() else null
            }
            check(existing == change.before) { "标记已被其他操作更改" }
            val after = change.after
            if (after == null) {
                check(sql.delete("annotations", "book_id=? AND id=?", args) == 1)
            } else {
                require(after.id == id)
                val row = StoredTextAnnotation(id, after.page, after.start, after.end, after.quote, encodeRects(after.rects),
                    after.body, after.createdAt, after.updatedAt, after.color, after.kind, after.author, after.parentId)
                row.validate(pages)
                if (existing == null) sql.insertOrThrow("annotations", null, row.values(bookId))
                else check(sql.update("annotations", row.values(bookId), "book_id=? AND id=?", args) == 1)
            }
        }
        checkActive()
    }

    private fun StoredTextAnnotation.asText(): TextAnnotation {
        val buf = ByteBuffer.wrap(boxes)
        return TextAnnotation(id, page, start, end, quote, List(boxes.size / 16) {
            RectF(buf.float, buf.float, buf.float, buf.float)
        }, body, created, updated, color, kind, author, parentId)
    }

    private fun encodeRects(rects: List<RectF>): ByteArray {
        require(rects.size <= 8192)
        return ByteBuffer.allocate(rects.size*16).apply { for(r in rects) { putFloat(r.left); putFloat(r.top); putFloat(r.right); putFloat(r.bottom) } }.array()
    }
}

internal const val ANNOTATION_COLUMNS = "id,page,start,end,quote,boxes,body,created,updated,color,kind,author,parent_id"
internal fun Cursor.storedTextAnnotation() = StoredTextAnnotation(getString(0),getInt(1),getInt(2),getInt(3),getString(4),getBlob(5),getString(6),getLong(7),getLong(8),if (isNull(9)) null else getInt(9),getString(10),getString(11),getString(12))
internal fun StoredTextAnnotation.values(bookId: String) = ContentValues().apply {
    put("book_id",bookId); put("id",id); put("page",page); put("start",start); put("end",end); put("quote",quote)
    put("boxes",boxes); put("body",body); put("created",created); put("updated",updated); put("color",color)
    put("kind",kind); put("author",author); put("parent_id",parentId)
}
