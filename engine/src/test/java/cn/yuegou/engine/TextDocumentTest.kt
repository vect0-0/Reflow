package cn.yuegou.engine

import org.junit.Assert.*
import org.junit.Test

class TextDocumentTest {
    @Test fun backticksAndEscapesCannotConsumeTheNextFormula() {
        val source = "示例 `\$`、`\$x\$`、\\\$5，**\$a*b*c\$** / \$y_i\$"
        val row = TextDocument.markdown(source)
        assertEquals("示例 \$、\$x\$、\$5，\$a*b*c\$ / \$y_i\$", row.text)
        assertEquals(listOf("\$a*b*c\$", "\$y_i\$"), row.marks.filter { it.kind == InlineMark.Kind.MATH }
            .map { row.text.substring(it.start,it.end) })
        assertFalse(row.marks.any { it.kind == InlineMark.Kind.ITALIC })
        assertEquals(2, row.marks.count { it.kind == InlineMark.Kind.CODE })
        assertEquals(1, row.marks.count { it.kind == InlineMark.Kind.BOLD })
        val doc = TextDocument(1) { row }
        val found = doc.search("a*b*c").single()
        assertEquals(source.indexOf("a*b*c"),found.start)
        assertEquals("a*b*c",doc.selection(found))
    }

    @Test fun markdownTableSourceExamplesRemainDistinctFromPreview() {
        val source = "| `~~直径~~` | ~~***直径***~~ | `\\*原文\\*` | \\*原文\\* | `` `pi` `` |"
        val row = TextDocument.markdown(source)
        assertEquals("| ~~直径~~ | 直径 | \\*原文\\* | *原文* | `pi` |",row.text)
        for (kind in listOf(InlineMark.Kind.STRIKE,InlineMark.Kind.BOLD,InlineMark.Kind.ITALIC)) {
            val mark = row.marks.single { it.kind == kind }
            assertEquals("直径",row.text.substring(mark.start,mark.end))
        }
        for (i in row.text.indices) {
            assertEquals(row.text[i],source[row.source(i)])
            assertEquals(i,row.display(row.source(i)))
        }
        assertEquals("下一行",TextDocument.markdown("下一行\\").text)
        assertEquals("分块\\",TextDocument.markdown("分块\\",continues=true).text)
        val rowWithMath = "| 分数 | `\$\\frac{a+b}{2}\$` | \$\\frac{a+b}{2}\$ |"
        val table = TextDocument.open(rowWithMath,true)[1]
        val math = table.marks.single { it.kind == InlineMark.Kind.MATH }
        assertEquals(rowWithMath.lastIndexOf("\$\\frac"),table.source(math.start))
        assertEquals("\$\\frac{a+b}{2}\$",table.text.substring(math.start, math.end))
        assertTrue(table.horizontal)
    }

    @Test fun linkLabelsKeepDestinationsAndSourceCoordinates() {
        val source = "看 [**参考**](https://example.org/a) 和 <https://example.org/b>。"
        val row = TextDocument.markdown(source)
        assertEquals("看 参考 和 https://example.org/b。",row.text)
        val links = row.marks.filter { it.kind == InlineMark.Kind.LINK }
        assertEquals(listOf("https://example.org/a","https://example.org/b"),links.map { it.url })
        assertEquals(listOf("参考","https://example.org/b"),links.map { row.text.substring(it.start,it.end) })
        val doc = TextDocument(1) { row }
        val found = doc.search("参考").single()
        assertEquals(source.indexOf("参考"),found.start)
        assertEquals("参考",doc.selection(found))
        assertTrue(TextDocument.markdown("`[^sample]`").marks.none { it.kind == InlineMark.Kind.LINK })
    }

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
        // Image syntax is hidden; only the alt text stays in the readable projection. The
        // (possibly remote) destination travels in the mark and is never fetched implicitly.
        assertEquals("a", markdown[2].text)
        val image = markdown[2].marks.single { it.kind == InlineMark.Kind.IMAGE }
        assertEquals("../ungranted.png", image.url)
        assertEquals("a", markdown[2].text.substring(image.start, image.end))
        assertEquals("", markdown[3].text)
        val remote = markdown[3].marks.single { it.kind == InlineMark.Kind.IMAGE }
        assertEquals("https://invalid.example/a", remote.url)
        assertTrue(markdown.search("ungranted").isEmpty())
        assertTrue(markdown.search("invalid").isEmpty())
        assertTrue(markdown.search("").isEmpty())
    }
}
