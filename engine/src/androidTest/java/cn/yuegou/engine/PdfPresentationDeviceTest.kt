package cn.yuegou.engine

import android.graphics.*
import android.graphics.pdf.PdfDocument
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PdfPresentationDeviceTest {
    @Test fun croppedRasterAndOriginalCoordinateMarkAgreeAfterResize() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        val pdf = File.createTempFile("crop", ".pdf", ctx.cacheDir)
        var view: PdfView? = null
        try {
            val doc = PdfDocument()
            try {
                val p = doc.startPage(PdfDocument.PageInfo.Builder(200, 400, 1).create())
                p.canvas.drawColor(Color.RED)
                p.canvas.drawRect(50f, 100f, 150f, 300f, Paint().apply { color = Color.BLUE })
                doc.finishPage(p); pdf.outputStream().use(doc::writeTo)
            } finally { doc.close() }
            inst.runOnMainSync {
                view = PdfView(ctx).apply {
                    layout(0, 0, 300, 200); setCrop(PdfRegion(.25f,.25f,.75f,.75f)); fitPage()
                    setMarks(listOf(PdfMark(1, PdfRegion(.55f,.35f,.65f,.45f), Color.GREEN)))
                    open(File(ctx.cacheDir, "absent-placeholder"), 1, fdOpener = {
                        check(android.os.Looper.myLooper() != android.os.Looper.getMainLooper())
                        android.os.ParcelFileDescriptor.open(pdf, android.os.ParcelFileDescriptor.MODE_READ_ONLY)
                    }) {}
                }
            }
            fun checkFrame(w: Int, h: Int) {
                val pageW = h / 2
                val left = (w - pageW) / 2
                val deadline = SystemClock.uptimeMillis() + 8000
                var ok = false
                while (!ok && SystemClock.uptimeMillis() < deadline) {
                    inst.runOnMainSync {
                        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                        view!!.draw(Canvas(bmp))
                        ok = bmp.getPixel(left - 5, h / 2) == Color.LTGRAY &&
                            bmp.getPixel(left + 5, h - 6) == Color.BLUE &&
                            bmp.getPixel(left + pageW * 7 / 10, h * 3 / 10) == Color.GREEN
                        bmp.recycle()
                    }
                    if (!ok) SystemClock.sleep(20)
                }
                assertTrue("整页边界、裁边蓝块和绿色标记应同时可见 ($w x $h)", ok)
            }
            checkFrame(300, 200)
            inst.runOnMainSync { view!!.layout(0, 0, 250, 300) }
            checkFrame(250, 300)
            inst.runOnMainSync {
                val v = view!!
                // Cropped paper is centered (150 px wide); neither outer margin is a hit.
                org.junit.Assert.assertNull(v.screenToPage(1f,150f))
                val point = v.pageToScreen(1,.6f,.4f)!!
                val back = v.screenToPage(point.x,point.y)!!
                org.junit.Assert.assertEquals(.6f,back.x,.00001f)
                org.junit.Assert.assertEquals(.4f,back.y,.00001f)
                v.fit(); v.restoreViewport(ReaderViewport(1,.55f,.42f,1.8))
                val before = v.captureViewport()!!
                v.layout(0,0,195,195)
                val after = v.captureViewport()!!
                org.junit.Assert.assertEquals(before.page,after.page)
                org.junit.Assert.assertEquals(before.x,after.x,.0001f)
                org.junit.Assert.assertEquals(before.y,after.y,.0001f)
                org.junit.Assert.assertEquals(before.zoom,after.zoom,.0001)
            }
        } finally {
            inst.runOnMainSync { view?.dispose() }; pdf.delete()
        }
    }
}
