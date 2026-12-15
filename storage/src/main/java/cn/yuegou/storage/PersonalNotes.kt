package cn.yuegou.storage

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import java.util.UUID

/** Page/paragraph is one-based. Null means the original page was removed.
 * Offsets are a half-open range in the source page or paragraph. */
data class PersonalNote(
    val bookId: String,
    val page: Int?,
    val revision: Long,
    val body: String = "",
    val quote: String = "",
    val start: Int? = null,
    val end: Int? = null,
    val highlight: Boolean = false,
    val id: String = UUID.randomUUID().toString(),
    val version: Long = 0,
    val updated: Long = 0,
    val endPage: Int? = null
)

internal fun SQLiteDatabase.notesFor(bookId: String?): List<PersonalNote> {
    val filter = if (bookId == null) "" else "AND n.book_id=?"
    return rawQuery("""SELECT n.book_id,CASE WHEN n.revision=b.revision THEN n.page END,n.revision,
        n.body,n.quote,n.start,n.end,n.highlight,n.id,n.version,n.updated,
        CASE WHEN n.revision=b.revision THEN n.end_page END
        FROM personal_notes n JOIN books b ON b.id=n.book_id WHERE b.encrypted=0 $filter
        ORDER BY n.updated DESC,n.id""",bookId?.let { arrayOf(it) }).use { c ->
        buildList {
            while (c.moveToNext()) {
                add(PersonalNote(c.getString(0),if (c.isNull(1)) null else c.getInt(1),c.getLong(2),
                    c.getString(3),c.getString(4),if (c.isNull(5)) null else c.getInt(5),
                    if (c.isNull(6)) null else c.getInt(6),c.getInt(7) != 0,c.getString(8),c.getLong(9),c.getLong(10),
                    if (c.isNull(11)) null else c.getInt(11)))
            }
        }
    }
}

private const val CURRENT = "id=? AND book_id=? AND version=? AND revision=?"
private const val STALE = "笔记或资料版本已更改，请重新打开"
private fun PersonalNote.keys() = arrayOf(id,bookId,version.toString(),revision.toString())

internal fun SQLiteDatabase.commitNote(note: PersonalNote): PersonalNote = transaction {
    require(note.body.isNotBlank() || (note.highlight && note.start != null)) { "笔记不能为空" }
    require(note.body.length + note.quote.length <= 128 * 1024) { "笔记和引文过长" }
    require((note.start == null && note.end == null && note.endPage == null) ||
        (note.start != null && note.end != null && note.start >= 0 && note.end >= 0 &&
            (note.page == null || note.end > note.start || (note.endPage ?: note.page) > note.page))) { "选区无效" }
    rawQuery("SELECT pages,revision,encrypted,format FROM books WHERE id=?",arrayOf(note.bookId)).use { c ->
        check(c.moveToFirst() && c.getLong(1) == note.revision) { STALE }
        check(c.getInt(2) == 0) { "受保护资料不能保存个人笔记或引文" }
        require(if (note.page == null) note.version > 0 else note.page in 1..c.getInt(0)) { "笔记位置无效" }
        require(note.endPage == null || (note.page != null && c.getString(3) != "PDF" &&
            note.endPage in note.page..c.getInt(0))) { "笔记结束位置无效" }
    }
    val next = note.copy(version = note.version + 1, updated = System.currentTimeMillis())
    val values = ContentValues().apply {
        put("id", note.id)
        put("book_id", note.bookId)
        put("revision", note.revision)
        put("page", note.page)
        put("end_page", note.endPage)
        put("start", note.start)
        put("end", note.end)
        put("quote", note.quote)
        put("body", note.body)
        put("highlight", note.highlight)
        put("version", next.version)
        put("updated", next.updated)
    }
    if (note.version == 0L) insertOrThrow("personal_notes",null,values)
    else check(update("personal_notes",values,CURRENT,note.keys()) == 1) { STALE }
    next
}

internal fun SQLiteDatabase.removeNote(note: PersonalNote) {
    check(delete("personal_notes",CURRENT,note.keys()) == 1) { STALE }
}
