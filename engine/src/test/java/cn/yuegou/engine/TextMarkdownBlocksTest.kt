package cn.yuegou.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Block/inline extensions needed by the Markdown demo: quotes, callouts, lists, footnotes, HTML. */
class TextMarkdownBlocksTest {
    @Test fun nestedQuotesHideEveryMarkerAndKeepSourceCoordinates() {
        val first = TextDocument.markdown("> 第一层引用：知识来源于实践。")
        assertEquals("第一层引用：知识来源于实践。", first.text)
        assertEquals(1, first.quote)
        assertEquals(2, first.source(0))
        val third = TextDocument.markdown("> > > 第三层引用：理论需要实验验证。")
        assertEquals("第三层引用：理论需要实验验证。", third.text)
        assertEquals(3, third.quote)
        assertEquals(6, third.source(0))
        val blank = TextDocument.markdown("> >")
        assertEquals("", blank.text)
        assertEquals(2, blank.quote)
        assertEquals(3, blank.sourceStart)
    }

    @Test fun calloutHeadersAreRecognisedButBodyLinesAreResolvedByTheReader() {
        for ((text, kind) in listOf(
            "[!NOTE]" to CalloutKind.NOTE, "[!TIP]" to CalloutKind.TIP,
            "[!WARNING]" to CalloutKind.WARNING, "[!IMPORTANT]" to CalloutKind.IMPORTANT,
            "[!CAUTION]" to CalloutKind.CAUTION, "[!danger]" to CalloutKind.DANGER)) {
            val header = TextDocument.markdown("> $text")
            assertEquals("", header.text)
            assertEquals(1, header.quote)
            assertEquals(kind, header.callout)
            assertTrue(header.calloutHeader)
        }
        val body = TextDocument.markdown("> 这是一个普通说明。")
        assertEquals("这是一个普通说明。", body.text)
        assertEquals(1, body.quote)
        assertNull(body.callout)
        assertFalse(body.calloutHeader)
    }

    @Test fun bulletOrderedAndTaskListMarkersAreHiddenWithNesting() {
        val bullet = TextDocument.markdown("- \$x\$：输入数据")
        assertEquals("\$x\$：输入数据", bullet.text)
        assertEquals(1, bullet.bullet)
        assertTrue(bullet.list)
        assertEquals(2, bullet.source(0))
        val nested = TextDocument.markdown("   - 相似度搜索")
        assertEquals("相似度搜索", nested.text)
        assertEquals(2, nested.bullet)
        assertEquals(5, nested.source(0))
        val ordered = TextDocument.markdown("3. 向量数据库")
        assertEquals("3. 向量数据库", ordered.text)
        assertEquals(1, ordered.ordered)
        assertEquals(0, ordered.bullet)
        val checked = TextDocument.markdown("- [x] 理解向量与矩阵")
        assertEquals("理解向量与矩阵", checked.text)
        assertEquals(true, checked.task)
        assertEquals(1, checked.bullet)
        assertEquals(6, checked.source(0))
        val unchecked = TextDocument.markdown("- [ ] 理解反向传播")
        assertEquals("理解反向传播", unchecked.text)
        assertEquals(false, unchecked.task)
        // A line starting with emphasis is not a bullet.
        val emphasis = TextDocument.markdown("*关键词：数学*")
        assertEquals("关键词：数学", emphasis.text)
        assertEquals(0, emphasis.bullet)
        assertNull(emphasis.task)
    }

    @Test fun thematicBreakIsAStructureNotText() {
        for (source in listOf("---", "***", "___", " - - - ")) {
            val row = TextDocument.markdown(source)
            assertTrue(source, row.rule)
            assertEquals("", row.text)
        }
        assertFalse(TextDocument.markdown("a---b").rule)
        val escaped = TextDocument.markdown("\\*这段文本不会被渲染为斜体\\*")
        assertEquals("*这段文本不会被渲染为斜体*", escaped.text)
        assertTrue(escaped.marks.none { it.kind == InlineMark.Kind.ITALIC })
    }

    @Test fun footnoteReferencesAreSuperscriptLinksAndDefinitionsLoseTheirMarker() {
        val body = TextDocument.markdown("Transformer 是现代大语言模型的重要架构基础。[^1]")
        assertEquals("Transformer 是现代大语言模型的重要架构基础。1", body.text)
        val ref = body.marks.single { it.kind == InlineMark.Kind.FOOTNOTE }
        assertEquals("#^1", ref.url)
        assertEquals("1", body.text.substring(ref.start, ref.end))
        val source = "Transformer 是现代大语言模型的重要架构基础。[^1]"
        assertEquals(source.indexOf("[^1]") + 2, body.source(ref.start))
        val definition = TextDocument.markdown("[^1]: Vaswani et al., Attention Is All You Need, 2017.")
        assertEquals("Vaswani et al., Attention Is All You Need, 2017.", definition.text)
        assertEquals("1", definition.footnote)
        assertEquals(6, definition.source(0))
        // A code span that looks like a footnote reference is not converted.
        val code = TextDocument.markdown("`[^1]`")
        assertTrue(code.marks.none { it.kind == InlineMark.Kind.FOOTNOTE })
        assertEquals("[^1]", code.text)
    }

    @Test fun htmlSubAndSupBecomeRealScriptRuns() {
        val sub = TextDocument.markdown("HTML 下标：H<sub>2</sub>O")
        assertEquals("HTML 下标：H2O", sub.text)
        val lower = sub.marks.single { it.kind == InlineMark.Kind.SUB }
        assertEquals("2", sub.text.substring(lower.start, lower.end))
        val subSource = "HTML 下标：H<sub>2</sub>O"
        assertEquals(subSource.indexOf("2</sub>"), sub.source(lower.start))
        assertEquals(subSource.indexOf("O"), sub.source(lower.end))

        val supSource = "HTML 上标：E = mc<sup>2</sup>"
        val sup = TextDocument.markdown(supSource)
        assertEquals("HTML 上标：E = mc2", sup.text)
        val upper = sup.marks.single { it.kind == InlineMark.Kind.SUP }
        assertEquals("2", sup.text.substring(upper.start, upper.end))
        assertEquals(supSource.indexOf("2</sup>"), sup.source(upper.start))
        // Every visible character still maps back onto its original source position.
        for (i in sup.text.indices) assertEquals(sup.text[i], supSource[sup.source(i)])
        // Unknown raw HTML is left readable instead of disappearing.
        assertEquals("a <b>c</b>", TextDocument.markdown("a <b>c</b>").text)
    }

    @Test fun imageSyntaxIsHiddenButAltMapsAndDestinationIsPreserved() {
        val row = TextDocument.markdown("![示例图片](https://placehold.co/800x400/png)")
        assertEquals("示例图片", row.text)
        val image = row.marks.single { it.kind == InlineMark.Kind.IMAGE }
        assertEquals("https://placehold.co/800x400/png", image.url)
        assertEquals("示例图片", row.text.substring(image.start, image.end))
        assertEquals(2, row.source(0))
        assertEquals(4, row.text.length)
        assertEquals("示例图片", row.text)
        // An image without alt text keeps its mark so the reader still shows its picture.
        val bare = TextDocument.markdown("![](https://example.org/a.png)")
        assertEquals("", bare.text)
        val bareImage = bare.marks.single { it.kind == InlineMark.Kind.IMAGE }
        assertEquals("https://example.org/a.png", bareImage.url)
        assertEquals(0, bareImage.start)
        assertEquals(0, bareImage.end)
    }
}
