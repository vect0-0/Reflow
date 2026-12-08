package cn.yuegou.app

import android.graphics.pdf.PdfDocument
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.print.*
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import java.io.*

class PrintRangeTest {
    @Test fun writesRequestedPagesAndObservesOutputCancellation() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val source = File.createTempFile("print-src", ".pdf", ctx.cacheDir)
        val dest = File.createTempFile("print-out", ".pdf", ctx.cacheDir)
        val attrs = PrintAttributes.Builder().setMediaSize(PrintAttributes.MediaSize.ISO_A4).setMinMargins(PrintAttributes.Margins.NO_MARGINS).setResolution(PrintAttributes.Resolution("test","test",300,300)).setColorMode(PrintAttributes.COLOR_MODE_COLOR).build()
        try {
            val doc = PdfDocument(); try { repeat(4) { i -> val p = doc.startPage(PdfDocument.PageInfo.Builder(100,100,i+1).create()); p.canvas.drawColor(android.graphics.Color.rgb(i*60,0,0)); doc.finishPage(p) }; source.outputStream().use(doc::writeTo) } finally { doc.close() }
            for (pages in listOf(listOf(0,1,2,3),listOf(2),listOf(0,3))) {
                val ranges = if (pages.size==4) arrayOf(PageRange.ALL_PAGES) else pages.map { PageRange(it,it) }.toTypedArray()
                val actual = dest.outputStream().use { writePrintPages(ctx,source,attrs,ranges,it) {} }; assertEquals(pages,actual.flatMap { (it.start..it.end).toList() })
                PdfRenderer(ParcelFileDescriptor.open(dest,ParcelFileDescriptor.MODE_READ_ONLY)).use { renderer -> assertEquals(pages.size,renderer.pageCount); pages.forEachIndexed { ix, original -> renderer.openPage(ix).use { page -> val b=android.graphics.Bitmap.createBitmap(40,40,android.graphics.Bitmap.Config.ARGB_8888); try { page.render(b,null,null,PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY); assertEquals((original*60).toDouble(),android.graphics.Color.red(b.getPixel(20,20)).toDouble(),3.0) } finally { b.recycle() } } } }
            }
            val out=ByteArrayOutputStream(); assertThrows(android.os.OperationCanceledException::class.java) { writePrintPages(ctx,source,attrs,arrayOf(PageRange.ALL_PAGES),out) { if(out.size()>0) throw android.os.OperationCanceledException() } }
        } finally { source.delete(); dest.delete() }
    }
}
