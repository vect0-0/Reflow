package cn.yuegou.app

import cn.yuegou.engine.*
import org.junit.Assert.*
import org.junit.Test

class DiscussionProjectionTest {
    private fun line(y: Float) = ContentRect(.9f,y,.98f,y+.02f)
    private fun root(id: String, page: Int, vararg lines: ContentRect, kind: String="discussion") =
        NativeMark(id,page,kind,lines.toList(),"正文",0)

    @Test fun samePagePanRetainsCropCoordinatesAndMode() {
        val crop = PdfRegion(.05f, .1f, .96f, .82f)
        val view = cn.yuegou.engine.ReaderViewport(42, .67f, .32f, 2.5)
        val first = view.toPosition(crop)
        val second = view.copy(x = .75f).toPosition(crop)
        assertNotEquals(first, second)
        assertEquals(.75f, second.x, .0001f)
        assertEquals("free", second.mode)
        assertEquals(view.copy(x=.75f), second.toViewport())
        assertEquals(crop, PdfRegion(second.left, second.top, second.right, second.bottom))
        assertEquals("whole", view.copy(fitWholePage=true).toPosition(crop).mode)
        assertEquals("width", cn.yuegou.engine.ReaderViewport(42,.5f,0f,1.0).toPosition(crop).mode)
    }

    @Test fun horizontalPanAndCropKeepMultilineAnchorAtVisibleLine() {
        val root=root("multi",2,line(.05f),line(.45f))
        val pins=projectDiscussionPins(2..2,mapOf(2 to listOf(root)),PdfRegion(.1f,.2f,.6f,.8f),300,48,48) { _, y -> (y-.3f)*1000 }
        assertEquals(listOf(DiscussionPin(136,listOf("multi"),PinEdge.LINE)),pins)
    }

    @Test fun invisibleLinesKeepDirectionCountAndStableIdentity() {
        val roots=listOf(root("b",1,line(.1f)),root("a",1,line(.05f)),root("c",1,line(.9f)))
        val pins=projectDiscussionPins(1..1,mapOf(1 to roots),PdfRegion.FULL,300,48,48) { _,y -> (y-.3f)*1000 }
        assertEquals(listOf(DiscussionPin(0,listOf("a","b"),PinEdge.ABOVE),DiscussionPin(204,listOf("c"),PinEdge.BELOW)),pins)
    }

    @Test fun boundaryCollisionsIncludePageNotesButNeverHiddenPages() {
        val groups=listOf(root("p1",1,line(.98f)),root("p2",2,kind="note"),root("p3",3,kind="note")).groupBy { it.page }
        val pins=projectDiscussionPins(1..2,groups,PdfRegion.FULL,260,48,48) { page,y ->
            assertTrue(page in 1..2); (page-1)*208f + y*200 -130
        }
        assertEquals(listOf("p1","p2"),pins.single().ids)
        assertEquals(PinEdge.MIXED,pins.single().edge)
    }

    @Test fun pageNoteSurvivesUntilItsLastVisiblePixel() {
        val groups=mapOf(1 to listOf(root("page",1,kind="note")))
        fun project(scroll:Int)=projectDiscussionPins(1..1,groups,PdfRegion.FULL,300,48,48){ _,y -> y*500-scroll }
        assertEquals(PinEdge.PAGE,project(499).single().edge)
        assertTrue(project(500).isEmpty())
    }
}
