package cn.yuegou.engine

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfDocument
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class PdfSpreadDeviceTest {
    @Test fun wholePageRefitsWhenDistantPageDimensionsReplaceTheOpeningEstimate() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        val dir = Files.createTempDirectory(ctx.cacheDir.toPath(), "spread-").toFile()
        val file = File(dir, "mixed.pdf")
        val target = 48
        val image = Bitmap.createBitmap(400, 320, Bitmap.Config.ARGB_8888)
        lateinit var view: PdfView
        inst.runOnMainSync { view = PdfView(ctx) }
        try {
            val pdf = PdfDocument()
            try {
                for (number in 1..target) {
                    val info = PdfDocument.PageInfo.Builder(200, if (number == target) 400 else 100, number)
                    val page = pdf.startPage(info.create())
                    page.canvas.drawColor(if (number == target) Color.RED else Color.BLUE)
                    pdf.finishPage(page)
                }
                file.outputStream().use { pdf.writeTo(it) }
            } finally { pdf.close() }
            val id = "a".repeat(64)
            val cache = requireNotNull(PdfDiskCache.forReading(dir, id, 0, id, encrypted = false, preview = false))
            cache.saveRatios(DoubleArray(target) { if (it < 3) .5 else 0.0 }, partial = true)
            inst.runOnMainSync {
                view.layout(0, 0, image.width, image.height)
                var jumped = false
                view.open(file, 1, null, cache, target) { page ->
                    // Jump synchronously, before the render worker starts measuring distant pages.
                    if (!jumped && page == 1) {
                        jumped = true
                        view.fitPage()
                        view.jump(target)
                    }
                }
            }
            val deadline = SystemClock.uptimeMillis() + 10000
            var painted = false
            val expected = listOf(120f, 0f, 280f, 320f)
            var viewport: ReaderViewport? = null
            var edges = emptyList<Float>()
            do {
                inst.runOnMainSync {
                    view.draw(Canvas(image))
                    viewport = view.captureViewport()
                    val top = view.pageToScreen(target, 0f, 0f)
                    val bottom = view.pageToScreen(target, 1f, 1f)
                    if (top != null && bottom != null) edges = listOf(top.x, top.y, bottom.x, bottom.y)
                    painted = image.getPixel(125, 5) == Color.RED && image.getPixel(275, 315) == Color.RED
                }
                if (painted && edges == expected && cache.ratios(target)?.last() == 2.0) break
                SystemClock.sleep(25)
            } while (SystemClock.uptimeMillis() < deadline)
            assertEquals(2.0, requireNotNull(cache.ratios(target)).last(), 0.0)
            val position = requireNotNull(viewport)
            assertEquals(target, position.page)
            assertTrue(position.fitWholePage)
            assertEquals(.4, position.zoom, .0001)
            assertEquals(expected, edges)
            assertTrue("Both ends of the portrait page must be visible", painted)
        } finally {
            inst.runOnMainSync { view.dispose() }
            image.recycle()
            dir.deleteRecursively()
        }
    }
}
