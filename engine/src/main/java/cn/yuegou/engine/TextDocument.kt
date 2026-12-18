package cn.yuegou.engine

import org.commonmark.node.Code
import org.commonmark.node.CustomNode
import org.commonmark.node.Emphasis
import org.commonmark.node.HtmlInline
import org.commonmark.node.Image
import org.commonmark.node.Link
import org.commonmark.node.ListItem
import org.commonmark.node.Node
import org.commonmark.node.Nodes
import org.commonmark.node.SourceSpans
import org.commonmark.node.StrongEmphasis
import org.commonmark.node.Text
import org.commonmark.parser.IncludeSourceSpans
import org.commonmark.parser.Parser
import org.commonmark.parser.beta.InlineContentParser
import org.commonmark.parser.beta.InlineContentParserFactory
import org.commonmark.parser.beta.ParsedInline
import org.commonmark.parser.delimiter.DelimiterProcessor
import org.commonmark.parser.delimiter.DelimiterRun

/** Page is the original LF-normalized source line. All offsets are UTF-16, end exclusive. */
data class TextLocation(val page: Int, val start: Int = 0, val end: Int = start, val endPage: Int = page)

data class InlineMark(val start: Int, val end: Int, val kind: Kind, val url: String? = null) {
    enum class Kind { BOLD, ITALIC, CODE, IMAGE, LINK, MATH, STRIKE, FOOTNOTE, SUB, SUP }
}

/** GFM-style blockquote callouts recognised by [TextDocument.markdown]. */
enum class CalloutKind { NOTE, TIP, WARNING, IMPORTANT, CAUTION, DANGER }

private class MathSpan : CustomNode()
private class StrikeSpan : CustomNode()

// Parse in CommonMark's token stream: backticks and escapes own their contents,
// and TeX operators must never become emphasis delimiters.
private object MathParser : InlineContentParserFactory {
    override fun getTriggerCharacters() = setOf('$')
    override fun create() = InlineContentParser { state ->
        val input = state.scanner()
        val width = input.matchMultiple('$')
        if (width !in 1..2) return@InlineContentParser ParsedInline.none()
        while (input.hasNext()) {
            when (input.peek()) {
                '`' -> break
                '\\' -> {
                    input.next()
                    if (input.hasNext()) input.next()
                }
                '$' -> {
                    if (input.matchMultiple('$') == width)
                        return@InlineContentParser ParsedInline.of(MathSpan(), input.position())
                    break
                }
                else -> input.next()
            }
        }
        ParsedInline.none()
    }
}

private object StrikeDelimiter : DelimiterProcessor {
    override fun getOpeningCharacter() = '~'
    override fun getClosingCharacter() = '~'
    override fun getMinLength() = 2
    override fun process(opening: DelimiterRun, closing: DelimiterRun): Int {
        if (opening.length() != 2 || closing.length() != 2) return 0
        val strike = StrikeSpan()
        val spans = SourceSpans.empty()
        spans.addAllFrom(opening.getOpeners(2))
        for (child in Nodes.between(opening.opener, closing.closer)) {
            spans.addAll(child.sourceSpans)
            strike.appendChild(child)
        }
        spans.addAllFrom(closing.getClosers(2))
        strike.sourceSpans = spans.sourceSpans
        opening.opener.insertAfter(strike)
        return 2
    }
}

data class ReadLine(
    val text: String,
    val sourceStart: Int = 0,
    val heading: Int = 0,
    val list: Boolean = false,
    val horizontal: Boolean = false,
    val continues: Boolean = false,
    val marks: List<InlineMark> = emptyList(),
    private val offsets: IntArray? = null,
    /** Number of leading blockquote markers (1 for `>`, 2 for `> >`, ...). */
    val quote: Int = 0,
    /** A thematic break; [text] is empty and the reader draws a divider. */
    val rule: Boolean = false,
    /** Unordered-list nesting level when the bullet marker is hidden (0 otherwise). */
    val bullet: Int = 0,
    /** Ordered-list nesting level; the number itself stays visible in [text]. */
    val ordered: Int = 0,
    /** GFM task-list state after the hidden bullet; null when the item is not a task. */
    val task: Boolean? = null,
    /** Callout type for header/body lines inside a `> [!NOTE]` block. */
    val callout: CalloutKind? = null,
    val calloutHeader: Boolean = false,
    /** Label of a footnote definition line; its `[^label]:` prefix is hidden. */
    val footnote: String? = null
) {
    val estimatedBytes: Int get() = 104 + text.length * 2 + (offsets?.size ?: 0) * 4 +
        marks.sumOf { 48 + (it.url?.length ?: 0) * 2 } + (footnote?.length ?: 0) * 2

    fun source(index: Int, end: Boolean = false): Int {
        if (offsets == null) return sourceStart + index
        return if (index == text.length || end && index > 0) offsets[index - 1] + 1 else offsets[index]
    }

    fun display(offset: Int): Int {
        if (offsets == null) return (offset - sourceStart).coerceIn(0,text.length)
        val i = offsets.binarySearch(offset)
        return if (i < 0) -i - 1 else i
    }
}

/** Resolves display fragments lazily. Only recent layout input is retained. */
class TextDocument(val size: Int, private val load: (Int) -> ReadLine) {
    private val recent = LinkedHashMap<Int,ReadLine>(64,0.75f,true)
    private var bytes = 0

    fun trim() = synchronized(recent) {
        recent.clear()
        bytes = 0
    }
    operator fun get(page: Int): ReadLine {
        require(page in 1..size)
        synchronized(recent) { recent[page]?.let { return it } }
        val line = load(page)
        synchronized(recent) {
            bytes -= recent.put(page,line)?.estimatedBytes ?: 0
            bytes += line.estimatedBytes
            while (bytes > 512 * 1024) bytes -= recent.remove(recent.keys.first())!!.estimatedBytes
        }
        return line
    }

    fun selection(page: Int, start: Int, end: Int): String? = selection(TextLocation(page,start,end))

    fun selection(range: TextLocation): String? {
        if (range.page !in 1..size || range.endPage !in range.page..size) return null
        val result = StringBuilder()
        for (p in range.page..range.endPage) {
            val l = get(p)
            val from = if (p == range.page) l.display(range.start) else 0
            val to = if (p == range.endPage) l.display(range.end) else l.text.length
            if (from > to || p == range.page && l.source(from) != range.start ||
                p == range.endPage && l.source(to,true) != range.end) return null
            result.append(l.text,from,to)
            if (p < range.endPage && !l.continues) result.append('\n')
            require(result.length <= 128 * 1024) { "选文过长，请分段选取" }
        }
        return result.toString().ifEmpty { null }
    }

    fun search(query: String, limit: Int = 1000): List<TextLocation> = matches(query).take(limit.coerceAtLeast(0)).toList()

    // KMP retains just enough coordinates for a match straddling any number of fragments.
    fun matches(query: String, check: () -> Unit = {}): Sequence<TextLocation> = sequence {
        if (query.isEmpty()) return@sequence
        val needle = query.replace("\r\n","\n").replace('\r','\n')
        val pages = IntArray(needle.length)
        val starts = IntArray(needle.length)
        val prefix = IntArray(needle.length)
        var matched = 0
        for (i in 1 until needle.length) {
            while (matched > 0 && !needle[i].equals(needle[matched], true)) matched = prefix[matched - 1]
            if (needle[i].equals(needle[matched], true)) matched++
            prefix[i] = matched
        }
        matched = 0
        var index = 0
        for (page in 1..size) {
            check()
            val line = get(page)
            val length = line.text.length
            for (i in 0 until length + if (!line.continues && page < size) 1 else 0) {
                val c = if (i == length) '\n' else line.text[i]
                pages[index] = page
                starts[index] = line.source(i)
                index = (index + 1) % needle.length
                while (matched > 0 && !c.equals(needle[matched], true)) matched = prefix[matched-1]
                if (c.equals(needle[matched],true)) matched++
                if (matched == needle.length) {
                    yield(if (i == length) TextLocation(pages[index],starts[index],get(page+1).sourceStart,page+1)
                        else TextLocation(pages[index],starts[index],line.source(i+1,true),page))
                    matched = prefix[matched-1]
                }
            }
        }
    }

    companion object {
        private val parser by lazy {
            Parser.builder().includeSourceSpans(IncludeSourceSpans.BLOCKS_AND_INLINES)
                .customInlineContentParserFactory(MathParser)
                .customDelimiterProcessor(StrikeDelimiter)
                .build()
        }
        private val prefix = Regex("""^ {0,3}#{1,6}(?:[ \t]+|$)""")
        private val footnotes = Regex("""\[\^([^\]]+)](?!:)""")
        private val literalKinds = setOf(InlineMark.Kind.CODE, InlineMark.Kind.MATH, InlineMark.Kind.LINK, InlineMark.Kind.IMAGE)
        private val thematic = Regex("""^ {0,3}([-*_])(?:[ \t]*\1){2,}[ \t]*$""")
        private val calloutMark = Regex("""^\[!(NOTE|TIP|WARNING|IMPORTANT|CAUTION|DANGER)][ \t]*$""", RegexOption.IGNORE_CASE)
        private val footnoteDefinition = Regex("""^ {0,3}\[\^([^\]]+)]:[ \t]*""")
        private val bulletMarker = Regex("""^( *)([-+*])([ \t]+)""")
        private val orderedMarker = Regex("""^( *)(\d{1,9})([.)])([ \t]+)""")
        private val taskMarker = Regex("""^\[([ xX])](?:[ \t]+|$)""")
        private val htmlTag = Regex("""^<\s*(/?)\s*(sub|sup)\s*>$""", RegexOption.IGNORE_CASE)

        fun markdown(source: String, continues: Boolean = false): ReadLine {
            // Quote markers are structural: remove every leading `>` level before inline parsing.
            var quote = 0
            var afterQuote = 0
            while (true) {
                var i = afterQuote
                while (i < source.length && i - afterQuote < 4 && source[i] == ' ') i++
                if (i < source.length && i - afterQuote <= 3 && source[i] == '>') {
                    i++
                    if (i < source.length && (source[i] == ' ' || source[i] == '\t')) i++
                    quote++
                    afterQuote = i
                } else break
            }
            val prefixSize = if (quote == 0) prefix.find(source)?.value?.length ?: 0 else 0
            val level = if (prefixSize > 0) source.take(prefixSize).count { it == '#' } else 0
            val start = if (quote > 0) afterQuote else prefixSize
            val content = source.substring(start)
            val hidden = BooleanArray(source.length) { it < start }
            if (quote > 0 && level == 0) {
                calloutMark.matchEntire(content)?.let { match ->
                    return ReadLine("", start, quote = quote, continues = continues,
                        callout = CalloutKind.valueOf(match.groupValues[1].uppercase()), calloutHeader = true)
                }
            }
            if (level == 0 && thematic.matches(content))
                return ReadLine("", start, quote = quote, rule = true, continues = continues)

            var cursor = start
            var footnote: String? = null
            if (quote == 0 && level == 0) {
                footnoteDefinition.find(content)?.let { match ->
                    footnote = match.groupValues[1]
                    cursor = start + match.range.last + 1
                    hidden.fill(true, start, cursor)
                }
            }
            var bullet = 0
            var ordered = 0
            var task: Boolean? = null
            if (footnote == null && level == 0) {
                val tail = source.substring(cursor)
                val bulletMatch = bulletMarker.find(tail)
                if (bulletMatch != null && bulletMatch.range.first == 0) {
                    val indent = bulletMatch.groupValues[1].length
                    bullet = 1 + (indent + 1) / 3
                    var end = cursor + bulletMatch.range.last + 1
                    val taskMatch = taskMarker.find(source.substring(end))
                    if (taskMatch != null && taskMatch.range.first == 0) {
                        task = taskMatch.groupValues[1] != " "
                        end += taskMatch.range.last + 1
                    }
                    hidden.fill(true, cursor, end)
                    cursor = end
                } else {
                    val orderedMatch = orderedMarker.find(tail)
                    if (orderedMatch != null && orderedMatch.range.first == 0) {
                        val indent = orderedMatch.groupValues[1].length
                        ordered = 1 + (indent + 1) / 3
                        hidden.fill(true, cursor, cursor + indent)
                        cursor += indent
                    }
                }
            }
            val raw = source.substring(cursor)
            if (raw.none { it in "*_[`$~<\\" } && raw.firstOrNull() !in listOf('-', '+') &&
                raw.firstOrNull()?.isDigit() != true)
                return ReadLine(raw, cursor, level, bullet > 0 || ordered > 0, continues = continues,
                    quote = quote, bullet = bullet, ordered = ordered, task = task, footnote = footnote)

            val styles = mutableListOf<InlineMark>()
            var list = bullet > 0 || ordered > 0
            val htmlOpen = mutableListOf<Pair<String, Int>>()
            val nodes = ArrayDeque<Node>()
            nodes.add(parser.parse(source))
            while (nodes.isNotEmpty()) {
                val block = nodes.removeLast()
                if (block is ListItem) list = true
                val span = block.sourceSpans.firstOrNull()
                if (span != null) {
                    val a = span.columnIndex
                    val b = a + span.length
                    fun wrap(n: Int, type: InlineMark.Kind) {
                        if (b - a <= 2*n) return
                        hidden.fill(true,a,a+n)
                        hidden.fill(true,b-n,b)
                        styles.add(InlineMark(a+n,b-n,type))
                    }
                    when (block) {
                        is StrongEmphasis -> wrap(2,InlineMark.Kind.BOLD)
                        is Emphasis -> wrap(1,InlineMark.Kind.ITALIC)
                        is StrikeSpan -> wrap(2,InlineMark.Kind.STRIKE)
                        is MathSpan -> styles.add(InlineMark(a,b,InlineMark.Kind.MATH))
                        is Code -> wrap((b - a - block.literal.length) / 2,InlineMark.Kind.CODE)
                        is Image -> {
                            val open = if (a < b && source[a] == '!') a + 1 else a
                            val altStart = (open + 1).coerceAtMost(b)
                            var i = altStart
                            var depth = 0
                            while (i < b) {
                                val c = source[i]
                                if (c == '\\' && i + 1 < b) { i += 2; continue }
                                if (c == '[') depth++
                                else if (c == ']') { if (depth == 0) break; depth-- }
                                i++
                            }
                            val altEnd = i.coerceIn(altStart, b)
                            hidden.fill(true, a, altStart)
                            hidden.fill(true, altEnd, b)
                            styles.add(InlineMark(altStart, altEnd, InlineMark.Kind.IMAGE, block.destination))
                        }
                        is Link -> {
                            val end = if (source[a] == '<') b - 1 else
                                block.lastChild?.sourceSpans?.lastOrNull()?.let { it.columnIndex + it.length }
                            if (end != null && end in a+2 until b && (source[end] == ']' || source[end] == '>')) {
                                hidden[a] = true
                                hidden.fill(true,end,b)
                            }
                            styles.add(InlineMark(a,b,InlineMark.Kind.LINK,block.destination))
                        }
                        is HtmlInline -> {
                            val tag = htmlTag.matchEntire(block.literal)
                            if (tag != null) {
                                val name = tag.groupValues[2].lowercase()
                                if (tag.groupValues[1].isEmpty()) {
                                    htmlOpen.add(name to b)
                                    hidden.fill(true, a, b)
                                } else {
                                    val index = htmlOpen.indexOfLast { it.first == name }
                                    if (index >= 0) {
                                        val openEnd = htmlOpen.removeAt(index).second
                                        hidden.fill(true, a, b)
                                        styles.add(InlineMark(openEnd, a,
                                            if (name == "sub") InlineMark.Kind.SUB else InlineMark.Kind.SUP))
                                    }
                                }
                            }
                        }
                        is Text -> {
                            var i = a
                            while (i < b) {
                                if (source[i] == '\\' && i == source.lastIndex && !continues) hidden[i] = true
                                else if (source[i] == '\\' && i+1 < b && source[i+1] in '!'..'~' &&
                                    !source[i+1].isLetterOrDigit()) {
                                    hidden[i] = true
                                    i++
                                }
                                i++
                            }
                        }
                    }
                }
                var child = block.lastChild
                while (child != null) {
                    nodes.add(child)
                    child = child.previous
                }
            }
            for (m in footnotes.findAll(source)) {
                if (m.range.first > 0 && hidden[m.range.first - 1] && source[m.range.first - 1] == '\\') continue
                if (styles.any { m.range.first in it.start until it.end && it.kind in literalKinds }) continue
                if (hidden[m.range.first] || hidden[m.range.last]) continue
                hidden[m.range.first] = true
                hidden[m.range.first + 1] = true
                hidden[m.range.last] = true
                styles.add(InlineMark(m.range.first + 2, m.range.last, InlineMark.Kind.FOOTNOTE, "#^" + m.groupValues[1]))
            }
            val offsets = source.indices.filterNot { hidden[it] }.toIntArray()
            val text = buildString { for (i in offsets) append(source[i]) }
            val line = ReadLine(text, offsets.firstOrNull() ?: cursor, level, list, continues = continues,
                offsets = offsets.takeIf { it.isNotEmpty() }, quote = quote, bullet = bullet, ordered = ordered,
                task = task, footnote = footnote)
            return line.copy(marks=styles.map { it.copy(start=line.display(it.start),end=line.display(it.end)) })
        }

        /** Small inline strings only. Book readers supply a random-access loader instead. */
        fun open(source: String, markdown: Boolean): TextDocument {
            val lines = source.lines()
            var fence = false
            val code = BooleanArray(lines.size) { i ->
                val row = lines[i].trimStart()
                val marker = row.startsWith("~~~") || row.startsWith("```")
                if (marker) fence = !fence
                marker || fence
            }
            return TextDocument(lines.size) { page ->
                val line = lines[page-1]
                when {
                    !markdown -> ReadLine(line)
                    code[page-1] -> ReadLine(line,horizontal=true)
                    line.trimStart().startsWith('|') -> markdown(line).copy(horizontal=true)
                    else -> markdown(line)
                }
            }
        }
    }
}
