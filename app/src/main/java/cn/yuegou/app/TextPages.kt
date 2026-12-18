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
    val pictures: Map<String, LocalPicture>
) {
    val cost = 320 + block.text.length * 2 + line.estimatedBytes + keywords.size * 32 +
        (mathGroup?.length ?: 0) * 2 + pictures.size * 256
}

internal fun TextBlock.project(format: BookFormat) = when {
    format == BookFormat.TXT || kind == TextKind.MATH -> ReadLine(text,continues=continues)
    kind == TextKind.CODE || kind == TextKind.FENCE || kind == TextKind.TABLE ->
        ReadLine(text,horizontal=true,continues=continues)
    else -> TextDocument.markdown(text,continues)
}

private val keyword = Regex("""\b(val|var|fun|def|return|if|else|for|while|class|in|int|void|public|private|const|let|new|true|false|null|from|import)\b""")
private val asset = Regex("assets/[a-zA-Z0-9_.-]+")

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

    /** IO worker only. Resolve the bounds before publishing, never on the first image frame. */
    fun load(page: Int): ParagraphModel {
        cached(page)?.let { return it }
        val block = source[page]
        val line = block.project(format)
        val keywords = if (block.kind == TextKind.CODE)
            keyword.findAll(line.text).map { it.range }.toList() else emptyList()
        val mathGroup = if (block.kind == TextKind.MATH && block.group > 0) buildString {
            for (p in block.group..minOf(source.size,block.group+64)) {
                val part = source[p]
                if (part.group != block.group || length > 1024) break
                if (p != block.group) append(' ')
                append(part.text)
            }
        }.trim() else null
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
        return ParagraphModel(block,line,keywords,mathGroup,images).also { models.put(page,it) }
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
