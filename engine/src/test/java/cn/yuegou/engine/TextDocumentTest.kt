package cn.yuegou.engine

import org.junit.Assert.*
import org.junit.Test

class TextDocumentTest {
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
