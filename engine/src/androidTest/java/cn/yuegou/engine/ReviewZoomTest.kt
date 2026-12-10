package cn.yuegou.engine

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs

class ReviewZoomTest {
    @Test fun secondAmountHasOneBandThatScalesWithThePrintedText() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        val file = File.createTempFile("review-zoom", ".pdf", ctx.cacheDir)
        var view: PdfView? = null
        try {
            val doc = PdfDocument()
            try {
                val page = doc.startPage(PdfDocument.PageInfo.Builder(400, 480, 1).create())
                page.canvas.drawColor(Color.WHITE)
                val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 18f }
                for (baseline in listOf(140f, 230f)) page.canvas.drawText("275", 172f, baseline, text)
                doc.finishPage(page)
                file.outputStream().use(doc::writeTo)
            } finally { doc.close() }
            val hits = PdfBoxContent.open(ctx,file).use { it.page(1).search("275") }
            assertEquals(2,hits.size)
            val band = hits[1].bands.single()
            assertTrue(band.top > hits[0].bands.single().bottom)
            val ready = CountDownLatch(1)
            inst.runOnMainSync {
                view = PdfView(ctx).apply {
                    layout(0,0,400,420); open(file,1) { ready.countDown() }
                }
            }
            assertTrue(ready.await(8,TimeUnit.SECONDS))
            var baseW = 0; var baseH = 0
            for (factor in listOf(1,2,4)) {
                inst.runOnMainSync {
                    view!!.restoreViewport(ReaderViewport(1,.47f,.30f,factor.toDouble()))
                    view!!.setMarks(listOf(PdfMark(1,PdfRegion(band.left,band.top,band.right,band.bottom),0x66ffff00)))
                }
                var w=0; var h=0; var glyphPixels=0; var outside=0
                val end=SystemClock.uptimeMillis()+8000
                do {
                    inst.runOnMainSync {
                        val v=view!!; val image=Bitmap.createBitmap(400,420,Bitmap.Config.ARGB_8888)
                        try {
                            v.draw(Canvas(image)); val pixels=IntArray(image.width*image.height)
                            image.getPixels(pixels,0,image.width,0,0,image.width,image.height)
                            var left=image.width; var right=-1; var top=image.height; var bottom=-1
                            for ((i,c) in pixels.withIndex()) {
                                if(Color.red(c)>235 && Color.green(c)>235 && Color.blue(c) in 100..195) {
                                    val x=i%400;val y=i/400;left=minOf(left,x);right=maxOf(right,x);top=minOf(top,y);bottom=maxOf(bottom,y)
                                }
                            }
                            w=right-left+1; h=bottom-top+1; glyphPixels=0; outside=0
                            if(w>0 && h>0) {
                                // The sampled rectangle includes the text's ascenders and descenders and a margin on all sides.
                                for(y in (top-4).coerceAtLeast(0)..(bottom+4).coerceAtMost(419)) for(x in (left-4).coerceAtLeast(0)..(right+4).coerceAtMost(399)) {
                                    val c=pixels[y*400+x]; if(Color.blue(c)<55 && Color.red(c)<175) {
                                        glyphPixels++; if(x !in left-1..right+1 || y !in top-1..bottom+1) outside++
                                    }
                                }
                            }
                        } finally {image.recycle()}
                    }
                    if(glyphPixels>10) break
                    SystemClock.sleep(25)
                } while(SystemClock.uptimeMillis()<end)
                assertTrue("${factor}x, glyph pixels=$glyphPixels outside=$outside",glyphPixels>10 && outside<=glyphPixels/15)
                if(factor==1) { baseW=w; baseH=h } else {
                    assertTrue("width $w vs $baseW x $factor", abs(w-baseW*factor)<=factor+1)
                    assertTrue("height $h vs $baseH x $factor", abs(h-baseH*factor)<=factor+1)
                }
            }
        } finally { inst.runOnMainSync {view?.dispose()}; file.delete() }
    }
}
