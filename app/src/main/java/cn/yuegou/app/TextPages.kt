package cn.yuegou.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import cn.yuegou.engine.ReadLine
import cn.yuegou.engine.ReaderMemory
import cn.yuegou.engine.TextDocument
import cn.yuegou.engine.TextLocation
import cn.yuegou.engine.InlineMark
import cn.yuegou.storage.BookFormat
import cn.yuegou.storage.TextBlock
import cn.yuegou.storage.TextIndex
import cn.yuegou.storage.TextKind
import kotlinx.coroutines.ensureActive
import java.io.File
import kotlin.coroutines.CoroutineContext

internal data class LocalPicture(val file: File, val width: Int, val height: Int)
internal data class ParagraphModel(
    val block: TextBlock,
    val line: ReadLine,
    val keywords: List<IntRange>,
    val mathGroup: String?,
    val pictures: Map<String, LocalPicture>,
    /** Last page of a `$$` block (or 0 when this row is not a block formula). */
    val mathEnd: Int = 0,
    /** True for every row inside a ```mermaid fence. */
    val mermaidGroup: Boolean = false,
    /** Full Mermaid source, only on the opening fence page. */
    val mermaid: String? = null,
    /** Info string of a code fence, only on the opening fence page. */
    val fenceLanguage: String = "",
    /** Page of the closing fence (or one past the last content page if it is missing). */
    val fenceEnd: Int = 0,
    /** GFM column alignment: 0 start, 1 center, 2 end. */
    val tableAlign: List<Int> = emptyList()
) {
    val cost = 320 + block.text.length * 2 + line.estimatedBytes + keywords.size * 32 +
        (mathGroup?.length ?: 0) * 2 + pictures.size * 256 + (mermaid?.length ?: 0) * 2 +
        fenceLanguage.length * 2 + 48
}

internal fun TextBlock.project(format: BookFormat) = when {
    format == BookFormat.TXT || kind == TextKind.MATH -> ReadLine(text,continues=continues)
    kind == TextKind.CODE || kind == TextKind.FENCE ->
        ReadLine(text,horizontal=true,continues=continues)
    // Table rows still need inline parsing: `$...$` cells and emphasis live inside them.
    kind == TextKind.TABLE -> TextDocument.markdown(text,continues).copy(horizontal=true)
    else -> TextDocument.markdown(text,continues)
}

private val keyword = Regex("""\b(package|import|from|type|struct|interface|func|range|defer|go|chan|map|select|switch|case|default|break|continue|fallthrough|string|bool|error|byte|rune|uint|float|float64|int64|int32|uint64|uint32|nil|None|True|False|and|or|not|is|lambda|yield|try|except|finally|raise|with|as|pass|elif|async|await|global|nonlocal|del|assert|echo|export|then|fi|done|do|esac|function|local|readonly|val|var|fun|def|return|if|else|for|while|class|in|int|void|public|private|const|let|new|true|false|null)\b""")
private val asset = Regex("assets/[a-zA-Z0-9_.-]+")

/** Language token after a ``` or ~~~ fence marker. */
private fun fenceInfo(text: String): String {
    val value = text.trimStart()
    var i = 0
    while (i < value.length && (value[i] == '`' || value[i] == '~')) i++
    return value.substring(i).trim().substringBefore(' ').substringBefore('\t').lowercase()
}

/** Column alignment flags from a GFM delimiter row such as `| :--- | :---: | ---: |`. */
private fun tableAlignments(row: String): List<Int> {
    val pieces = row.indices.filter { row[it] == '|' && (it == 0 || row[it-1] != '\\') }
    val edges = listOf(-1) + pieces + row.length
    val result = mutableListOf<Int>()
    for (cell in 1 until edges.size) {
        val start = edges[cell-1] + 1
        val end = edges[cell]
        if ((start == 0 || end == row.length) && row.substring(start,end).isBlank()) continue
        val raw = row.substring(start,end).trim()
        val left = raw.startsWith(":")
        val right = raw.endsWith(":")
        result += when {
            left && right -> 1
            right -> 2
            else -> 0
        }
    }
    return result
}

/** Lifetime is one validated book revision. Typography is applied separately by Compose. */
internal class TextPages(private val source: TextIndex, private val format: BookFormat, val file: File) {
    internal interface Observer {
        fun session(pages: TextPages)
        fun bitmap(bitmap: Bitmap)
    }
    companion object {
        @Volatile internal var observer: Observer? = null
    }

    private val models = object : LruCache<Int,ParagraphModel>(ReaderMemory.MODEL_BYTES) {
        override fun sizeOf(key: Int, value: ParagraphModel) = value.cost
    }
    val images = object : LruCache<Pair<File,Int>,Bitmap>(ReaderMemory.IMAGE_BYTES) {
        override fun sizeOf(key: Pair<File,Int>, value: Bitmap): Int {
            observer?.bitmap(value)
            return value.allocationByteCount
        }
    }
    val formulas = FormulaCache()
    internal val modelCacheBytes get() = models.size()

    init { observer?.session(this) }

    fun trim() {
        models.evictAll()
        images.evictAll()
        formulas.evictAll()
    }

    fun cached(page: Int): ParagraphModel? = models.get(page)

    /** Rows of a `> [!NOTE]` block do not carry their type themselves; recover it from above. */
    private fun withCallout(page: Int, line: ReadLine): ReadLine {
        var p = page - 1
        var steps = 0
        while (p >= 1 && steps < 64) {
            val block = source[p]
            if (block.kind != TextKind.QUOTE) break
            val previous = block.project(format)
            if (previous.callout != null) return line.copy(callout = previous.callout)
            p--
            steps++
        }
        return line
    }

    /** IO worker only. Resolve the bounds before publishing, never on the first image frame. */
    fun load(page: Int): ParagraphModel {
        cached(page)?.let { return it }
        val block = source[page]
        var line = block.project(format)
        val keywords = if (block.kind == TextKind.CODE)
            keyword.findAll(line.text).map { it.range }.toList() else emptyList()
        var mathEnd = 0
        val mathGroup = if (format != BookFormat.TXT && block.kind == TextKind.MATH && block.group > 0) buildString {
            for (p in block.group..minOf(source.size,block.group+64)) {
                val part = source[p]
                if (part.group != block.group || length > 1024) break
                mathEnd = p
                if (p != block.group) append(' ')
                append(part.text)
            }
        }.trim() else null
        var fenceLanguage = ""
        var fenceEnd = 0
        var mermaid: String? = null
        var mermaidGroup = false
        if (format != BookFormat.TXT && block.group > 0 &&
            (block.kind == TextKind.FENCE || block.kind == TextKind.CODE)) {
            val opening = source[block.group]
            if (opening.kind == TextKind.FENCE) {
                val language = fenceInfo(opening.text)
                mermaidGroup = language == "mermaid"
                if (mermaidGroup) {
                    var end = block.group
                    for (p in block.group + 1..minOf(source.size, block.group + 1024)) {
                        val part = source[p]
                        if (part.group != block.group) break
                        if (part.kind == TextKind.FENCE) { end = p; break }
                        end = p + 1
                    }
                    // Every row of the group carries fenceEnd: a search hit / note anchor on a
                    // code row must compare its page against the same end as the opening fence.
                    fenceEnd = end
                    if (block.kind == TextKind.FENCE && page == block.group) {
                        fenceLanguage = language
                        val code = StringBuilder()
                        for (p in page + 1 until minOf(end, source.size + 1)) {
                            if (code.length > 64 * 1024) break
                            val part = source[p]
                            if (part.group != block.group) break
                            code.append(part.text).append('\n')
                        }
                        mermaid = code.toString().trimEnd()
                    }
                } else if (block.kind == TextKind.FENCE && page == block.group) {
                    fenceLanguage = language
                }
            }
        }
        if (format != BookFormat.TXT && block.kind == TextKind.QUOTE && line.callout == null && line.quote > 0)
            line = withCallout(page, line)
        val tableAlign = if (format != BookFormat.TXT && block.kind == TextKind.TABLE &&
            block.group > 0 && block.group + 1 <= source.size) {
            val divider = source[block.group + 1]
            if (divider.kind == TextKind.TABLE && divider.group == block.group && divider.text.all { it in "-:| \t" })
                tableAlignments(divider.text) else emptyList()
        } else emptyList()
        val images = if (format != BookFormat.WEB) emptyMap() else buildMap {
            for (mark in line.marks) {
                val url = mark.url ?: continue
                if (mark.kind != InlineMark.Kind.IMAGE || !asset.matches(url) || ".." in url || url in this) continue
                val path = File(file.parentFile,url)
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(path.path,opts)
                put(url,LocalPicture(path,opts.outWidth,opts.outHeight))
            }
        }
        return ParagraphModel(block,line,keywords,mathGroup,images,mathEnd,mermaidGroup,mermaid,
            fenceLanguage,fenceEnd,tableAlign).also { models.put(page,it) }
    }

    fun prepare(first: Int, direction: Int, lines: Int, job: CoroutineContext, prefetch: Boolean) {
        var remaining = lines
        var page = first
        while (page in 1..source.size && remaining > 0 && (!prefetch || ReaderMemory.prefetchAllowed)) {
            job.ensureActive()
            val line = load(page).line
            remaining -= if (line.horizontal) 1 else 1 + line.text.length / 32
            page += direction
        }
    }
}

/** Point queries on sorted ranges; a long cross-page note never expands into thousands of entries. */
internal class TextHighlights(ranges: List<TextLocation> = emptyList()) {
    private val items = ranges.sortedBy { it.page }
    private val ends = IntArray(items.size)
    init {
        var end = 0
        for (i in items.indices) {
            end = maxOf(end,items[i].endPage)
            ends[i] = end
        }
    }
    fun on(page: Int): List<TextLocation> {
        if (items.isEmpty()) return emptyList()
        var lo = 0
        var hi = items.size
        while (lo < hi) {
            val m = (lo + hi) ushr 1
            if (items[m].page <= page) lo = m + 1 else hi = m
        }
        return buildList {
            var i = lo - 1
            while (i >= 0 && ends[i] >= page) {
                if (items[i].endPage >= page) add(items[i])
                i--
            }
        }
    }
}
