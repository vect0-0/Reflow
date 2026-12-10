package cn.yuegou.engine

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.cos.*
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.encryption.AccessPermission
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException
import com.tom_roush.pdfbox.pdmodel.encryption.StandardProtectionPolicy
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Locale

@RunWith(AndroidJUnit4::class)
class PdfAnnotationsTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val files = mutableListOf<File>()
    private fun file() = File.createTempFile("native-mark-", ".pdf", ctx.cacheDir).also(files::add)
    @After fun clean() { files.forEach { it.delete() } }

    // Independently authored input, including a duplicate /NM, a direct annotation without /NM,
    // a nonzero CropBox, a foreign annotation and a content stream. All offsets in ASCII bytes.
    private fun fixture(): File {
        PDFBoxResourceLoader.init(ctx.applicationContext)
        val stream = "0 0 1 rg 40 50 10 20 re f"
        val objects = listOf(
            "<< /Type /Catalog /Pages 2 0 R >>",
            "<< /Type /Pages /Kids [3 0 R 4 0 R] /Count 2 /MediaBox [-20 0 200 200] /CropBox [-10 20 190 120] >>",
            "<< /Type /Page /Parent 2 0 R /Rotate 90 /Resources << >> /Annots [5 0 R 8 0 R] /Contents 9 0 R >>",
            "<< /Type /Page /Parent 2 0 R /Rotate 270 /Resources << >> /Annots [6 0 R 7 0 R << /Type /Annot /Subtype /Text /Rect [0 50 10 60] /Contents (direct) >>] >>",
            "<< /Type /Annot /Subtype /Highlight /NM (shared) /Rect [30 40 70 60] /QuadPoints [30 60 70 60 30 40 70 40] /C [1 1 0] /Contents (review) >>",
            "<< /Type /Annot /Subtype /Text /NM (shared) /Rect [20 50 36 66] /Contents <FEFF4FBF7B7E> >>",
            "<< /Type /Annot /Subtype /Ink /Rect [0 30 55 70] /InkList [[0 30 20 40] [40 50 55 70]] /C [0.25] >>",
            "<< /Type /Annot /Subtype /Stamp /NM (keep) /Rect [0 30 20 50] /Name /Draft /PrivateValue (foreign) >>",
            "<< /Length ${stream.length} >>\nstream\n$stream\nendstream"
        )
        val pdf = buildString {
            append("%PDF-1.5\n")
            val offsets = objects.mapIndexed { i, obj -> length.also { append("${i+1} 0 obj\n$obj\nendobj\n") } }
            val start = length
            append("xref\n0 ${objects.size+1}\n0000000000 65535 f \n")
            offsets.forEach { append(String.format(Locale.ROOT,"%010d 00000 n \n",it)) }
            append("trailer\n<< /Root 1 0 R /Size ${objects.size+1} >>\nstartxref\n$start\n%%EOF\n")
        }
        return file().apply { writeText(pdf, Charsets.US_ASCII) }
    }

    @Test fun importsExternalGeometryNamesStrokesAndUnicode() {
        val input = fixture()
        val marks = PdfAnnotations.read(ctx,input)
        assertEquals(5,marks.size)
        assertEquals(5,marks.distinctBy { it.id }.size)
        assertEquals(marks,PdfAnnotations.read(ctx,input))
        val highlight = marks.single { it.kind == "highlight" }
        assertEquals(1,highlight.page); assertNull(highlight.body)
        val discussion = marks.single { it.kind == "discussion" }
        assertEquals(legacyDiscussionId(highlight.id), discussion.id); assertEquals("review", discussion.body)
        assertEquals(ContentRect(.2f,.2f,.4f,.4f),highlight.rects.single())
        assertEquals("便签",marks.single { it.kind == "note" && it.body != "direct" }.body)
        val ink = marks.single { it.kind == "ink" }
        assertEquals(0xff404040.toInt(),ink.color); assertEquals(2,ink.lines.size)
        assertEquals(.9f,ink.lines[0][0].first,.0001f); assertEquals(.95f,ink.lines[0][0].second,.0001f)
    }

    @Test fun editsAndDeletesExactlyOneSourceAndRoundTripsNativePrintableObjects() {
        val input = fixture(); val original = input.readBytes(); val output = file()
        val before = PdfAnnotations.read(ctx,input)
        val old = before.single { it.kind == "highlight" }
        val deleted = before.single { it.body == "便签" }
        val selected = old.copy(color = 0x66ff8040,
            rects = listOf(ContentRect(.2f,.3f,.5f,.4f),ContentRect(.3f,.5f,.6f,.6f)))
        val note = NativeMark("new-note",2,"note",listOf(ContentRect(.1f,.1f,.2f,.2f)),"新增批注",0xff30a080.toInt())
        val strokes = listOf(listOf(.1f to .2f,.3f to .4f),listOf(.2f to .4f,.5f to .4f))
        val ink = NativeMark("new-ink",2,"ink",emptyList(),"落笔",0xff206090.toInt(),strokes)
        PdfAnnotations.apply(ctx,input,output,listOf(selected,note,ink),setOf(deleted.id))
        assertArrayEquals(original,input.readBytes())
        val result = PdfAnnotations.read(ctx,output)
        assertEquals(6,result.size); assertFalse(result.any { it.id == deleted.id })
        val highlight = result.single { it.id == selected.id }
        assertEquals(selected,highlight)
        assertEquals(note.body,result.single { it.id == note.id }.body)
        val importedLines = result.single { it.id == ink.id }.lines
        for ((expected,actual) in strokes.zip(importedLines)) for ((p,q) in expected.zip(actual)) {
            assertEquals(p.first,q.first,.00001f); assertEquals(p.second,q.second,.00001f)
        }
        PDDocument.load(output).use { doc ->
            val p = doc.getPage(0)
            val annot = p.annotations.single { it.subtype == "Highlight" }
            assertEquals("shared",annot.annotationName)
            val points = annot.cosObject.getCOSArray(COSName.QUADPOINTS).toFloatArray()
            assertArrayEquals(floatArrayOf(50f,40f,50f,70f,70f,40f,70f,70f,90f,50f,90f,80f,110f,50f,110f,80f),points,.001f)
            assertEquals("foreign",p.annotations.single { it.subtype == "Stamp" }.cosObject.getString("PrivateValue"))
            assertEquals("0 0 1 rg 40 50 10 20 re f",p.contents.bufferedReader().use { it.readText() })
            val appearanceMarks = p.annotations.filter { it.subtype == "Highlight" } + doc.getPage(1).annotations.filter { it.annotationName in setOf(note.id,ink.id) }
            assertEquals(3,appearanceMarks.size)
            for (a in appearanceMarks) {
                assertTrue(a.isPrinted); assertTrue(a.normalAppearanceStream.contents.use { it.readBytes() }.isNotEmpty())
                if (a.subtype == "Highlight") { assertNull(a.contents); continue }
                val encoded = (a.cosObject.getDictionaryObject(COSName.CONTENTS) as COSString).bytes
                assertArrayEquals(byteArrayOf(0xfe.toByte(),0xff.toByte()),encoded.copyOf(2))
            }
            val nativeInk = doc.getPage(1).annotations.single { it.annotationName == ink.id }.cosObject.getCOSArray(COSName.INKLIST)
            assertArrayEquals(floatArrayOf(150f,110f,110f,90f),(nativeInk.getObject(0) as COSArray).toFloatArray(),.001f)
        }
        val second = file()
        PdfAnnotations.apply(ctx,output,second,result,emptySet())
        assertEquals(result,PdfAnnotations.read(ctx,second))
    }

    @Test fun preventsPartialWritesOriginalAliasesAndEncryptedExport() {
        val input = fixture(); val original = input.readBytes()
        val output = file().apply { writeText("previous export") }
        val mark = PdfAnnotations.read(ctx,input).first()
        assertThrows(IllegalArgumentException::class.java) { PdfAnnotations.apply(ctx,input,input,listOf(mark),emptySet()) }
        assertThrows(IllegalArgumentException::class.java) { PdfAnnotations.apply(ctx,input,output,listOf(mark.copy(id="bad-page",page=7)),emptySet()) }
        val encrypted = file()
        PDDocument.load(input).use { doc ->
            val permissions = AccessPermission().apply { setCanExtractContent(false); setCanModifyAnnotations(false) }
            doc.protect(StandardProtectionPolicy("owner-secret","reader",permissions)); doc.save(encrypted)
        }
        val ciphertext = encrypted.readBytes()
        assertThrows(InvalidPasswordException::class.java) { PdfAnnotations.read(ctx,encrypted,"wrong") }
        assertThrows(SecurityException::class.java) { PdfAnnotations.read(ctx,encrypted,"reader") }
        for (password in listOf("reader","owner-secret")) {
            assertThrows(SecurityException::class.java) { PdfAnnotations.apply(ctx,encrypted,output,listOf(mark),emptySet(),password) }
        }
        assertArrayEquals(ciphertext,encrypted.readBytes()); assertArrayEquals(original,input.readBytes())
        assertEquals("previous export",output.readText())
    }
}
