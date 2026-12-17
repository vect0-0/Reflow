package cn.yuegou.engine

import java.net.URI

/** Fraction of the displayed, rotated CropBox, top-left origin, right/down positive. */
data class ContentRect(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    fun contains(x: Float, y: Float) = x in left..right && y in top..bottom
}

/** PDF default user space (including the CropBox offset) ↔ rotated top-left display fractions. */
internal class CropGeometry(val left: Float, val bottom: Float, val width: Float, val height: Float, rotation: Int) {
    private val angle = Math.floorMod(rotation, 360)

    fun display(x: Float, y: Float): Pair<Float, Float> {
        val u = (x - left) / width
        val v = (y - bottom) / height
        return when (angle) { 90 -> v to u; 180 -> 1-u to v; 270 -> 1-v to 1-u; else -> u to 1-v }
    }

    fun user(x: Float, y: Float): Pair<Float, Float> {
        val (u,v) = when (angle) { 90 -> y to x; 180 -> 1-x to y; 270 -> 1-y to 1-x; else -> x to 1-y }
        return left + u * width to bottom + v * height
    }

    fun rect(x1: Float, y1: Float, x2: Float, y2: Float): ContentRect? {
        if (width <= 0 || height <= 0) return null
        val (x,y) = display(x1,y1); val (a,b) = display(x2,y2)
        return ContentRect(minOf(x,a).coerceIn(0f,1f), minOf(y,b).coerceIn(0f,1f), maxOf(x,a).coerceIn(0f,1f), maxOf(y,b).coerceIn(0f,1f)).takeIf { it.right > it.left && it.bottom > it.top }
    }
}

internal fun displayRect(x1: Float, y1: Float, x2: Float, y2: Float, width: Float, height: Float, rotation: Int) =
    CropGeometry(0f, 0f, width, height, rotation).rect(x1, y1, x2, y2)

private fun ContentRect.overlaps(crop: PdfRegion) = right > crop.left && left < crop.right && bottom > crop.top && top < crop.bottom

sealed interface ContentTarget {
    data class Page(val page: Int) : ContentTarget
    data class Web(val url: String) : ContentTarget
}
internal fun webTarget(raw: String?): ContentTarget.Web? = raw?.let {
    runCatching { URI(it) }.getOrNull()?.takeIf { u -> u.scheme?.lowercase() in setOf("http","https") && !u.host.isNullOrEmpty() && u.rawUserInfo == null }?.let { ContentTarget.Web(raw) }
}
data class ContentLink(val rect: ContentRect, val target: ContentTarget)
data class ContentOutline(val title: String, val depth: Int, val target: ContentTarget?)
data class ContentPermissions(val extract: Boolean, val annotate: Boolean)
data class ContentSelection(val page: Int, val start: Int, val end: Int, val text: String, val rects: List<ContentRect>, val bands: List<ContentRect> = rects)
data class BookSearchResult(val hits: List<ContentSelection>, val hasText: Boolean, val failedPages: Int,
                            val snippets: List<String> = emptyList())

internal fun <P> searchPages(pages: Iterable<P>, query: String, checkActive: () -> Unit,
    progress: ((BookSearchResult, Int) -> Unit)? = null,
    cache: PdfDiskCache.TextSegments? = null,
    extract: (P, Int) -> ContentPage): BookSearchResult {
    val matcher = PdfQuery(query)
    val hits = mutableListOf<ContentSelection>()
    val snippets = mutableListOf<String>()
    var hasText = false
    var failed = 0
    for ((index, page) in pages.withIndex()) {
        checkActive()
        try {
            val number = index + 1
            val known = cache?.get(number)
            val parsed = if (known == null) extract(page,number).also { cache?.put(number,it.text) } else null
            val text = known ?: requireNotNull(parsed).text
            if (text.isNotBlank()) hasText = true
            val ranges = matcher.find(text,100 - hits.size)
            if (ranges.isNotEmpty()) {
                checkActive()
                val source = parsed ?: extract(page,number)
                // Cached text is never authoritative for coordinates on a changed/corrupt page.
                val confirmed = if (source.text == text) ranges else {
                    cache?.put(number,source.text)
                    matcher.find(source.text,100 - hits.size)
                }
                for (range in confirmed) {
                    val match = source.select(range.first,range.last+1) ?: continue
                    val text = source.text
                    var start = match.start
                    var end = match.end
                    repeat(16) {
                        if (start > 0) start = text.offsetByCodePoints(start, -1)
                        if (end < text.length) end = text.offsetByCodePoints(end, 1)
                    }
                    snippets += text.substring(start, end).replace('\n', ' ')
                    hits += match
                }
            }
        } catch (e: java.util.concurrent.CancellationException) {
            throw e
        } catch (_: Exception) {
            failed++
        }
        checkActive()
        if (progress != null && (index % 8 == 0 || hits.size == 100 || hits.firstOrNull()?.page == index + 1)) {
            progress(BookSearchResult(hits.toList(), hasText, failed, snippets.toList()), index + 1)
        }
        if (hits.size == 100) break
    }
    return BookSearchResult(hits, hasText, failed, snippets)
}

internal data class Glyph(val start: Int, val end: Int, val rect: ContentRect,
    val band: ContentRect = rect, val vertical: Boolean = false)
class ContentPage internal constructor(val page: Int, val text: String, glyphs: List<Glyph>,
                                      val links: List<ContentLink>, resolve: (() -> List<Glyph>)? = null) {
    internal val glyphs: List<Glyph> by lazy { resolve?.invoke() ?: glyphs }
    /** UTF-16 offsets, end exclusive. One rectangle per intersecting glyph, never across lines. */
    fun select(start: Int, end: Int): ContentSelection? {
        if (start !in 0 until end || end > text.length) return null
        val a = if (start > 0 && text[start].isLowSurrogate() && text[start-1].isHighSurrogate()) start-1 else start
        val b = if (end < text.length && text[end].isLowSurrogate() && text[end-1].isHighSurrogate()) end+1 else end
        val selected = glyphs.filter { it.start < b && it.end > a }
        return ContentSelection(page,a,b,text.substring(a,b),selected.map { it.rect }.distinct(),lineBands(selected,text))
    }
    fun selectionUnder(quads: List<ContentRect>): ContentSelection? {
        val covered = glyphs.filter { glyph ->
            val rect = glyph.rect
            quads.any { it.contains((rect.left + rect.right) / 2, (rect.top + rect.bottom) / 2) }
        }
        return if (covered.isEmpty()) null else select(covered.minOf { it.start }, covered.maxOf { it.end })
    }
    fun selectAt(x: Float, y: Float, toX: Float = x, toY: Float = y): ContentSelection? {
        val a = glyphs.firstOrNull { it.rect.contains(x,y) } ?: return null
        val b = glyphs.firstOrNull { it.rect.contains(toX,toY) } ?: return null
        return select(minOf(a.start,b.start),maxOf(a.end,b.end))
    }
    /** Initial touch only: distance to a visible glyph edge, measured in screen pixels. */
    internal fun touchSelection(x: Float, y: Float, widthPx: Float, heightPx: Float,
        radiusPx: Float, crop: PdfRegion): ContentSelection? {
        if (x !in crop.left..crop.right || y !in crop.top..crop.bottom) return null
        var best: Glyph? = null
        var bestOnLine = false
        var bestDistance = Float.POSITIVE_INFINITY
        var exactSpace = false
        for (glyph in glyphs) {
            val r = glyph.rect
            if (!r.overlaps(crop)) continue
            val dx = (x - x.coerceIn(r.left, r.right)) * widthPx
            val dy = (y - y.coerceIn(r.top, r.bottom)) * heightPx
            val distance = dx * dx + dy * dy
            if (distance > radiusPx * radiusPx) continue
            if ((glyph.start until glyph.end).all { text[it].isWhitespace() }) {
                if (distance == 0f) exactSpace = true
                continue
            }
            if (distance == 0f) return select(glyph.start, glyph.end)
            val onLine = dy == 0f
            if ((onLine && !bestOnLine) || (onLine == bestOnLine && distance < bestDistance)) {
                best = glyph; bestOnLine = onLine; bestDistance = distance
            }
        }
        return if (exactSpace) null else best?.let { select(it.start, it.end) }
    }

    /** During a handle drag, whitespace snaps to the nearest glyph in screen-pixel distance. */
    internal fun dragSelection(fixed: Glyph, x: Float, y: Float, aspect: Float, crop: PdfRegion = PdfRegion.FULL): ContentSelection? {
        val anchor = glyphs.indexOf(fixed)
        if (anchor < 0 || !fixed.rect.overlaps(crop)) return null
        // A selection is one contiguous UTF-16 range. Don't jump across hidden text and copy it.
        var first = anchor
        var last = anchor
        while (first > 0 && glyphs[first - 1].rect.overlaps(crop)) first--
        while (last + 1 < glyphs.size && glyphs[last + 1].rect.overlaps(crop)) last++
        val u = x.coerceIn(crop.left, crop.right)
        val v = y.coerceIn(crop.top, crop.bottom)
        val hit = glyphs.subList(first, last + 1).minByOrNull {
            val dx = u - u.coerceIn(it.rect.left, it.rect.right)
            val dy = (v - v.coerceIn(it.rect.top, it.rect.bottom)) * aspect
            dx * dx + dy * dy
        } ?: return null
        return select(minOf(fixed.start, hit.start), maxOf(fixed.end, hit.end))
    }
    fun search(query: String, limit: Int = 100): List<ContentSelection> =
        PdfQuery(query).find(text,limit).mapNotNull { select(it.first,it.last+1) }
}

/** One normalization per query. UTF-16 offsets still refer to the original (uncompacted) text. */
private class PdfQuery(query: String) {
    private val compact = query.codePoints().anyMatch { Character.UnicodeScript.of(it) in cjk }
    private val needle = if (compact) query.filterNot(Char::isWhitespace) else query.trim()
    fun find(text: String, limit: Int): List<IntRange> = buildList {
        if (needle.isEmpty() || limit <= 0) return@buildList
        val indices = if (compact) IntArray(text.length) else null
        val hay = if (indices == null) text else buildString(text.length) {
            for (i in text.indices) if (!text[i].isWhitespace()) {
                indices[length] = i
                append(text[i])
            }
        }
        var from = 0
        while (size < limit) {
            val i = hay.indexOf(needle,from,ignoreCase = true); if (i < 0) break
            from = i + needle.length
            add((indices?.get(i) ?: i)..(indices?.get(from-1) ?: (from-1)))
        }
    }
    private companion object { val cjk = setOf(Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA, Character.UnicodeScript.HANGUL) }
}
