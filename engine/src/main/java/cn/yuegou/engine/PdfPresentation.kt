package cn.yuegou.engine

import kotlin.math.min

/** PdfRenderer 所见原页（已应用 PDF 自身旋转），左上为 (0,0)，右下为 (1,1)。 */
data class PdfRegion(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    init {
        require(left in 0f..1f && top in 0f..1f && right in 0f..1f && bottom in 0f..1f)
        require(right > left && bottom > top)
    }
    val width get() = right - left
    val height get() = bottom - top
    fun localX(original: Float) = (original - left) / width
    fun localY(original: Float) = (original - top) / height
    fun originalX(local: Float) = left + local * width
    fun originalY(local: Float) = top + local * height
    companion object { val FULL = PdfRegion(0f, 0f, 1f, 1f) }
}

/** Original page coordinates under the top-center of the viewport. */
data class ReaderViewport(val page: Int, val x: Float, val y: Float, val zoom: Double) {
    init { require(page > 0 && x in 0f..1f && y in 0f..1f && zoom.isFinite() && zoom > 0) }
}
data class PagePoint(val page: Int, val x: Float, val y: Float)

data class PdfMark(val page: Int, val bounds: PdfRegion, val argb: Int = 0x66FFE345) {
    init { require(page >= 1) }
}

internal fun fittedWidth(width: Int, height: Int, ratio: Double): Double =
    kotlin.math.floor(min(width.toDouble(), height / ratio)).coerceAtLeast(1.0)

/** 双区静态等分单阅读器的三个预算（底图、已发布瓦片、组装中瓦片），不随视图数量翻倍。 */
class PdfRenderBudget private constructor(internal val previews: Int, internal val group: Int) {
    companion object {
        private const val MIB = 1024 * 1024
        fun single(): PdfRenderBudget {
            val heapShare = (Runtime.getRuntime().maxMemory() / 16).coerceAtLeast(2L * MIB)
            return PdfRenderBudget(min(8L * MIB, heapShare).toInt(), min(16L * MIB, heapShare).toInt())
        }
        fun spread(): Pair<PdfRenderBudget, PdfRenderBudget> {
            val full = single()
            val half = PdfRenderBudget(full.previews / 2, full.group / 2)
            return half to half
        }
    }
}
