package cn.yuegou.app

import cn.yuegou.storage.Book
import cn.yuegou.storage.BookSource
import org.junit.Assert.*
import org.junit.Test

class ShelfModelTest {
    private fun doc(id: String, name: String, modified: Long?) = Book(id, name, 2, 10, modifiedAt = modified)

    @Test fun recentPreservesSuccessfulOpenOrderEvenForSameNames() {
        val books = listOf(Book("new", "same.pdf", 3, 8), Book("old", "same.pdf", 1, 5))
        val rows = books
        assertEquals(listOf("new", "old"), orderDocuments(rows, ShelfSort.RECENT).map { it.id })
    }
    @Test fun sortsHaveStableDirectionAndUnknownModificationLast() {
        val docs = listOf(doc("1", "z", null), doc("2", "a", 300), doc("3", "m", 100))
        assertEquals(listOf("a", "m", "z"), orderDocuments(docs, ShelfSort.NAME_ASC).map { it.name })
        assertEquals(listOf("z", "m", "a"), orderDocuments(docs, ShelfSort.NAME_DESC).map { it.name })
        assertEquals(listOf("2", "3", "1"), orderDocuments(docs, ShelfSort.MODIFIED).map { it.id })
    }
    @Test fun searchIncludesRecentAndPreservesFavoriteAndTopicFilters() {
        val b = Book("a","Lab",1,4,opened=3,topicIds=setOf("one","two"))
        val books = listOf(b)
        fun find(section: ShelfSection, term: String) =
            visibleBooks(books,books,section,setOf("a"),term,emptySet(),ShelfSort.RECENT)
        assertTrue(find(ShelfSection.RECENT,"").isEmpty())
        assertEquals(books,find(ShelfSection.RECENT,"lab"))
        assertEquals(books,find(ShelfSection.STARS,"lab"))
        assertTrue(find(ShelfSection.ALL,"lab").isEmpty())
    }
    @Test fun aliasSearchWorksEvenWhenNoAuthorizedIndexIsAvailable() {
        val book = Book("a", "copy.pdf", 1, 2, sources = listOf(BookSource("content://docs/library/13", "annual report.pdf", null)))
        fun match(q: String) = visibleBooks(listOf(book),emptyList(),ShelfSection.RECENT,emptySet(),q,emptySet(),ShelfSort.RECENT)
        assertEquals(listOf(book),match("Annual"))
        assertTrue(match("missing").isEmpty())
    }
}
