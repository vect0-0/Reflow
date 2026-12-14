package cn.yuegou.engine

import org.commonmark.ext.gfm.tables.TableBlock
import org.commonmark.ext.gfm.tables.TablesExtension
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.Heading
import org.commonmark.node.IndentedCodeBlock
import org.commonmark.node.ListItem
import org.commonmark.node.Node
import org.commonmark.parser.IncludeSourceSpans
import org.commonmark.parser.Parser

/** Page is the original LF-normalized source line. All offsets are UTF-16, end exclusive. */
data class TextLocation(val page: Int, val start: Int = 0, val end: Int = start)

data class ReadLine(
    val text: String,
    val sourceStart: Int = 0,
    val heading: Int = 0,
    val list: Boolean = false,
    val horizontal: Boolean = false,
)

/** Immutable, offline document. No HTML renderer, file resolution, or URI handlers. */
class TextDocument private constructor(private val lines: List<ReadLine>) {
    val size: Int get() = lines.size
    operator fun get(page: Int): ReadLine = lines[page - 1]

    fun selection(page: Int, start: Int, end: Int): String? {
        val line = lines.getOrNull(page - 1) ?: return null
        if (start < line.sourceStart || end <= start || end - line.sourceStart > line.text.length) return null
        return line.text.substring(start - line.sourceStart, end - line.sourceStart)
    }

    fun search(query: String, limit: Int = 1000): List<TextLocation> = buildList {
        if (query.isEmpty() || limit < 1) return@buildList
        for ((index, line) in lines.withIndex()) {
            var from = 0
            while (from < line.text.length) {
                val found = line.text.indexOf(query, from, ignoreCase = true)
                if (found < 0) break
                from = found + query.length
                add(TextLocation(index + 1, line.sourceStart + found, line.sourceStart + from))
                if (size == limit) return@buildList
            }
        }
    }

    companion object {
        private val parser by lazy {
            Parser.builder().extensions(listOf(TablesExtension.create()))
                .includeSourceSpans(IncludeSourceSpans.BLOCKS).build()
        }
        private val prefix = Regex("""^ {0,3}#{1,6}(?:[ \t]+|$)""")

        fun open(source: String, markdown: Boolean): TextDocument {
            // Bound line-list growth independently of the file-size cap.
            require(source.count { it == '\n' } < 100_000) { "文本超过 10 万段，无法完整排版" }
            val lines = source.lineSequence().map { ReadLine(it) }.toMutableList()
            if (markdown) {
                val root = parser.parse(source)
                val pending = ArrayDeque<Node>()
                pending.add(root)
                while (pending.isNotEmpty()) {
                    val block = pending.removeLast()
                    when (block) {
                        is Heading -> block.sourceSpans.firstOrNull()?.let {
                            val line = lines[it.lineIndex]
                            val offset = prefix.find(line.text)?.value?.length ?: 0
                            lines[it.lineIndex] = line.copy(text = line.text.drop(offset),
                                sourceStart = offset, heading = block.level)
                        }
                        is ListItem -> block.sourceSpans.firstOrNull()?.let {
                            lines[it.lineIndex] = lines[it.lineIndex].copy(list = true)
                        }
                        is TableBlock, is FencedCodeBlock, is IndentedCodeBlock ->
                            for (span in block.sourceSpans) {
                                lines[span.lineIndex] = lines[span.lineIndex].copy(horizontal = true)
                            }
                    }
                    var child = block.firstChild
                    while (child != null) {
                        if (child is org.commonmark.node.Block) pending.add(child)
                        child = child.next
                    }
                }
            }
            return TextDocument(lines)
        }
    }
}
