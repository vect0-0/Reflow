package cn.yuegou.app

import cn.yuegou.engine.TextLocation
import cn.yuegou.engine.InlineMark
import cn.yuegou.storage.BookFormat
import cn.yuegou.storage.TextBlock
import cn.yuegou.storage.TextKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TextPagesTest {
    @Test fun formulaSourceIsNotReparsedAsMarkdown() {
        val source = "x_i_j + a*b*c + \\{z\\}"
        val block = TextBlock(source,0,0,false,TextKind.MATH,1)
        val row = block.project(BookFormat.MARKDOWN)
        assertEquals(source,row.text)
        assertEquals(source.indexOf("z"),row.source(row.text.indexOf("z")))
    }

    @Test fun immersivePrefetchCoversTheWholeWindowAndKeepsTheRowBudget() {
        assertEquals(27, firstWindowLines(720, 1f))
        assertEquals(15, firstWindowLines(720, 2f))
        assertEquals(4, firstWindowLines(0, 1f))
        assertEquals(96, firstWindowLines(4096, .5f))
    }

    @Test fun formulaBudgetRejectsOversizeOrExhaustedRows() {
        val limit = 2 * 1024 * 1024
        assertEquals(true, formulaFits(1024,512,limit))
        assertEquals(false, formulaFits(4096,2048,limit))
        assertEquals(false, formulaFits(1024,512,limit - 1))
        assertEquals(false, formulaFits(Int.MAX_VALUE,512,limit))
        assertEquals(false, formulaFits(10,0,limit))
    }

    @Test fun lookupsMatchWholeBookFilteringWithoutExpandingRanges() {
        val notes = (1..50000).map { TextLocation(it,0,2,it+it%5) } + TextLocation(3,5,9,Int.MAX_VALUE)
        val index = TextHighlights(notes.reversed())
        for (page in listOf(1,2,3,4,11,25001,50000,50100,Int.MAX_VALUE))
            assertEquals(notes.filter { page in it.page..it.endPage }.toSet(),index.on(page).toSet())
    }

    @Test fun renderedAndSearchProjectionsKeepSourceOffsets() {
        val block = TextBlock("## **第一段**",0,0,false,TextKind.HEADING,0)
        for (format in listOf(BookFormat.MARKDOWN,BookFormat.WEB)) {
            val line = block.project(format)
            assertEquals("第一段",line.text)
            assertEquals(5,line.source(0))
            assertEquals(8,line.source(3,true))
            assertEquals(block.text,block.copy(kind=TextKind.CODE).project(format).text)
        }
        assertEquals(block.text,block.project(BookFormat.TXT).text)
    }

    @Test fun tableProjectionCarriesInlineMathAndKeepsSourceOffsets() {
        val source = "| Sigmoid | \$\\frac{1}{1+e^{-x}}\$ | \$(0,1)\$ |"
        val block = TextBlock(source,0,0,false,TextKind.TABLE,175)
        for (format in listOf(BookFormat.MARKDOWN,BookFormat.WEB)) {
            val line = block.project(format)
            assertEquals(source,line.text)
            assertTrue(line.horizontal)
            val math = line.marks.filter { it.kind == InlineMark.Kind.MATH }
            assertEquals(listOf("\$\\frac{1}{1+e^{-x}}\$","\$(0,1)\$"),
                math.map { line.text.substring(it.start,it.end) })
            for (mark in math) assertEquals(source.indexOf(line.text.substring(mark.start,mark.end)),line.source(mark.start))
        }
        // TXT never gains markdown marks.
        assertEquals(source,block.project(BookFormat.TXT).text)
        assertTrue(block.project(BookFormat.TXT).marks.isEmpty())
    }
}
