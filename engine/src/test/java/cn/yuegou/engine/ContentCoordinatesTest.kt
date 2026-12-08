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
    @Test fun multilineSearchAndReverseDragUseSameOriginalOffsets() {
        val first=ContentRect(.1f,.1f,.2f,.2f);val last=ContentRect(.1f,.3f,.2f,.4f)
        val p=ContentPage(3,"中\n文",listOf(Glyph(0,1,first),Glyph(2,3,last)),emptyList())
        val hit=p.search("中文").single(); assertEquals("中\n文",hit.text);assertEquals(listOf(first,last),hit.rects);assertEquals(hit,p.selectAt(.15f,.35f,.15f,.15f)); assertNull(p.selectAt(.8f,.8f))
    }
}
