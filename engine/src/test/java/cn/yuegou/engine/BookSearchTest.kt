package cn.yuegou.engine

import java.io.IOException
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Test

class BookSearchTest {
    @Test fun skipsUnreadableMiddlePageAndReturnsLastMatch() {
        val r=searchPages(1..3,"报告",{}) { _, n -> if(n==2) throw IOException(); ContentPage(n,"报告", emptyList(), emptyList()) }
        assertEquals(listOf(1,3),r.hits.map { it.page }); assertEquals(1,r.failedPages); assertTrue(r.hasText)
    }
    @Test fun capsResultsAndPropagatesCancellation() {
        var visited=0
        val r=searchPages(1..10,"a",{}) { _,n -> visited++; ContentPage(n,"a".repeat(50), emptyList(),emptyList()) }; assertEquals(100,r.hits.size); assertEquals(2,visited)
        assertThrows(CancellationException::class.java) { searchPages(1..2,"a",{}) { _,_ -> throw CancellationException() } }
    }
}
