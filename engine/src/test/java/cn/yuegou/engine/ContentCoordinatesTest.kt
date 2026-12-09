package cn.yuegou.engine

import org.junit.Assert.*
import org.junit.Test

class ContentCoordinatesTest {
    @Test fun rotationAndClipping() {
        fun rect(r:Int) = displayRect(10f,20f,40f,80f,100f,100f,r)!!
        fun near(actual:ContentRect,l:Float,t:Float,r:Float,b:Float) { assertArrayEquals(floatArrayOf(l,t,r,b),floatArrayOf(actual.left,actual.top,actual.right,actual.bottom),.0001f) }
        near(rect(0),.1f,.2f,.4f,.8f); near(rect(90),.2f,.1f,.8f,.4f); near(rect(180),.6f,.2f,.9f,.8f); near(rect(270),.2f,.6f,.8f,.9f)
        assertNull(displayRect(-20f,0f,-1f,1f,100f,100f,0))
    }
    @Test fun initialTouchPrefersSameLineButNeverOverridesExactHitsOrExplicitSpaces() {
        val p = ContentPage(1, "上中 ", listOf(
            Glyph(0,1,ContentRect(.2f,.08f,.22f,.098f)),
            Glyph(1,2,ContentRect(.18f,.1f,.198f,.12f)),
            Glyph(2,3,ContentRect(.221f,.08f,.225f,.098f))), emptyList())
        fun hit(x: Float,y: Float) = p.touchSelection(x,y,1000f,1000f,8f,PdfRegion.FULL)?.text
        assertEquals("中",hit(.204f,.101f)) // 6px same line beats 3px on adjacent line
        assertEquals("上",hit(.201f,.097f))
        assertNull(hit(.223f,.094f))
        assertNull(hit(.4f,.11f))
    }

    @Test fun initialTouchUsesScreenRadiusInBothAxesAndExcludesHiddenGlyphs() {
        val p = ContentPage(1,"字",listOf(Glyph(0,1,ContentRect(.2f,.2f,.3f,.3f))),emptyList())
        fun hit(x: Float,y: Float,zoom: Float = 1f,crop: PdfRegion = PdfRegion.FULL) =
            p.touchSelection(x,y,500f*zoom,2000f*zoom,8f,crop)?.text
        assertEquals("字",hit(.312f,.25f)); assertNull(hit(.312f,.25f,2f))
        assertEquals("字",hit(.25f,.303f)); assertNull(hit(.25f,.305f))
        assertNull(hit(.312f,.303f)) // each axis is within 8px, but outside the circle
        assertNull(hit(.312f,.25f,crop=PdfRegion(.31f,0f,1f,1f)))
    }

    @Test fun handleSnapsAcrossWhitespaceAndReversesPastFixedEndpoint() {
        val a=Glyph(0,2, ContentRect(.1f,.1f,.2f,.2f))
        val b=Glyph(2,3, ContentRect(.2f,.1f,.3f,.2f))
        val c=Glyph(4,5, ContentRect(.1f,.3f,.2f,.4f))
        val p=ContentPage(1,"𠀀中\n文",listOf(a,b,c),emptyList())
        assertEquals("中\n文",p.dragSelection(b,.25f,.36f,1f)?.text)
        assertEquals("𠀀中",p.dragSelection(b,.05f,.14f,1f)?.text)
        assertEquals("中",p.dragSelection(b,.22f,.12f,1f)?.text)
    }
    @Test fun multilineSearchAndReverseDragUseSameOriginalOffsets() {
        val first=ContentRect(.1f,.1f,.2f,.2f);val last=ContentRect(.1f,.3f,.2f,.4f)
        val p=ContentPage(3,"中\n文",listOf(Glyph(0,1,first),Glyph(2,3,last)),emptyList())
        val hit=p.search("中文").single(); assertEquals("中\n文",hit.text);assertEquals(listOf(first,last),hit.rects);assertEquals(hit,p.selectAt(.15f,.35f,.15f,.15f)); assertNull(p.selectAt(.8f,.8f))
    }
}
