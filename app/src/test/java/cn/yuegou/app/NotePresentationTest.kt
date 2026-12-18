package cn.yuegou.app

import cn.yuegou.storage.Book
import cn.yuegou.storage.PersonalNote
import cn.yuegou.storage.Topic
import org.junit.Assert.*
import org.junit.Test

class NotePresentationTest {
    private val book = Book("a", "研究记录", 1, 9, topicIds = setOf("topic"))
    private val note = PersonalNote("a", 7, 0, "和上次对比", "原句", version = 1)

    @Test fun clipboardSeparatesPersonalTextFromSourcedExcerptAndRejectsProtectedContent() {
        assertEquals(note.body, noteClipboard(book, note, false))
        val excerpt = requireNotNull(noteClipboard(book, note, true))
        assertTrue(excerpt.contains("原句"))
        assertTrue(excerpt.contains("研究记录"))
        assertTrue(excerpt.contains("第 7 页"))
        assertNull(noteClipboard(book.copy(encrypted = true), note, true))
        assertNull(noteClipboard(book, note.copy(bookId = "other"), true))
        assertNull(noteClipboard(book, note.copy(body = "", highlight = true), false))
    }

    @Test fun countUsesTheCurrentSearchAndOnlyPermittedSources() {
        val protected = book.copy(id = "b", encrypted = true)
        val grouped = mapOf("a" to listOf(note, note.copy(id = "two", body = "", highlight = true)),
            "b" to listOf(note.copy(bookId = "b", id = "private")))
        fun count(filter: NoteFilter, term: String) =
            countNotes(filter, grouped, listOf(book,protected), listOf(Topic("topic","课题")),term)
        assertEquals(2, count(NoteFilter(),"课题"))
        assertEquals(1, count(NoteFilter(bookId = "a"),"对比"))
        assertEquals(1, count(NoteFilter(kind = NoteKind.HIGHLIGHT),"原句"))
        assertEquals(0, count(NoteFilter(kind = NoteKind.HIGHLIGHT),"对比"))
        assertEquals(0, count(NoteFilter(topicId = "missing"),""))
    }
}
