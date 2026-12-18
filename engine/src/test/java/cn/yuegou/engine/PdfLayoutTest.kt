package cn.yuegou.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PdfLayoutTest {
    private val layout = PdfLayout(doubleArrayOf(2.0, .5, 1.25), 8.0)

    @Test fun tileSlotsUseLocalRowsEvenBeyondIntRange() {
        val first = Int.MAX_VALUE.toLong() + 20
        val tiles = PdfTileRange(4096, 3..5, first..first + 1)
        assertEquals(6, tiles.size)
        assertEquals(0, tiles.slot(3, first))
        assertEquals(2, tiles.slot(5, first))
        assertEquals(3, tiles.slot(3, first + 1))
        assertEquals(5, tiles.slot(5, first + 1))
        // Offscreen tiles must not wrap to the previous/next visible row.
        assertEquals(-1, tiles.slot(2, first + 1))
        assertEquals(-1, tiles.slot(6, first))
        assertEquals(-1, tiles.slot(3, first - 1))
        assertEquals(-1, tiles.slot(5, first + 2))
    }

    @Test fun publishedRangeOnlyCoversFullyContainedTilesAtTheSameResolution() {
        val tiles = PdfTileRange(4096, 3..5, 10L..12L)
        assertTrue(tiles.covers(tiles))
        assertTrue(tiles.covers(tiles.copy(cols = 4..5, rows = 10L..11L)))
        assertFalse(tiles.covers(tiles.copy(rows = 11L..13L)))
        assertFalse(tiles.covers(tiles.copy(cols = 2..4)))
        assertFalse(tiles.covers(tiles.copy(level = 8192)))
    }

    @Test fun mixedPagesShareEdgesWithJumpAndHitTesting() {
        val w = 400.0
        assertEquals(800.0, layout.height(0, w), 1e-8)
        assertEquals(808.0, layout.top(1, w), 1e-8)
        assertEquals(1016.0, layout.top(2, w), 1e-8)
        assertEquals(0, layout.pageAt(807.99, w))
        for (i in 0 until layout.count) assertEquals(i, layout.pageAt(layout.top(i, w), w))
    }

    @Test fun pinchKeepsFocalPageAndFractionAcrossMultiplePages() {
        val y = layout.top(2, 400.0) + 125.0
        val enlarged = layout.rescalePoint(y, 400.0, 1600.0)
        assertEquals(layout.top(2, 1600.0) + 500.0, enlarged, 1e-8)
        assertEquals(y, layout.rescalePoint(enlarged, 1600.0, 400.0), 1e-8)
        assertEquals(3207.0, layout.rescalePoint(807.0, 400.0, 1600.0), 1e-8)
    }

    @Test fun repeatedFractionalZoomPreservesFocalPointAtPageEdgesAndInGaps() {
        val widths = doubleArrayOf(401.0, 703.0, 1999.0, 527.0, 3208.0, 401.0)
        val w = widths.first()
        // 页底与页间距的归属不同于下一页页首；缩放时页间距不能同比放大。
        val points = doubleArrayOf(
            layout.top(1, w) - 8.25,
            layout.top(1, w) - 8.0,
            layout.top(1, w) - .25,
            layout.top(1, w),
            layout.top(2, w) + 17.125
        )
        for (original in points) {
            val page = layout.pageAt(original, w)
            val offset = original - layout.top(page, w)
            val fraction = minOf(offset, layout.height(page, w)) / w
            val gapOffset = maxOf(0.0, offset - layout.height(page, w))
            var point = original
            for (i in 1 until widths.size) {
                point = layout.rescalePoint(point, widths[i - 1], widths[i])
                assertEquals(page, layout.pageAt(point, widths[i]))
                assertEquals(layout.top(page, widths[i]) + fraction * widths[i] + gapOffset, point, 1e-7)
            }
            assertEquals(original, point, 1e-7)
        }
    }

    @Test fun movingFocusPreservesDocumentPointAcrossNonuniformZoomSteps() {
        // 模拟双指中心移动：屏幕焦点移动量须从新文档坐标中扣除。
        val startWidth = 400.0
        val startFocus = 95.0
        val startTop = layout.top(1, startWidth) + 20.0
        var top = startTop
        var width = startWidth
        var focus = startFocus
        for ((newWidth, newFocus) in listOf(813.0 to 123.0, 1741.0 to 71.0, 400.0 to 95.0)) {
            top = layout.rescalePoint(top + focus, width, newWidth) - newFocus
            assertEquals(layout.top(1, newWidth) + 115.0 * newWidth / startWidth, top + newFocus, 1e-7)
            width = newWidth
            focus = newFocus
        }
        assertEquals(startTop, top, 1e-7)
    }

    @Test fun farPagesKeepSubpixelPrecision() {
        val long = PdfLayout(DoubleArray(100000) { 1.25 }, 8.0)
        val last = long.top(99999, 12000.0)
        assertEquals(99998, long.pageAt(last - .25, 12000.0))
        assertEquals(99999, long.pageAt(last, 12000.0))
    }
}
