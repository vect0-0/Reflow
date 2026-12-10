package cn.yuegou.engine

import org.junit.Assert.*
import org.junit.Test

class PdfPresentationTest {
    @Test fun originalAndCroppedCoordinatesRoundTrip() {
        val crop = PdfRegion(.25f, .1f, .75f, .5f)
        assertEquals(.5f, crop.localX(.5f), .00001f)
        assertEquals(.25f, crop.localY(.2f), .00001f)
        assertEquals(.6f, crop.originalX(crop.localX(.6f)), .00001f)
        assertEquals(.2f, crop.originalY(crop.localY(.2f)), .00001f)
        assertTrue(crop.localY(0f) < 0)
    }
    @Test fun fitNeverRoundsAboveViewport() {
        assertEquals(66.0, fittedWidth(300, 200, 3.0), 0.0)
        assertEquals(300.0, fittedWidth(300, 200, .5), 0.0)
    }
    @Test fun originalPageRenderBudgetStaysBounded() {
        val budget = PdfRenderBudget.single()
        assertTrue(budget.previews in (2 shl 20)..(8 shl 20))
        assertTrue(budget.group in (2 shl 20)..(16 shl 20))
    }
    @Test(expected = IllegalArgumentException::class) fun rejectNonFiniteBounds() { PdfRegion(Float.NaN, 0f, 1f, 1f) }
}
