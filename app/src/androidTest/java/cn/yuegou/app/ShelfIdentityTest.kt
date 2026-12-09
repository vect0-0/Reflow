package cn.yuegou.app

import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import cn.yuegou.storage.Book
import cn.yuegou.storage.IndexedPdf
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ShelfIdentityTest {
    private fun source(name: String, id: String, content: String? = null) = IndexedPdf(
        id, Uri.parse("content://test/document/$id"), Uri.parse("content://test/tree/1"), "授权根", name,
        "项目", null, null, false, false, content,
    )
    @Test fun mergedSourcesKeepIdentityAndUnreadNeverAppearInHistory() {
        val b = Book("sha", "same.pdf", 3, 9)
        val raw = source("same.pdf", "unread")
        val linked = source("same.pdf", "alias1", "sha")
        val alias = source("different.pdf", "alias2", "sha")
        val rows = shelfDocuments(listOf(b), listOf(raw, linked, alias), { it.bookId }, false)
        assertEquals(listOf("sha", "unread"), rows.map { it.key })
        assertEquals(listOf(b), rows.mapNotNull { it.book }); assertEquals(2, rows.first().sources.size)
        assertTrue(rows.first().matches("different")); assertTrue(rows.first().matches("项目"))
        val hidden = shelfDocuments(listOf(b), listOf(linked.copy(hidden = true)), { it.bookId }, false)
        assertEquals(b, hidden.single().book); assertTrue(hidden.single().sources.isEmpty())
    }
}
