package cn.yuegou.engine

import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.encryption.AccessPermission
import com.tom_roush.pdfbox.pdmodel.encryption.StandardProtectionPolicy
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files

class PdfAnnotationsFileTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun savesAllKindsAsNativeObjectsAndPreservesIdentityWhenPagesMove() {
        val source = temp.newFile("original.pdf")
        PDDocument().use { doc ->
            doc.addPage(PDPage())
            doc.addPage(PDPage().apply { rotation = 90; cropBox = PDRectangle(10f,20f,200f,100f) })
            doc.save(source)
        }
        val original = source.readBytes()
        val stage = temp.newFile("reader-stage.pdf")
        val box = ContentRect(.25f,.25f,.5f,.5f)
        val highlight = NativeMark("highlight-1",2,"highlight",listOf(box),null,0x66ffe400)
        val ink = NativeMark("ink-1",2,"ink",emptyList(),null,0xff004400.toInt(),
            listOf(listOf(.125f to .25f,.75f to .5f),listOf(.5f to .75f,.5f to .875f)))
        val note = NativeMark("note-1",1,"note",listOf(box),"便签",0xff2222dd.toInt())
        PdfAnnotations.applyToFile(source,stage,listOf(highlight,note,ink),emptySet())
        assertArrayEquals(original, source.readBytes())
        val marks = PdfAnnotations.readFile(stage).associateBy { it.id }
        assertEquals(highlight, marks[highlight.id]); assertEquals(note, marks[note.id])
        assertEquals(ink.lines, marks.getValue(ink.id).lines)
        val moved = temp.newFile("reordered.pdf")
        PDDocument.load(stage).use { doc ->
            for (page in doc.pages) for (a in page.annotations) {
                assertTrue(a.isPrinted)
                assertTrue(a.normalAppearanceStream.contents.use { it.readBytes() }.isNotEmpty())
            }
            val quad = doc.getPage(1).annotations.first { it.subtype == "Highlight" }.cosObject.getCOSArray(COSName.QUADPOINTS)
            assertArrayEquals(floatArrayOf(60f,45f,60f,70f,110f,45f,110f,70f),quad.toFloatArray(),.00001f)
            val page = doc.getPage(0)
            doc.pages.remove(0); doc.pages.add(page); doc.save(moved)
        }
        val movedMarks = PdfAnnotations.readFile(moved).associateBy { it.id }
        assertEquals(highlight.copy(page=1), movedMarks[highlight.id]); assertEquals(note.copy(page=2), movedMarks[note.id])
        val output = temp.newFile("edited.pdf")
        PdfAnnotations.applyToFile(moved,output,listOf(highlight.copy(page=1,color=0x6633ee00)),setOf(ink.id))
        val finalMarks = PdfAnnotations.readFile(output).associateBy { it.id }
        assertEquals(2,finalMarks.size); assertEquals(0x6633ee00,finalMarks[highlight.id]?.color); assertNull(finalMarks[highlight.id]?.body)
    }

    @Test fun checksExtractionAndAnnotationPermissionsBeforeWritingAnyDecryptedBytes() {
        val source = temp.newFile("protected.pdf")
        PDDocument().use { doc ->
            doc.addPage(PDPage())
            val access = AccessPermission().apply { setCanExtractContent(false); setCanModifyAnnotations(false) }
            doc.protect(StandardProtectionPolicy("owner-key","reader-key",access)); doc.save(source)
        }
        val encryptedBytes = source.readBytes()
        val output = temp.newFile("existing.pdf").apply { writeText("previous version") }
        assertThrows(InvalidPasswordException::class.java) { PdfAnnotations.readFile(source,"wrong-key") }
        assertThrows(SecurityException::class.java) { PdfAnnotations.readFile(source,"reader-key") }
        assertTrue(PdfAnnotations.readFile(source,"owner-key").isEmpty())
        val mark = NativeMark("created",1,"note",emptyList(),"comment",-1)
        for (password in listOf("owner-key","reader-key")) {
            assertThrows(SecurityException::class.java) { PdfAnnotations.applyToFile(source,output,listOf(mark),emptySet(),password) }
        }
        assertArrayEquals(encryptedBytes,source.readBytes()); assertEquals("previous version",output.readText())
    }

    @Test fun certifiedDocumentRejectsAnnotationRewriteBeforeTouchingEitherFile() {
        val source = temp.newFile("certified.pdf")
        PDDocument().use { doc ->
            doc.addPage(PDPage()); doc.documentCatalog.cosObject.setItem(COSName.PERMS, com.tom_roush.pdfbox.cos.COSDictionary()); doc.save(source)
        }
        val before=source.readBytes(); val output=temp.newFile("last.pdf").apply { writeText("last saved") }
        assertThrows(IllegalArgumentException::class.java) {
            PdfAnnotations.applyToFile(source,output,listOf(NativeMark("x",1,"note",emptyList(),"中文",-1)),emptySet())
        }
        assertArrayEquals(before,source.readBytes()); assertEquals("last saved",output.readText())
    }

    @Test fun hardLinkedInputAndInvalidEditsCannotDamageEitherFile() {
        val source = temp.newFile("book.pdf")
        PDDocument().use { it.addPage(PDPage()); it.save(source) }
        val bytes = source.readBytes()
        val alias = temp.root.resolve("same.pdf")
        Files.createLink(alias.toPath(),source.toPath())
        assertThrows(IllegalArgumentException::class.java) { PdfAnnotations.applyToFile(source,alias,emptyList(),emptySet()) }
        val output = temp.newFile("previous.pdf").apply { writeText("previous") }
        val invalid = NativeMark("missing",2,"note",emptyList(),"comment",-1)
        assertThrows(IllegalArgumentException::class.java) { PdfAnnotations.applyToFile(source,output,listOf(invalid),emptySet()) }
        assertArrayEquals(bytes,alias.readBytes()); assertEquals("previous",output.readText())
    }
}
