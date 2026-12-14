package cn.yuegou.engine

import org.junit.Assert.*
import org.junit.Test

class ContentCoordinatesTest {
    @Test fun repeatedAmountsPreserveOffsetsButOfferSeparateContext() {
        val page = ContentPage(1, "订金 275 元" + " ".repeat(32) + "尾款 275 元", emptyList(), emptyList())
        val result = searchPages(listOf(page), "275", {}) { p, _ -> p }
        assertEquals(listOf(3, 43), result.hits.map { it.start })
        assertEquals(listOf("275", "275"), result.hits.map { it.text })
        assertEquals(listOf("订金 275 元", "尾款 275 元"), result.snippets.map { it.trim() })
    }

    @Test fun singleNativeQuadSpansPhraseEvenWithWhitespaceAtCenter() {
        val p = ContentPage(1,"A B A B",listOf(
            Glyph(0,1,ContentRect(.1f,.1f,.2f,.2f)), Glyph(2,3,ContentRect(.4f,.1f,.5f,.2f)),
            Glyph(4,5,ContentRect(.1f,.4f,.2f,.5f)), Glyph(6,7,ContentRect(.4f,.4f,.5f,.5f))),emptyList())
        val anchor = p.selectionUnder(listOf(ContentRect(.1f,.4f,.5f,.5f)))!!
        assertEquals(4,anchor.start); assertEquals("A B",anchor.text)
    }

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
    @Test fun inverseCropGeometryUsesDefaultUserSpaceAtEveryRotation() {
        val display = .2f to .3f
        val expected = mapOf(0 to (20f to 86f), 90 to (40f to 46f),
            180 to (140f to 54f), 270 to (120f to 94f))
        for ((angle, userPoint) in expected) {
            val geometry = CropGeometry(-20f,30f,200f,80f,angle)
            val (x,y) = geometry.user(display.first, display.second)
            assertEquals(userPoint.first,x,.0001f); assertEquals(userPoint.second,y,.0001f)
            val (u,v) = geometry.display(x,y)
            assertEquals(display.first,u,.0001f); assertEquals(display.second,v,.0001f)
        }
    }

    @Test fun draggedCropEdgeCannotCopyHiddenAdjacentGlyphOrBridgeAcrossIt() {
        val inside = Glyph(0,1,ContentRect(.10f,.1f,.20f,.2f))
        val hidden = Glyph(1,2,ContentRect(.25f,.1f,.35f,.2f))
        val nextLine = Glyph(3,4,ContentRect(.10f,.4f,.20f,.5f))
        val page = ContentPage(1,"甲乙\n丙", listOf(inside,hidden,nextLine), emptyList())
        val crop = PdfRegion(.05f,0f,.25f,1f)
        for ((x,y) in listOf(.25f to .15f, 1.1f to .15f, .15f to .45f)) {
            val selection = page.dragSelection(inside,x,y,1f,crop)!!
            assertEquals("甲",selection.text); assertEquals(listOf(inside.rect),selection.rects)
        }
        assertEquals("丙",page.dragSelection(nextLine,.15f,.15f,1f,crop)?.text)
    }

    @Test fun supplementaryOnlyCjkSearchKeepsUtf16OffsetsAndOriginalLineBreaks() {
        val first = ContentRect(.1f,.1f,.2f,.2f); val last = ContentRect(.1f,.3f,.2f,.4f)
        val page = ContentPage(3,"X𠀀 \n𠀁Y", listOf(Glyph(1,3,first),Glyph(5,7,last)),emptyList())
        val selection = page.search("𠀀𠀁").single()
        assertEquals(1,selection.start); assertEquals(7,selection.end)
        assertEquals("𠀀 \n𠀁",selection.text); assertEquals(listOf(first,last),selection.rects)
    }

    @Test fun multilineSearchAndReverseDragUseSameOriginalOffsets() {
        val first=ContentRect(.1f,.1f,.2f,.2f);val last=ContentRect(.1f,.3f,.2f,.4f)
        val p=ContentPage(3,"中\n文",listOf(Glyph(0,1,first),Glyph(2,3,last)),emptyList())
        val hit=p.search("中文").single(); assertEquals("中\n文",hit.text);assertEquals(listOf(first,last),hit.rects);assertEquals(hit,p.selectAt(.15f,.35f,.15f,.15f)); assertNull(p.selectAt(.8f,.8f))
    }
}
