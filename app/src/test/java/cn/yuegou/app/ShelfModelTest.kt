package cn.yuegou.app

import cn.yuegou.storage.Book
import cn.yuegou.storage.BookSource
import org.junit.Assert.*
import org.junit.Test

class ShelfModelTest {
    private fun doc(id: String, name: String, modified: Long?) = ShelfDocument(id, Book(id, name, 2, 10, modifiedAt = modified), emptyList())

    @Test fun recentPreservesSuccessfulOpenOrderEvenForSameNames() {
        val books = listOf(Book("new", "same.pdf", 3, 8), Book("old", "same.pdf", 1, 5))
        val rows = shelfDocuments(books, emptyList(), { it.bookId }, false)
        assertEquals(listOf("new", "old"), orderDocuments(rows, ShelfSort.RECENT).map { it.key })
    }
    @Test fun sortsHaveStableDirectionAndUnknownModificationLast() {
        val docs = listOf(doc("1", "z", null), doc("2", "a", 300), doc("3", "m", 100))
        assertEquals(listOf("a", "m", "z"), orderDocuments(docs, ShelfSort.NAME_ASC).map { it.name })
        assertEquals(listOf("z", "m", "a"), orderDocuments(docs, ShelfSort.NAME_DESC).map { it.name })
        assertEquals(listOf("2", "3", "1"), orderDocuments(docs, ShelfSort.MODIFIED).map { it.key })
    }
    @Test fun folderCountsOnlyImmediateDescendantsInsideRequestedParent() {
        val paths = listOf("A", "A/reports", "A/reports/may", "A/report", "AB/reports", "", "B")
        assertEquals(mapOf("reports" to 2, "report" to 1), subfolders(paths, "A"))
        assertEquals(mapOf("A" to 4, "AB" to 1, "B" to 1), subfolders(paths, ""))
    }
    @Test fun aliasSearchWorksEvenWhenNoAuthorizedIndexIsAvailable() {
        val book = Book("a", "copy.pdf", 1, 2, sources = listOf(BookSource("content://docs/library/13", "annual report.pdf", null)))
        val row = ShelfDocument("a", book, emptyList()); assertTrue(row.matches("Annual")); assertTrue(row.matches("library")); assertFalse(row.matches("missing"))
    }
}
