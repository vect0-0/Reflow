package cn.yuegou.engine

import kotlin.math.max
import kotlin.math.min

/** Group a selection into runs in page coordinates before any viewport transform. */
internal fun lineBands(glyphs: List<Glyph>, text: String): List<ContentRect> = buildList {
    var run: ContentRect? = null
    var previous: Glyph? = null
    for (glyph in glyphs) {
        val box = glyph.band
        val last = previous
        if (last != null && run != null && last.vertical == glyph.vertical &&
            last.end <= glyph.start && (last.end until glyph.start).none { text[it] == '\n' || text[it] == '\r' } &&
            adjacent(last.band, box, glyph.vertical)) {
            run = ContentRect(min(run.left,box.left),min(run.top,box.top),max(run.right,box.right),max(run.bottom,box.bottom))
        } else {
            run?.let(::add)
            run = box
        }
        previous = glyph
    }
    run?.let(::add)
}

private fun adjacent(a: ContentRect, b: ContentRect, vertical: Boolean): Boolean {
    if (vertical) return adjacent(ContentRect(a.top,a.left,a.bottom,a.right),ContentRect(b.top,b.left,b.bottom,b.right),false)
    val overlap = min(a.bottom,b.bottom) - max(a.top,b.top)
    val gap = max(a.left,b.left) - min(a.right,b.right)
    return overlap >= .65f * min(a.bottom-a.top,b.bottom-b.top) && gap <= .9f * max(a.right-a.left,b.right-b.left)
}
