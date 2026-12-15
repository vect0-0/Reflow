package cn.yuegou.storage

import android.content.ContentValues
import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 页码从 1 开始，与 Library 中的 Book 一致。每页最多一条便签。 */
data class PageNote(val page: Int, val text: String)

class ReadingMarks(context: Context) {
    private val catalog = LibraryCatalog.get(context)

    suspend fun unmappedBookmarks(bookId: String): List<Pair<Long, Int>> = withContext(Dispatchers.IO) {
        catalog.readableDatabase.rawQuery("""SELECT revision,page FROM unmapped_bookmarks
            WHERE book_id=? ORDER BY revision DESC,page""", arrayOf(bookId)).use { c ->
            buildList { while (c.moveToNext()) add(c.getLong(0) to c.getInt(1)) }
        }
    }

    suspend fun bookmarks(bookId: String): List<Int> = withContext(Dispatchers.IO) {
        catalog.readableDatabase.rawQuery("SELECT page FROM bookmarks WHERE book_id=? ORDER BY page", arrayOf(bookId)).use { rows ->
            buildList { while (rows.moveToNext()) add(rows.getInt(0)) }
        }
    }

    suspend fun setBookmark(bookId: String, page: Int, enabled: Boolean): Unit = withContext(Dispatchers.IO) {
        require(page > 0) { "页码从 1 开始" }
        val sql = catalog.writableDatabase
        if (enabled) {
            sql.transaction {
                checkPage(bookId, page)
                sql.insertWithOnConflict("bookmarks", null, key(bookId, page), android.database.sqlite.SQLiteDatabase.CONFLICT_IGNORE)
            }
        } else {
            sql.delete("bookmarks", "book_id=? AND page=?", args(bookId, page))
        }
    }

    suspend fun notes(bookId: String): List<PageNote> = withContext(Dispatchers.IO) {
        catalog.readableDatabase.rawQuery("SELECT page, body FROM page_notes WHERE book_id=? ORDER BY page", arrayOf(bookId)).use { rows ->
            buildList { while (rows.moveToNext()) add(PageNote(rows.getInt(0), rows.getString(1))) }
        }
    }

    /** 保存原文本；null 或空白删除该页便签。 */
    suspend fun setNote(bookId: String, page: Int, text: String?): Unit = withContext(Dispatchers.IO) {
        require(page > 0) { "页码从 1 开始" }
        val sql = catalog.writableDatabase
        if (text.isNullOrBlank()) {
            sql.delete("page_notes", "book_id=? AND page=?", args(bookId, page))
        } else {
            sql.transaction {
                checkPage(bookId, page)
                sql.replaceOrThrow("page_notes", null, key(bookId, page).apply { put("body", text) })
            }
        }
    }

    private fun checkPage(bookId: String, page: Int) {
        val count = catalog.readableDatabase.rawQuery("SELECT pages FROM books WHERE id=?", arrayOf(bookId)).use { rows ->
            require(rows.moveToFirst()) { "书架中找不到此文档" }
            rows.getInt(0)
        }
        require(page <= count) { "页码超出文档范围" }
    }

    private fun args(bookId: String, page: Int) = arrayOf(bookId, page.toString())

    private fun key(bookId: String, page: Int) = ContentValues().apply { put("book_id", bookId); put("page", page) }
}
