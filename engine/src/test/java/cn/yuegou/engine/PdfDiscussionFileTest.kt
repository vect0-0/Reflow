package cn.yuegou.engine

import com.tom_roush.pdfbox.cos.*
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PdfDiscussionFileTest {
    @get:Rule val temp = TemporaryFolder()
    private fun file() = temp.newFile()
    private val box = ContentRect(.25f,.25f,.5f,.5f)
    private val creation = 1690000000789L
    private fun pageFile() = file().also { out -> PDDocument().use { it.addPage(PDPage()); it.save(out) } }
    private fun list(file: File) = PdfAnnotations.readFile(file).associateBy { it.id }
    private fun apply(file: File, marks: List<NativeMark> = emptyList(), deletes: Set<String> = emptySet()) = file().also {
        PdfAnnotations.applyToFile(file,it,marks,deletes)
    }
    private fun array(vararg floats: Float) = COSArray().apply { setFloatArray(floats) }
    private val quad = floatArrayOf(110f,510f,210f,520f,108f,490f,208f,500f)
    private fun annot(subtype: String, text: String?) = COSDictionary().apply {
        setName("Type","Annot"); setName("Subtype",subtype); setString("Contents",text)
        setItem("Rect",array(108f,490f,210f,520f))
    }
    private fun foreign(locked: String? = null, collide: Boolean = false): File = file().also { out ->
        PDDocument().use { doc ->
            val page = PDPage(); doc.addPage(page)
            val highlight = annot("Highlight","外部评论𠀀").apply {
                if (locked == "highlight") setInt("F",128)
                setItem("QuadPoints",array(*quad)); setString("T","外部作者"); setString("CreationDate","D:20230806070809Z")
                setString("ForeignKey","keep"); setString("RC","<p>rich</p>"); setString("NM","same")
                if (collide) setString("ReflowMarkID","known")
            }
            val popup = annot("Popup",null).apply { setItem("Parent",highlight) }
            highlight.setItem("Popup",popup)
            val child = annot("Text","foreign reply").apply {
                if (locked == "reply") setInt("F",512)
                setItem("IRT",highlight); setItem("Rect",array(0f,0f,0f,0f)); setString("NM","same")
                setString("T","Alice"); setString("ForeignKey","keep reply") // omitted /RT defaults to /R
            }
            val deep = annot("Text","reply to reply").apply { setItem("IRT",child); setName("RT","R") }
            val unsupported = annot("Underline",null).apply { setItem("QuadPoints",array(*quad)); setString("ForeignKey","underline") }
            val annots = COSArray().apply { add(deep); add(child); add(unsupported); add(highlight); add(popup) }
            if (collide) annots.add(annot("Text","unrelated").apply { setString("ReflowMarkID",legacyDiscussionId("known")) })
            page.cosObject.setItem("Annots",annots); doc.save(out)
        }
    }
    @Test fun writesIndependentRootMetadataAndReplyReferencesInAnyOrder() {
        val root = NativeMark("root",1,"discussion",listOf(box),"讨论𠀁",0xff2277aa.toInt(),author="作者𠀀",createdAt=creation,quote="所选文字")
        val note = root.copy(id="note",kind="note",quote=null)
        val reply = root.copy(id="reply",kind="reply",parentId=root.id,rects=emptyList())
        val deep = reply.copy(id="deep",parentId=reply.id)
        val noteReply = reply.copy(id="noteReply",parentId=note.id)
        val marks = listOf(deep,noteReply,reply,note,root)
        val first = apply(pageFile(),marks)
        assertEquals(marks.associateBy { it.id },list(first))
        PDDocument.load(first).use { doc ->
            val byId = doc.getPage(0).annotations.associateBy { it.annotationName }
            val a = byId.getValue(root.id)
            assertEquals("Underline",a.subtype); assertTrue(a.isPrinted); assertEquals(root.body,a.contents)
            assertEquals(8,a.cosObject.getCOSArray(COSName.QUADPOINTS).size())
            assertEquals(root.author,a.cosObject.getString("T")); assertEquals(creation/1000*1000,a.cosObject.getDate("CreationDate").timeInMillis)
            assertTrue(a.normalAppearanceStream.contents.bufferedReader().use { "S" in it.readLines() })
            assertFalse(a.cosObject.containsKey("IRT")); assertEquals("Text", byId.getValue(note.id).subtype)
            for (m in listOf(reply,deep,noteReply)) {
                val child = byId.getValue(m.id); assertEquals("Text",child.subtype); assertFalse(child.isPrinted)
                assertEquals("R",child.cosObject.getNameAsString("RT"))
                assertTrue(child.cosObject.getItem("IRT") is COSObject)
                assertSame(byId.getValue(m.parentId!!).cosObject,child.cosObject.getDictionaryObject("IRT"))
                assertFalse(child.normalAppearanceStream.contents.bufferedReader().use { it.readLines().any { op -> op in listOf("f","S","Do") } })
            }
        }
        assertEquals(list(first),list(apply(first,marks)))
        val removed = apply(first,deletes=setOf(root.id)); assertEquals(setOf(note.id,noteReply.id), list(removed).keys)
    }
    @Test fun importsAndConvertsForeignLegacyGraphWithoutGhostsAcrossTwoExports() {
        val source = foreign(); val bytes = source.readBytes()
        val before = list(source); assertEquals(4,before.size)
        val highlight = before.values.single { it.kind == "highlight" }; assertNull(highlight.body)
        val root = before.getValue(legacyDiscussionId(highlight.id)); assertEquals(highlight.rects,root.rects)
        assertEquals("外部评论𠀀",root.body); assertEquals("外部作者",root.author); assertNotNull(root.createdAt)
        val reply = before.values.single { it.body == "foreign reply" }; assertEquals(root.id,reply.parentId)
        val deep = before.values.single { it.body == "reply to reply" }; assertEquals(reply.id,deep.parentId)
        val (review,paper) = PdfAnnotations.reviewFile(source,"",file()) {}
        assertEquals(before,review.associateBy { it.id })
        PDDocument.load(paper).use { assertEquals("underline",it.getPage(0).annotations.single().cosObject.getString("ForeignKey")) }
        val first = apply(source,before.values.toList()); assertArrayEquals(bytes,source.readBytes())
        assertEquals(before,list(first)); assertEquals(before,list(apply(first,before.values.toList())))
        PDDocument.load(first).use { doc ->
            val annots = doc.getPage(0).annotations
            val h = annots.single { it.subtype == "Highlight" }.cosObject
            val d = annots.single { it.subtype == "Underline" && it.contents != null }.cosObject
            val popup = annots.single { it.subtype == "Popup" }.cosObject
            assertNull(h.getString("Contents")); assertNull(h.getItem("RC")); assertNull(h.getItem("Popup"))
            assertEquals("keep",h.getString("ForeignKey")); assertArrayEquals(quad,d.getCOSArray(COSName.QUADPOINTS).toFloatArray(),0f)
            assertEquals("<p>rich</p>",d.getString("RC")); assertSame(d,popup.getDictionaryObject("Parent")); assertSame(popup,d.getDictionaryObject("Popup"))
            val c = annots.single { it.contents == "foreign reply" }.cosObject
            assertSame(d,c.getDictionaryObject("IRT")); assertEquals("keep reply",c.getString("ForeignKey"))
        }
        val justDiscussion = apply(source,deletes=setOf(highlight.id))
        assertEquals(before-highlight.id,list(justDiscussion)); assertEquals(before-highlight.id,list(apply(justDiscussion)))
        val justHighlight = apply(source,deletes=setOf(root.id)); assertEquals(mapOf(highlight.id to highlight),list(justHighlight))
        PDDocument.load(justHighlight).use { assertEquals(2,it.getPage(0).annotations.size) }
    }
    @Test fun locksPreserveLegacyObjectsAndIdentityWhileUnrelatedOutputSucceeds() {
        for (mode in listOf("highlight","reply")) {
            val input = foreign(mode); val original = list(input)
            val out = apply(input,original.values.toList()); assertEquals(original,list(out)); assertEquals(original,list(apply(out)))
            PDDocument.load(out).use { doc ->
                val annots = doc.getPage(0).annotations
                val protected = annots.single { it.cosObject.lockedMark() }
                assertNull(protected.cosObject.getString("ReflowMarkID")); assertEquals("外部评论𠀀",annots.single { it.subtype == "Highlight" }.contents)
                assertFalse(annots.any { it.subtype == "Underline" && it.contents != null })
            }
            val root = original.values.single { it.kind == "discussion" }
            assertThrows(SecurityException::class.java) { apply(out,listOf(root.copy(body="edit"))) }
            assertThrows(SecurityException::class.java) { apply(out,deletes=setOf(root.id)) }
        }
    }
    @Test fun flatteningForeignReplyWithItsOwnAppearanceOmitsThePageIcon() {
        val note = NativeMark("note",1,"note",listOf(box),"root",-1)
        val input = apply(pageFile(),listOf(note,note.copy(id="child",body="reply")))
        PDDocument.load(input).use { doc ->
            val page = doc.getPage(0)
            val parent = page.annotations.single { it.annotationName == "note" }
            val reply = page.annotations.single { it.annotationName == "child" }
            reply.cosObject.setItem("IRT",parent); reply.cosObject.setName("RT","R")
            assertTrue(reply.isPrinted); assertNotNull(reply.normalAppearanceStream)
            // Keep just the reply on this sheet so every form-drawing instruction would be its icon.
            page.annotations = listOf(reply)
            PdfConvert.flattenVisible(doc,page,true) {}
            assertFalse(page.contents.bufferedReader().use { "Do" in it.readText() })
        }
    }

    @Test fun reviewIncludesNoViewReplyAndExcludesDescendantsOfHiddenThreads() {
        val input = foreign()
        for (hidden in listOf(false,true)) {
            val annotated = file()
            PDDocument.load(input).use { doc ->
                val annot = doc.getPage(0).annotations
                annot.single { it.contents == "foreign reply" }.isNoView = true
                annot.single { it.subtype == "Highlight" }.isHidden = hidden
                doc.save(annotated)
            }
            val (marks,_) = PdfAnnotations.reviewFile(annotated,"",file()) {}
            if (hidden) assertTrue(marks.isEmpty()) else assertEquals(4,marks.size)
        }
    }

    @Test fun conflictingProducerIdAndInvalidReplyUpdatesAreHandledTransactionally() {
        val original = foreign(collide=true); val projected = list(original)
        assertEquals("unrelated",projected[legacyDiscussionId("known")]?.body)
        val root = projected.values.single { it.kind == "discussion" }; assertNotEquals(legacyDiscussionId("known"),root.id)
        assertEquals(projected,list(apply(original))); assertEquals(projected,list(apply(apply(original))))
        val reply = root.copy(id="new",kind="reply",parentId="absent")
        val output = file().apply { writeText("last valid version") }
        for (upserts in listOf(listOf(reply), listOf(reply.copy(parentId="new")),listOf(reply.copy(parentId="other"),reply.copy(id="other",parentId="new")))) {
            assertThrows(IllegalArgumentException::class.java) { PdfAnnotations.applyToFile(original,output,upserts,emptySet()) }
            assertEquals("last valid version",output.readText())
        }
    }
}
