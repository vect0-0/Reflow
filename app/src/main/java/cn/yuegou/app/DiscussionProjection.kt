package cn.yuegou.app

import cn.yuegou.engine.NativeMark
import cn.yuegou.engine.PdfRegion
import kotlin.math.roundToInt

internal enum class PinEdge { ABOVE, BELOW, PAGE, LINE, MIXED }
internal data class DiscussionPin(val top: Int, val ids: List<String>, val edge: PinEdge)

/** Only the vertical axis participates: a horizontal pan must never hide a page's discussions. */
internal fun projectDiscussionPins(
    pages: IntRange, byPage: Map<Int,List<NativeMark>>, crop: PdfRegion, height: Int,
    hitSize: Int, bottomInset: Int, projectY: (Int,Float) -> Float
): List<DiscussionPin> {
    val lastTop = height - bottomInset - hitSize
    if (lastTop < 0 || hitSize <= 0) return emptyList()
    val candidates = mutableListOf<DiscussionPin>()
    for (page in pages) {
        val roots = byPage[page] ?: continue
        val pageTop = projectY(page,crop.top).coerceAtLeast(0f)
        val pageBottom = projectY(page,crop.bottom).coerceAtMost(height.toFloat())
        if (pageBottom <= pageTop) continue
        for (root in roots) {
            var center = pageTop + hitSize/2f
            var edge = PinEdge.PAGE
            var nearest = Float.POSITIVE_INFINITY
            if (root.kind != "note") for (line in root.rects) {
                val a = projectY(page,line.top)
                val b = projectY(page,line.bottom)
                val visibleStart = maxOf(a,pageTop)
                val visibleEnd = minOf(b,pageBottom)
                if (visibleEnd > visibleStart) {
                    center = (visibleStart+visibleEnd)/2
                    edge = PinEdge.LINE
                    break
                }
                val above = b <= pageTop
                val distance = if (above) pageTop-b else a-pageBottom
                if (distance < nearest) {
                    nearest = distance
                    center = if (above) pageTop + hitSize/2f else pageBottom - hitSize/2f
                    edge = if (above) PinEdge.ABOVE else PinEdge.BELOW
                }
            }
            val top = (center-hitSize/2f).roundToInt().coerceIn(0,lastTop)
            candidates += DiscussionPin(top,listOf(root.id),edge)
        }
    }
    val result = mutableListOf<DiscussionPin>()
    for (pin in candidates.sortedWith(compareBy({it.top},{it.ids.first()}))) {
        val prev = result.lastOrNull()
        if (prev == null || pin.top >= prev.top+hitSize) result += pin
        else result[result.lastIndex] = prev.copy(ids=prev.ids+pin.ids,edge=if (prev.edge==pin.edge) pin.edge else PinEdge.MIXED)
    }
    return result
}
