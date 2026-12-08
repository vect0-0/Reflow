package cn.yuegou.storage

import android.content.Context
import android.graphics.RectF
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 坐标相对旋转后可见原页，左上为 (0,0)；不存屏幕像素或被选中的原文。 */
class HighlightStore(context: Context) {
    private val catalog = LibraryCatalog.get(context)
    suspend fun add(id: String, page: Int, rects: List<RectF>) = withContext(Dispatchers.IO) {
        require(rects.size in 1..8192 && rects.all { it.left >= 0f && it.top >= 0f && it.right <= 1f && it.bottom <= 1f && it.left < it.right && it.top < it.bottom })
        val mark = UUID.randomUUID().toString()
        synchronized(LibraryCatalog.lock) {
            val db = catalog.writableDatabase
            db.transaction {
                val pages = db.rawQuery("SELECT pages FROM books WHERE id=?", arrayOf(id)).use { if (it.moveToFirst()) it.getInt(0) else 0 }
                require(page in 1..pages)
                db.compileStatement("INSERT INTO highlights(book_id,page,mark,seq,l,t,r,b) VALUES(?,?,?,?,?,?,?,?)").use { s ->
                    rects.forEachIndexed { n, r ->
                        s.bindString(1,id); s.bindLong(2,page.toLong()); s.bindString(3,mark); s.bindLong(4,n.toLong()); s.bindDouble(5,r.left.toDouble()); s.bindDouble(6,r.top.toDouble()); s.bindDouble(7,r.right.toDouble()); s.bindDouble(8,r.bottom.toDouble()); s.executeInsert()
                    }
                }
            }
        }
    }
    suspend fun page(id: String, page: Int): List<RectF> = withContext(Dispatchers.IO) {
        catalog.readableDatabase.rawQuery("SELECT l,t,r,b FROM highlights WHERE book_id=? AND page=? ORDER BY mark,seq",arrayOf(id,page.toString())).use { c -> buildList { while (c.moveToNext()) add(RectF(c.getFloat(0),c.getFloat(1),c.getFloat(2),c.getFloat(3))) } }
    }
    suspend fun clearPage(id: String,page: Int) = withContext(Dispatchers.IO) { synchronized(LibraryCatalog.lock) { catalog.writableDatabase.delete("highlights","book_id=? AND page=?",arrayOf(id,page.toString())) } }
}
