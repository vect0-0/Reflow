package cn.yuegou.app

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.print.PageRange
import android.print.PrintAttributes
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Locale

class PrintFlagReviewTest {
    @Test fun printedSheetRespectsAnnotationPrintAndNoViewFlags() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val source = File.createTempFile("print-flags-source", ".pdf", ctx.cacheDir)
        val output = File.createTempFile("print-flags-output", ".pdf", ctx.cacheDir)
        try {
            source.writeText(stampSheet(), Charsets.US_ASCII)
            val attrs = PrintAttributes.Builder()
                .setMediaSize(PrintAttributes.MediaSize("sheet", "sheet", 4000, 2000))
                .setMinMargins(PrintAttributes.Margins.NO_MARGINS)
                .setResolution(PrintAttributes.Resolution("review", "review", 300, 300))
                .setColorMode(PrintAttributes.COLOR_MODE_COLOR).build()
            output.outputStream().use { writePrintPages(ctx, source, attrs, arrayOf(PageRange.ALL_PAGES), it) {} }

            val fd = ParcelFileDescriptor.open(output, ParcelFileDescriptor.MODE_READ_ONLY)
            PdfRenderer(fd).use { renderer -> renderer.openPage(0).use { page ->
                val pixels = Bitmap.createBitmap(200, 100, Bitmap.Config.ARGB_8888)
                try {
                    pixels.eraseColor(Color.WHITE)
                    page.render(pixels, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    // Android 36 PDF rendering can round one channel by one level.
                    listOf(40 to Color.WHITE, 100 to Color.BLUE, 160 to Color.GREEN).forEach { (x, expected) ->
                        val pixel = pixels.getPixel(x, 50)
                        assertTrue("Incorrect stamp at $x: expected ${expected.toHexString()}, actual ${pixel.toHexString()}",
                            listOf(16, 8, 0).all { shift ->
                                kotlin.math.abs((pixel shr shift and 255) - (expected shr shift and 255)) <= 1
                            })
                    }
                } finally { pixels.recycle() }
            } }
        } finally { source.delete(); output.delete() }
    }

    private fun stampSheet(): String {
        fun stamp(x: Int, flags: Int, appearance: Int) =
            "<< /Type /Annot /Subtype /Stamp /Rect [$x 30 ${x + 40} 70] /F $flags /AP << /N $appearance 0 R >> >>"
        fun form(rgb: String): String {
            val draw = "$rgb rg 0 0 40 40 re f\n"
            return "<< /Type /XObject /Subtype /Form /BBox [0 0 40 40] /Resources << >> /Length ${draw.length} >>\nstream\n${draw}endstream"
        }
        val objects = listOf(
            "<< /Type /Catalog /Pages 2 0 R >>",
            "<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
            "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 200 100] /Resources << >> /Annots [4 0 R 5 0 R 6 0 R] >>",
            stamp(20, 0, 7), stamp(80, 4 or 32, 8), stamp(140, 4, 9),
            form("1 0 0"), form("0 0 1"), form("0 1 0")
        )
        return buildString {
            append("%PDF-1.5\n")
            val offsets = objects.mapIndexed { i, obj ->
                length.also { append("${i + 1} 0 obj\n$obj\nendobj\n") }
            }
            val xref = length
            append("xref\n0 ${objects.size + 1}\n0000000000 65535 f \n")
            offsets.forEach { append(String.format(Locale.ROOT, "%010d 00000 n \n", it)) }
            append("trailer\n<< /Size ${objects.size + 1} /Root 1 0 R >>\nstartxref\n$xref\n%%EOF\n")
        }
    }
}
