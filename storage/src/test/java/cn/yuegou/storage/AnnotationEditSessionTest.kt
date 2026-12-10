package cn.yuegou.storage

import org.junit.Assert.*
import org.junit.Test

class AnnotationEditSessionTest {
    private val s = AnnotationEditSession()
    private val one = TextAnnotation("a", 1, 0, 2, "ab", emptyList(), null, 1, 2, 7)
    private val two = one.copy(id = "b", page = 2, body = "原文", color = null, kind = "discussion")

    @Test fun revertAllFieldsIsCleanEvenAfterRepeatedEditsWithStaleUiItem() {
        s.setColor(one, 7); assertFalse(s.isDirty)
        s.setColor(one, 8); s.setBody(two, "草稿"); s.setColor(one, 7)
        assertEquals("草稿", s.page(2, listOf(two)).single().body)
        s.setBody(two, "原文")
        assertFalse(s.isDirty); assertEquals(one, s.page(1, listOf(one)).single())
        assertThrows(IllegalArgumentException::class.java) { s.setBody(one, "不可合并") }
        assertFalse(s.isDirty)
    }

    @Test fun transientAddEditDeleteNeverProducesPersistedDelete() {
        val draft = s.add(1, 0, 1, "x", emptyList(), "讨论", author = "甲")
        s.setColor(draft, 9); s.setBody(draft, "笔记")
        val diff = s.diff().single(); assertNull(diff.before); assertEquals(9, diff.after!!.color)
        s.remove(draft); assertFalse(s.isDirty); assertTrue(s.page(1, emptyList()).isEmpty())
        assertEquals("笔记", diff.after!!.body); assertEquals("甲",diff.after!!.author)
    }

    @Test fun pageOverlayIsStableAcrossNavigationAndClearRestoresPersistedRows() {
        s.setColor(one, 8); s.remove(one); s.setColor(one, 9)
        val draft = s.add(2, 1, 2, "x", emptyList()); s.setColor(two, 3)
        assertTrue(s.page(1, listOf(one)).isEmpty())
        assertEquals(listOf(two.id, draft.id), s.page(2, listOf(two)).map { it.id })
        val deletion = s.diff().single { it.before?.id == one.id }; assertEquals(one, deletion.before); assertNull(deletion.after)
        s.clear(); assertEquals(listOf(one), s.page(1, listOf(one))); assertEquals(listOf(two), s.page(2, listOf(two)))
    }
}
