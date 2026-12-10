package cn.yuegou.app

import android.graphics.RectF
import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import cn.yuegou.engine.*
import cn.yuegou.storage.*
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.cos.*
import com.tom_roush.pdfbox.pdmodel.*
import com.tom_roush.pdfbox.pdmodel.encryption.*
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.UUID

class PdfWorkspaceDeviceTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private val library = Library(app)
    private val books = mutableListOf<Book>()
    private val temps = mutableListOf<File>()
    private fun temp() = File.createTempFile("workspace-test-", ".pdf", app.cacheDir).also(temps::add)
    private val band = ContentRect(.1f,.2f,.4f,.3f)
    private val selected = ContentSelection(1,0,2,"原句",listOf(ContentRect(.1f,.2f,.3f,.3f)),listOf(band))
    private val green = 0x668BC34A

    @After fun cleanup() { books.forEach { library.remove(it.id) }; temps.forEach { it.delete() } }

    private fun document(legacyId: String? = null, encrypted: Boolean = false): File {
        PDFBoxResourceLoader.init(app)
        return temp().also { out -> PDDocument().use { doc ->
            doc.documentInformation.title = UUID.randomUUID().toString()
            val page = PDPage(); doc.addPage(page); doc.addPage(PDPage())
            if (legacyId != null) {
                val old = COSDictionary().apply {
                    setName("Type", "Annot"); setName("Subtype", "Highlight"); setString("ReflowMarkID", legacyId)
                    setString("Contents", "old body"); setString("T", "old author")
                    setItem("Rect", COSArray().apply { setFloatArray(floatArrayOf(10f,50f,40f,60f)) })
                    setItem("QuadPoints", COSArray().apply { setFloatArray(floatArrayOf(10f,60f,40f,60f,10f,50f,40f,50f)) })
                }
                page.cosObject.setItem("Annots", COSArray().apply { add(old) })
            }
            if (encrypted) doc.protect(StandardProtectionPolicy("owner", "reader", AccessPermission()))
            doc.save(out)
        } }
    }

    private suspend fun import(file: File, encrypted: Boolean = false) =
        library.importPdf(Uri.fromFile(file), if (encrypted) "reader".toCharArray() else null).also(books::add)

    private suspend fun open(book: Book): PdfWorkspace = PdfWorkspace.open(app, book).also {
        it.loaded(PdfAnnotations.read(app, it.file, if (book.encrypted) "reader" else ""))
    }

    @Test fun sameSelectionStageExportDeleteReopen() = runBlocking {
        val src = document(); val bytes = src.readBytes(); val book = import(src)
        val ids = open(book).use { w ->
            val h = w.highlight(selected, green); val d = w.discuss(selected,"初稿","张三"); val r = w.reply(d,"回复","李四")
            assertEquals(listOf(band), h.rects); assertTrue(AnnotationStore(app).all(book.id).isEmpty())
            assertTrue(PdfAnnotations.read(app,w.savedForDelivery()).isEmpty())
            val embedded = w.materialize(); val draft = temp()
            PdfWorkshop.assemble(app,listOf(Sheet(embedded,2),Sheet(embedded,1,90)),draft)
            w.stage(draft, listOf(2,1)); w.loaded(PdfAnnotations.read(app,draft))
            assertEquals(setOf(2),w.visible().map { it.page }.toSet())
            assertEquals(3,w.visible().size)
            val root = w.visible().single { it.id == d.id }; w.update(root,root.copy(body="修订"))
            w.save(); listOf(h.id,d.id,r.id)
        }
        val (hid, did, rid) = ids
        open(book).use { w ->
            val rows = AnnotationStore(app).all(book.id).associateBy { it.id }
            assertEquals(ids.toSet(), rows.keys); assertTrue(rows.values.all { it.page == 2 })
            assertEquals(green, rows.getValue(hid).color); assertNull(rows.getValue(hid).body)
            assertEquals("修订", rows.getValue(did).body); assertEquals("张三", rows.getValue(did).author)
            assertEquals("原句", rows.getValue(did).quote); assertEquals("李四",rows.getValue(rid).author)
            val marks = w.visible().associateBy { it.id }; assertEquals(did,marks.getValue(rid).parentId)
            assertEquals(rows.getValue(rid).createdAt,marks.getValue(rid).createdAt)
            w.update(marks.getValue(did),null)
            assertEquals(listOf(hid),w.visible().map { it.id })
            assertEquals(3,PdfAnnotations.read(app,w.savedForDelivery()).size)
            assertEquals(listOf(hid),PdfAnnotations.read(app,w.materialize()).map { it.id }); w.save()
        }
        open(book).use { assertEquals(listOf(hid),it.visible().map { m -> m.id }) }
        assertEquals(listOf(hid),AnnotationStore(app).all(book.id).map { it.id })
        assertArrayEquals(bytes,library.file(book.id).readBytes())
    }

    @Test fun oldSavedCombinedHighlightAndIndexedSelectionStayIndependent() = runBlocking {
        val id = "persisted-highlight"; val rootId = legacyDiscussionId(id)
        val original = document(); val bytes = original.readBytes(); val book = import(original)
        val work = WorkingPdfStore(app); val (saved, local) = work.openWorkspace(book)
        val box = listOf(RectF(band.left,band.top,band.right,band.bottom))
        // Exactly the index shape left by the v7 -> v8 migration, alongside a still-v7 PDF.
        val rows = listOf(TextAnnotation(id,1,0,2,"原句",box,null,17,19,green),
            TextAnnotation(rootId,1,0,2,"原句",box,"old body",17,19,green))
        val stage = work.stage(book); document(id).copyTo(stage,overwrite=true)
        work.publish(book,saved.revision,stage,2,emptyList(),listOf(1,2),WorkspaceAnnotations(local,rows))
        open(book).use { w ->
            val h = w.visible().single { it.id == id }; val d = w.visible().single { it.id == rootId }
            assertNull(h.body); assertEquals("old body",d.body); assertEquals("old author",d.author); assertEquals("原句",d.quote)
            w.reply(d,"new child","Reader"); w.update(h,null)
            assertEquals(setOf(id,rootId),PdfAnnotations.read(app,w.savedForDelivery()).map { it.id }.toSet())
            w.save()
        }
        open(book).use { w ->
            val marks = w.visible(); assertEquals(2,marks.size)
            assertEquals(rootId,marks.single { it.kind == "reply" }.parentId)
            val root = marks.single { it.kind == "discussion" }; w.update(root,null); w.save()
        }
        open(book).use { assertTrue(it.visible().isEmpty()); assertTrue(PdfAnnotations.read(app,it.savedForDelivery()).isEmpty()) }
        assertTrue(AnnotationStore(app).all(book.id).isEmpty()); assertArrayEquals(bytes,library.file(book.id).readBytes())
    }

    @Test fun staleRevisionZeroLocalRowsAbortPublishWithoutLosingEitherEdit() = runBlocking {
        val src = document(); val book = import(src)
        open(book).use { w ->
            val draft = w.discuss(selected,"待保存","甲")
            val other = AnnotationStore(app).add(book.id,2,0,1,"乙",listOf(RectF(.1f,.2f,.4f,.3f)),color=green)
            assertThrows(IllegalStateException::class.java) { runBlocking { w.save() } }
            assertTrue(w.dirty); assertEquals(listOf(draft.id),w.visible().map { it.id })
            assertEquals(0L,WorkingPdfStore(app).current(book).revision)
            assertEquals(listOf(other),AnnotationStore(app).all(book.id).map { it.id })
            assertArrayEquals(src.readBytes(),library.file(book.id).readBytes())
        }
        open(book).use { w ->
            val h = w.visible().single(); assertEquals("乙", h.quote); assertEquals(green,h.color)
            assertEquals(listOf(h.id),PdfAnnotations.read(app,w.savedForDelivery()).map { it.id })
            w.update(h,null); w.save()
        }
        open(book).use { w -> assertTrue(w.visible().isEmpty()) }
    }

    @Test fun encryptedDiscussionsReopenAndStaleRootDeleteCannotOrphanNewReplies() = runBlocking {
        val source = document("native", encrypted=true); val bytes = source.readBytes(); val book = import(source,true)
        ReadingMarks(app).setNote(book.id,2,"旧整页便签")
        open(book).use { w ->
            val root = w.discuss(selected,"本地讨论","甲"); w.reply(root,"第一条","乙"); w.highlight(selected,green)
            val imported = w.visible().single { it.kind == "discussion" && it.id != root.id }; assertFalse(w.editable(imported))
            w.reply(imported,"给原件批注的回复","丙")
            val pageNote = w.visible().single { it.kind == "note" }; assertTrue(w.editable(pageNote))
            w.update(pageNote,pageNote.copy(body="已改整页便签")); w.save()
            assertArrayEquals(bytes,w.savedForDelivery().readBytes())
        }
        open(book).use { stale ->
            val root = stale.visible().single { it.body == "本地讨论" }
            assertEquals("甲",root.author); assertEquals("原句",root.quote); assertNotNull(root.createdAt)
            stale.update(root,null)
            open(book).use { concurrent -> concurrent.reply(concurrent.visible().single { it.id == root.id },"并发回复","丁"); concurrent.save() }
            assertThrows(IllegalStateException::class.java) { runBlocking { stale.save() } }
            assertTrue(stale.dirty)
        }
        open(book).use { w ->
            val root = w.visible().single { it.body == "本地讨论" }
            assertEquals(setOf("乙","丁"),w.visible().filter { it.parentId == root.id }.map { it.author }.toSet())
            w.update(root,null); w.save()
        }
        open(book).use { w ->
            assertEquals(setOf("old body", "给原件批注的回复", "已改整页便签"),w.visible().mapNotNull { it.body }.toSet())
            assertEquals(2,w.visible().count { it.kind == "highlight" }); assertEquals(0L,w.saved.revision)
            assertEquals(library.file(book.id),w.savedForDelivery())
        }
        assertFalse(File(app.filesDir,"working/${book.id}").exists()); assertArrayEquals(bytes,library.file(book.id).readBytes())
    }
}
