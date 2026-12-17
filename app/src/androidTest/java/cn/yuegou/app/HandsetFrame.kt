package cn.yuegou.app

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Rect
import android.view.View
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import cn.yuegou.storage.Book
import kotlin.math.abs
import kotlin.math.roundToInt

/** Layout is only a candidate. Check the live layout again after copying the window. */
internal class HandsetFrame(private val activity: Activity, private val book: Book, private val target: String,
                            private val page: Int) {
    private var current: (() -> Rect?)? = null
    fun install() {
        TextFrameProbe.observer = { state, block, view, coordinates ->
            if (page == block) current = { bounds(state, view, coordinates) }
        }
    }
    fun area() = current?.invoke()

    private fun bounds(state: ReadingText, view: View, coordinates: LayoutCoordinates): Rect? {
        val window = activity.window.decorView
        if (view.rootView !== window || !view.isShown || !window.hasWindowFocus() || !coordinates.isAttached ||
            !state.book.matchesFrame(book, page, state.list.firstVisibleItemIndex + 1, state.layouts[page]
                ?.layoutInput?.text?.text, target) || state.list.layoutInfo.visibleItemsInfo.none { it.index == page - 1 })
            return null
        val b = coordinates.boundsInWindow()
        val rect = Rect(b.left.roundToInt(), b.top.roundToInt(), b.right.roundToInt(), b.bottom.roundToInt())
        if (!rect.intersect(0,0,window.width,window.height) || rect.height() < 20 || rect.width() < 60) return null
        rect.bottom = minOf(rect.bottom, rect.top + 450)
        return rect
    }
}

internal fun Book.matchesFrame(expected: Book, block: Int, first: Int, laidOut: String?, target: String) =
    itemId == expected.itemId && revision == expected.revision && digest == expected.digest &&
        first == expected.page && block >= first && laidOut?.contains(target) == true

internal inline fun rasterCounts(pixel: (Int,Int) -> Int): Pair<Int,Int> {
    var contrast = 0
    var color = 0
    for (y in 8..387 step 3) for (x in 6..300 step 2) {
        val rgb = pixel(x,y)
        if (abs((rgb and 255) - (pixel(x-2,y) and 255)) > 35) contrast++
        if (abs((rgb and 255) - ((rgb shr 16) and 255)) > 10) color++
    }
    return contrast to color
}

internal fun Bitmap.bulkCounts(pixels: IntArray): Pair<Int,Int> {
    getPixels(pixels, 0, width, 0, 0, width, height)
    val stride = width
    return rasterCounts { x,y -> pixels[y * stride + x] }
}
