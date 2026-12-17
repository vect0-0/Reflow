package cn.yuegou.storage

import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.io.InterruptedIOException
import java.security.MessageDigest

data class PdfPosition(
    val page: Int, val zoom: Float, val x: Float, val y: Float,
    val left: Float, val top: Float, val right: Float, val bottom: Float,
    val mode: String, val gapAfterPagePx: Float = 0f
) {
    init {
        require(page >= 1 && zoom.isFinite() && zoom > 0)
        require(x in 0f..1f && y in 0f..1f && gapAfterPagePx.isFinite() && gapAfterPagePx >= 0f)
        require(left >= 0f && left < right && right <= 1f && top >= 0f && top < bottom && bottom <= 1f)
        require(mode == "width" || mode == "whole" || mode == "free")
        require(right - left >= .01f && bottom - top >= .01f)
    }

    internal fun rotated(degrees: Int): PdfPosition {
        require(degrees % 90 == 0)
        var result = this
        repeat(Math.floorMod(degrees, 360) / 90) {
            result = with(result) {
                copy(x = 1f - y, y = x, left = 1f - bottom, top = left, right = 1f - top, bottom = right)
            }
        }
        return result
    }
}

internal fun SQLiteDatabase.savePosition(book: Book, position: PdfPosition) = transaction {
    require(book.format == BookFormat.PDF && position.page <= book.pages)
    if (positionFor(book) == position) return@transaction
    advance(book, position.page, 0)
    with(position) {
        execSQL("""INSERT OR REPLACE INTO pdf_positions(book_id,revision,page,zoom,x,y,l,t,r,b,mode,gap)
            VALUES(?,?,?,?,?,?,?,?,?,?,?,?)""", arrayOf(book.id, book.revision, page, zoom, x, y,
            left, top, right, bottom, mode, gapAfterPagePx))
    }
}

internal fun SQLiteDatabase.positionFor(book: Book): PdfPosition? {
    if (book.readOnlyOriginal || book.format != BookFormat.PDF) return null
    return rawQuery("""SELECT p.page,p.zoom,p.x,p.y,p.l,p.t,p.r,p.b,p.mode,p.gap
        FROM pdf_positions p JOIN books b ON p.book_id=b.id AND p.revision=b.revision AND p.page=b.position
        WHERE p.book_id=? AND p.revision=?""", arrayOf(book.id, book.revision.toString())).use { c ->
        if (!c.moveToFirst()) null
        else try {
            PdfPosition(c.getInt(0), c.getFloat(1), c.getFloat(2), c.getFloat(3), c.getFloat(4),
                c.getFloat(5), c.getFloat(6), c.getFloat(7), c.getString(8), c.getFloat(9))
        } catch (_: IllegalArgumentException) { null }
    }
}

internal fun SQLiteDatabase.advance(book: Book, page: Int, offset: Int) {
    require(!book.readOnlyOriginal && offset >= 0 && page in 1..book.pages)
    compileStatement("""UPDATE books SET position=?1,text_offset=?2
        WHERE id=?3 AND revision=?4 AND pages>=?1 AND (position<>?1 OR text_offset<>?2)""").use {
        it.bindLong(1, page.toLong())
        it.bindLong(2, offset.toLong())
        it.bindString(3, book.id)
        it.bindLong(4, book.revision)
        if (it.executeUpdateDelete() == 0) {
            rawQuery("""SELECT 1 FROM books WHERE id=? AND revision=? AND pages>=?
                AND position=? AND text_offset=?""",
                arrayOf(book.id, book.revision.toString(), page.toString(), page.toString(), offset.toString())).use { row ->
                check(row.moveToFirst()) { "资料版本已更改，请重新打开" }
            }
        }
    }
}

internal fun File.sha256(checkAccess: (() -> Unit)? = null): String {
    val hash = MessageDigest.getInstance("SHA-256")
    inputStream().use { input ->
        val bytes = ByteArray(64 * 1024)
        while (true) {
            checkInterrupted()
            checkAccess?.invoke()
            val n = input.read(bytes)
            if (n < 0) break
            hash.update(bytes, 0, n)
        }
    }
    return hash.hex()
}

internal fun MessageDigest.hex(): String = digest().joinToString("") { "%02x".format(it) }

internal fun checkInterrupted() {
    if (Thread.currentThread().isInterrupted) throw InterruptedIOException("已取消")
}
