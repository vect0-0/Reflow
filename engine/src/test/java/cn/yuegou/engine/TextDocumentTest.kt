package cn.yuegou.engine

import org.junit.Assert.*
import org.junit.Test

class TextDocumentTest {
    @Test fun pausedMatchIteratorRetainsOverlapsAndDoesNotRevisitThePrefix() {
        val loaded = IntArray(2002)
        val doc = TextDocument(2002) { page ->
            loaded[page-1]++
            ReadLine("A",continues=page != 2002)
        }
        val iterator = doc.matches("aA").iterator()
        repeat(1000) { i -> assertEquals(TextLocation(i+1,0,1,i+2),iterator.next()) }
        doc.trim()
        repeat(1001) { i -> assertEquals(TextLocation(1001+i,0,1,1002+i),iterator.next()) }
        assertFalse(iterator.hasNext())
        assertTrue(loaded.all { it == 1 })
    }

    @Test fun spansLongLineFragmentsAndMapsInlineMarkdownBackToSource() {
        val rows = listOf(ReadLine("零甲",continues=true),ReadLine("乙丙"),TextDocument.markdown("## **丁**戊"))
        val doc = TextDocument(3) { rows[it-1] }
        assertEquals("丁戊",doc[3].text)
        assertEquals(5,doc[3].source(0))
        assertEquals(6,doc[3].source(1,true))
        assertEquals(8,doc[3].source(1))
        val cross = doc.search("甲乙丙\n丁").single()
        assertEquals(TextLocation(1,1,6,3),cross)
        assertEquals("甲乙丙\n丁",doc.selection(cross))
        assertEquals("丁戊",doc.selection(doc.search("丁戊").single()))
        assertEquals("甲乙",doc.selection(doc.search("甲乙").single()))
    }

    @Test fun incrementalAndCancellable() {
        var visited = 0
        val doc = TextDocument(200000) { visited++; ReadLine("AAAA") }
        assertEquals(3,doc.matches("AA").take(3).count())
        assertEquals(1,visited)
        assertThrows(InterruptedException::class.java) {
            doc.matches("no match") { if (visited > 20) throw InterruptedException() }.count()
        }
        assertEquals(21,visited)
    }
    @Test fun readsAfterHundredThousandLines() {
        val text = "ok\n".repeat(100_001) + "end"
        assertEquals("end", TextDocument.open(text,false)[100_002].text)
    }

    @Test fun markdownRetainsSourceCoordinatesAndRepeatedOccurrences() {
        val doc = TextDocument.open("# 对比延迟\n\n- hello C++ C++\n\n~~~kt\n  val x = 1\n~~~", true)
        assertEquals("对比延迟", doc[1].text)
        assertEquals(1, doc[1].heading)
        assertEquals(2, doc[1].sourceStart)
        assertEquals("  val x = 1", doc[6].text)
        assertTrue(doc[6].horizontal)
        assertTrue(doc[3].list)
        val hits = doc.search("c++")
        assertEquals(listOf(8, 12), hits.map { it.start })
        assertEquals("C++", doc.selection(3, 12, 15))
        assertNull(doc.selection(3, 12, 16))
    }

    @Test fun noMarkupOrResourceSubstitutionInTxtAndNoRemoteLoadsInMarkdown() {
        val input = "# abc\n![a](../ungranted.png)\n![](https://invalid.example/a)\n\n|a|b|\n|---|---|\n|1|2|"
        val plain = TextDocument.open(input, false)
        assertEquals(input.lines(), (1..plain.size).map { plain[it].text })
        val markdown = TextDocument.open(input, true)
        assertTrue(markdown[7].horizontal)
        assertTrue(markdown[2].text.contains("ungranted"))
        assertEquals(3, markdown.search("invalid").single().page)
        assertTrue(markdown.search("").isEmpty())
    }
}
