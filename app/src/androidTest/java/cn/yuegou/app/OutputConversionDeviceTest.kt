package cn.yuegou.app

import android.graphics.Bitmap
import android.graphics.Color
import android.media.ExifInterface
import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import cn.yuegou.engine.PdfConvert
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale
import org.junit.Assert.*
import org.junit.Test

class OutputConversionDeviceTest {
    internal var ctx = InstrumentationRegistry.getInstrumentation().targetContext

    private fun annotatedDocument(): ByteArray {
        fun stream(extra: String, data: String) = "<< $extra /Length ${data.length} >>\nstream\n$data\nendstream"
        val page = "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 100 100] /Resources << >> /Contents 6 0 R"
        val objects = listOf("<< /Type /Catalog /Pages 2 0 R >>", "<< /Type /Pages /Count 3 /Kids [3 0 R 4 0 R 5 0 R] >>",
            "$page >>", "$page >>", "$page /Annots [7 0 R] >>", stream("", "0 0 1 rg 0 0 100 100 re f"),
            "<< /Type /Annot /Subtype /Ink /InkList [[30 30 70 70]] /Rect [25 25 75 75] /F 4 /AP << /N 8 0 R >> >>",
            stream("/Type /XObject /Subtype /Form /BBox [0 0 1 1] /Resources << >>", "1 0 0 rg 0 0 1 1 re f"))
        val out = ByteArrayOutputStream()
        fun line(s: String) = out.write((s + "\n").toByteArray(Charsets.US_ASCII))
        line("%PDF-1.4")
        val offsets = objects.mapIndexed { i, s -> out.size().also { line("${i + 1} 0 obj\n$s\nendobj") } }
        val xref = out.size()
        line("xref\n0 ${objects.size + 1}\n0000000000 65535 f ")
        offsets.forEach { line(String.format(Locale.US, "%010d 00000 n ", it)) }
        line("trailer\n<< /Size ${objects.size + 1} /Root 1 0 R >>\nstartxref\n$xref\n%%EOF")
        return out.toByteArray()
    }

    @Test fun sparseRasterKeepsPageNumbersAndHonorsNativeAppearanceToggle() {
        val file = File.createTempFile("color-", ".pdf", ctx.cacheDir)
        try {
            val source = annotatedDocument(); file.writeBytes(source)
            for (withInk in listOf(true, false)) {
                val got = mutableListOf<Int>()
                PdfConvert.rasterPages(ctx, file, setOf(3, 1), 256, withInk, {}) { n, bitmap ->
                    got += n
                    if (n == 3 && withInk) {
                        val stream = java.io.ByteArrayOutputStream()
                        assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG,100,stream))
                        deliveryFixture(ctx,"PDF.png",stream.toByteArray())
                    }
                    assertEquals(256, bitmap.width)
                    assertEquals(Color.BLUE, bitmap.getPixel(5, 5))
                    assertEquals(if (n == 3 && withInk) Color.RED else Color.BLUE, bitmap.getPixel(128, 128))
                }
                assertEquals(listOf(1, 3), got)
                assertArrayEquals(source, file.readBytes())
            }
        } finally { file.delete() }
    }

    @Test fun exifPreviewAndRotatedPngAgreeWithReorderedPdfPages() {
        val jpeg = File.createTempFile("photo-", ".jpg", ctx.cacheDir)
        val png = File.createTempFile("photo-", ".png", ctx.cacheDir)
        val out = File.createTempFile("photos-", ".pdf", ctx.cacheDir)
        try {
            fun image(file: File, format: Bitmap.CompressFormat, color: Int) {
                val bitmap = Bitmap.createBitmap(80, 40, Bitmap.Config.ARGB_8888)
                try { bitmap.eraseColor(color); file.outputStream().use { assertTrue(bitmap.compress(format, 100, it)) } }
                finally { bitmap.recycle() }
            }
            image(jpeg, Bitmap.CompressFormat.JPEG, Color.RED)
            image(png, Bitmap.CompressFormat.PNG, Color.GREEN)
            // The API 26 platform EXIF writer cannot reliably tag newly encoded JPEGs.
            // Use a fixed APP1 segment, identical to the orientation tag emitted by a camera.
            val pixels = jpeg.readBytes()
            assertEquals(0xff, pixels[0].toInt() and 255)
            assertEquals(0xd8, pixels[1].toInt() and 255)
            val orientation = byteArrayOf(-1, -31, 0, 34, 69, 120, 105, 102, 0, 0,
                77, 77, 0, 42, 0, 0, 0, 8, 0, 1, 1, 18, 0, 3, 0, 0, 0, 1, 0, 6, 0, 0, 0, 0, 0, 0)
            jpeg.writeBytes(pixels.copyOfRange(0, 2) + orientation + pixels.copyOfRange(2, pixels.size))
            assertEquals(6, cn.yuegou.engine.PhotoOrientation.read(jpeg))
            val files = listOf(png to 2, jpeg to 0)
            files.forEachIndexed { i, (file, turns) ->
                val preview = readPhoto(ctx, Uri.fromFile(file), turns, 640) {}
                try { assertEquals(i == 0, preview.width > preview.height) } finally { preview.recycle() }
            }
            out.outputStream().use { dest -> PdfConvert.photos(ctx, files.size, dest, {}) { i ->
                readPhoto(ctx, Uri.fromFile(files[i].first), files[i].second, 2400) {}
            } }
            deliveryFixture(ctx,"IMAGE.pdf",out.readBytes())
            PdfConvert.rasterPages(ctx, out, setOf(1, 2), 256, true, {}) { n, b ->
                assertEquals(n == 1, b.width > b.height)
                val color = b.getPixel(b.width / 2, b.height / 2)
                assertTrue(if (n == 1) Color.green(color) > 245 && Color.red(color) < 10 else Color.red(color) > 245 && Color.green(color) < 10)
            }
        } finally { jpeg.delete(); png.delete(); out.delete() }
    }
}
