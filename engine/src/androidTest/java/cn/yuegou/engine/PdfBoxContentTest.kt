package cn.yuegou.engine

import android.content.Context
import com.tom_roush.pdfbox.pdmodel.*
import com.tom_roush.pdfbox.pdmodel.encryption.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.Locale

@RunWith(AndroidJUnit4::class)
class PdfBoxContentTest {
    private val ctx: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun fixture(): File {
        fun stream(s:String)="<< /Length ${s.length} >>\nstream\n$s\nendstream"
        val objects=listOf("<< /Type /Catalog /Pages 2 0 R /Outlines 7 0 R /PageLabels << /Nums [0 << /S /r >>] >> /Dests << /here [3 0 R /Fit] >> >>",
            "<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
            "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 320 220] /CropBox [10 10 310 210] /Rotate 90 /Resources << /Font << /F1 4 0 R >> >> /Contents 5 0 R /Annots [9 0 R 10 0 R] >>",
            "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica /ToUnicode 6 0 R >>",stream("BT /F1 18 Tf 40 110 Td (AB) Tj ET"),
            stream("/CIDInit /ProcSet findresource begin 12 dict begin begincmap /CMapName /Test def /CMapType 2 def 1 begincodespacerange <00> <FF> endcodespacerange 2 beginbfchar <41> <4E2D> <42> <6587> endbfchar endcmap CMapName currentdict /CMap defineresource pop end end"),
            "<< /Type /Outlines /First 8 0 R /Last 8 0 R /Count 1 >>", "<< /Title (chapter) /Parent 7 0 R /Dest /here >>",
            "<< /Type /Annot /Subtype /Link /Rect [40 30 70 50] /Dest /here >>", "<< /Type /Annot /Subtype /Link /Rect [80 30 90 50] /A << /S /URI /URI (https://example.org/) >> >>")
        val bytes=buildString { append("%PDF-1.5\n"); val offsets=objects.mapIndexed { i,s -> length.also { append("${i+1} 0 obj\n$s\nendobj\n") } }; val xref=length
            append("xref\n0 ${objects.size+1}\n0000000000 65535 f \n"); offsets.forEach { append(String.format(Locale.ROOT,"%010d 00000 n \n",it)) }; append("trailer\n<< /Size ${objects.size+1} /Root 1 0 R >>\nstartxref\n$xref\n%%EOF\n") }
        return File.createTempFile("fixture",".pdf",ctx.cacheDir).apply { writeText(bytes,Charsets.US_ASCII) }
    }
    @Test fun parsesAndLocatesChineseTextAndNamedLinksOnRotatedCroppedPage() {
        PdfBoxContent.open(ctx,fixture()).use { d ->
            assertEquals(listOf("i"),d.labels()); assertEquals(ContentOutline("chapter",0,ContentTarget.Page(1)),d.outline().single())
            val p=d.page(1); assertEquals(2,p.links.size); assertEquals(ContentTarget.Page(1),p.links.first().target); assertEquals(ContentRect(.1f,.1f,.2f,.2f),p.links.first().rect)
            assertEquals(ContentTarget.Web("https://example.org/"),p.links.last().target)
            val hit=p.search("中文").single(); assertEquals("中文",hit.text); assertEquals(2,hit.rects.size)
            val r=hit.rects.first(); assertEquals(.5f,r.left,.001f);assertEquals(.1f,r.top,.001f); assertEquals("中",p.selectAt((r.left+r.right)/2,(r.top+r.bottom)/2)?.text)
        }
    }
    @Test fun longPressAndHandleDragSelectRotatedChineseWithoutTappingOrScrolling() {
        val inst=InstrumentationRegistry.getInstrumentation(); val file=fixture()
        val session=PdfContentSession(ctx,file)
        val parsed=kotlinx.coroutines.runBlocking { session.page(1) }
        val initial=parsed.search("中").single(); val end=parsed.search("文").single()
        val ready=java.util.concurrent.CountDownLatch(1); val pressed=java.util.concurrent.CountDownLatch(1)
        var view:PdfView?=null; var taps=0; var text=""; var motions=0
        var time=0L
        fun touch(action:Int,x:Float,y:Float) {
            val now=android.os.SystemClock.uptimeMillis(); if(action==0) time=now
            android.view.MotionEvent.obtain(time,now,action,x,y,0).also { view!!.onTouchEvent(it); it.recycle() }
        }
        try {
            inst.runOnMainSync { view=PdfView(ctx).apply {
                layout(0,0,600,650); setCrop(PdfRegion(.1f,.05f,.9f,.95f)); open(file,1){ ready.countDown() }
                onPageTap={_,_,_->taps++}; onReaderMotion={motions++}
                onPageLongPress={_,x,y->setSelection(parsed,selectAtTouch(parsed,x,y)); pressed.countDown()}
                onSelectionChanged={text=it?.text.orEmpty()}
            } }
            assertTrue(ready.await(8,java.util.concurrent.TimeUnit.SECONDS))
            inst.runOnMainSync {
                val r=initial.rects.single();val p=view!!.pageToScreen(1,(r.left+r.right)/2,(r.top+r.bottom)/2)!!
                touch(0,p.x,p.y)
            }
            assertTrue(pressed.await(4,java.util.concurrent.TimeUnit.SECONDS))
            inst.runOnMainSync {
                val v=view!!;val a=initial.rects.single();val b=end.rects.single()
                fun center(r:ContentRect)=v.pageToScreen(1,(r.left+r.right)/2,(r.top+r.bottom)/2)!!
                val p=center(a);val q=center(b);touch(1,p.x,p.y)
                assertNotNull(v.selectionBounds())
                val tip=v.pageToScreen(1,a.right,a.bottom)!!;val dp=v.resources.displayMetrics.density
                val x=tip.x+8*dp;val y=tip.y+9*dp
                touch(0,x,y);touch(2,x+q.x-p.x,y+q.y-p.y);touch(1,x+q.x-p.x,y+q.y-p.y)
                assertEquals("中文",text);assertEquals(0,taps);assertEquals(0,motions)
                v.setSelection(null,null);assertNull(v.selectionBounds())
                // Exercise the real handle path with one glyph just beyond the reading crop.
                val visible = ContentRect(.44f,.18f,.47f,.21f)
                val hidden = ContentRect(.501f,.18f,.53f,.21f)
                val adjacent = ContentPage(1,"甲乙",listOf(Glyph(0,1,visible),Glyph(1,2,hidden)),emptyList())
                v.setCrop(PdfRegion(0f,0f,.5f,1f))
                val selected = adjacent.select(0,1)!!
                v.setSelection(adjacent,selected); text = selected.text
                val knob = v.pageToScreen(1,visible.right,visible.bottom)!!
                val knobX = (knob.x+8*dp).coerceIn(0f,v.width.toFloat())
                val knobY = (knob.y+9*dp).coerceIn(0f,v.height.toFloat())
                touch(0,knobX,knobY); touch(2,v.width+32*dp,knobY); touch(1,v.width+32*dp,knobY)
                assertEquals("甲",text); assertEquals(0,motions); assertEquals(0,taps)
            }
        } finally { inst.runOnMainSync { view?.dispose() }; session.close(); file.delete() }
        try { kotlinx.coroutines.runBlocking { session.page(1) }; fail("closed session returned a page") }
        catch (_:java.util.concurrent.CancellationException) {}
    }
    @Test fun restrictedDocumentStillHasNavigationButNoTextOrAnnotationPermission() {
        val file=fixture(); val encrypted=File.createTempFile("restricted",".pdf",ctx.cacheDir)
        PDDocument.load(file).use { d -> val access=AccessPermission().apply { setCanExtractContent(false);setCanModifyAnnotations(false) };d.protect(StandardProtectionPolicy("owner-secret","",access));d.save(encrypted) }
        PdfBoxContent.open(ctx,encrypted).use { d -> assertEquals(ContentPermissions(false,false),d.permissions);assertTrue(d.page(1).text.isEmpty());assertTrue(d.page(1).links.isNotEmpty()) }
    }
    @Test fun protectedContentIsLazyAndKeepsOriginalPermissionsAfterParsing() = kotlinx.coroutines.runBlocking {
        val source = fixture()
        val missing = File(ctx.cacheDir, "missing-original.pdf")
        try {
            for (allow in listOf(false, true)) {
                val revoked = java.util.concurrent.atomic.AtomicBoolean()
                val opens = java.util.concurrent.atomic.AtomicInteger()
                val proxy = ProtectedContent({
                    if (revoked.get()) throw java.io.IOException("会话已撤销")
                    allow
                }, {
                    opens.incrementAndGet()
                    android.os.ParcelFileDescriptor.open(source, android.os.ParcelFileDescriptor.MODE_READ_ONLY)
                })
                PdfContentSession(ctx, missing, protected = proxy).use { session ->
                    assertEquals(ContentPermissions(allow, false), session.permissions())
                    assertEquals(0, opens.get())
                    if (!allow) {
                        assertTrue(session.protectedMarks().isEmpty())
                        assertEquals(0, opens.get())
                    }
                    assertEquals(listOf("i"), session.labels())
                    assertEquals("chapter", session.outline().single().title)
                    assertEquals(allow, session.page(1).text.isNotBlank())
                    if (!allow) {
                        try { session.search("中文"); fail("forbidden extraction") }
                        catch (_: IllegalStateException) {}
                    } else assertTrue(session.protectedMarks().isEmpty())
                    assertEquals(1, opens.get())
                    revoked.set(true)
                    try { session.page(1); fail("revoked proxy was used") }
                    catch (_: java.io.IOException) {}
                }
            }
        } finally { source.delete() }
    }
    @Test fun rejectsUnsafeUrlsAndPreservesCjkWhitespaceOffsets() {
        listOf("file:///tmp/test","javascript:alert(1)","https://safe.example@elsewhere.example/").forEach { assertNull(webTarget(it)) }
        val p=ContentPage(2,"中 \n文",emptyList(),emptyList());assertEquals(4,p.search("中文").single().end);assertTrue(p.search("无").isEmpty())
    }
}
