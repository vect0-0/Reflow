package cn.yuegou.storage

import android.graphics.pdf.PdfDocument
import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class LibraryTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext
    private val library = Library(app)
    private val sources = File(app.cacheDir, "test-pdf-sources")

    @Before fun setup() {
        library.list().forEach { library.remove(it.id) }
        sources.mkdirs()
    }

    @After fun cleanup() {
        library.list().forEach { library.remove(it.id) }
        sources.deleteRecursively()
    }

    private fun pdf(path: String, count: Int): File = File(sources, path).also { file ->
        file.parentFile!!.mkdirs()
        val doc = PdfDocument()
        try {
            repeat(count) { i ->
                val page = doc.startPage(PdfDocument.PageInfo.Builder(20, 20, i + 1).create())
                page.canvas.drawColor(android.graphics.Color.BLUE)
                doc.finishPage(page)
            }
            file.outputStream().use(doc::writeTo)
        } finally { doc.close() }
    }

    private suspend fun import(file: File) = library.importPdf(Uri.fromFile(file))

    @Test fun manualReencodingAndIndexRepairPreserveOriginalAndByteAnchors() = runBlocking {
        val source = File(sources,"encoding.txt")
        source.writeText("跨界定位x suffix\nsecond\nthird")
        val uri = Uri.fromFile(source)
        val first = library.collect(uri, encoding = "GB18030")
        assertEquals("GB18030",library.collect(uri).encoding)
        val from = library.textIndex(first).use { it[1].text.indexOf("suffix") }
        assertTrue(from > 6)
        library.progress(first,1,from)
        val marks = ReadingMarks(app)
        marks.setBookmark(first.id,2,true)
        library.saveNote(PersonalNote(first.id,1,first.revision,body="same bytes",quote="suffix\nsecond",
            start=from,end=6,endPage=2))
        library.saveNote(PersonalNote(first.id,1,first.revision,body="changed text",start=0,end=1))
        val fixed = library.collect(uri,encoding = "UTF-8")
        assertEquals(first.itemId,fixed.itemId)
        assertEquals(first.revision + 1,fixed.revision)
        assertEquals(first.lastOpened,fixed.lastOpened)
        assertEquals("UTF-8",fixed.encoding)
        assertEquals(6,fixed.offset)
        assertEquals(fixed.revision,library.collect(uri,encoding = "UTF-8").revision)
        library.saveNote(PersonalNote(fixed.id,2,fixed.revision,body="unable to confirm",quote="other",start=0,end=5))
        // Simulate an outdated count paired with an evicted or damaged index.
        LibraryCatalog.get(app).writableDatabase.execSQL("UPDATE books SET pages=2 WHERE id=?",arrayOf(first.id))
        val repaired = library.reopen(first.id)
        assertEquals(3,repaired.pages)
        assertEquals(6,repaired.offset)
        assertEquals(fixed.revision + 1,repaired.revision)
        assertEquals(listOf(2),marks.bookmarks(first.id))
        val notes = library.notes(first.id)
        val mapped = notes.single { it.body == "same bytes" }
        assertEquals(1,mapped.page)
        assertEquals(2,mapped.endPage)
        assertEquals(6,mapped.start)
        assertEquals(repaired.revision,mapped.revision)
        assertNull(notes.single { it.body == "changed text" }.page)
        assertNull(notes.single { it.body == "unable to confirm" }.page)
        assertArrayEquals(source.readBytes(),library.file(repaired).readBytes())
        assertThrows(IllegalStateException::class.java) { library.progress(first,1,0) }
        Unit
    }

    @Test fun reencodingDoesNotCollapseTwoBlockBookmarksOrMoveParagraphNotes() = runBlocking<Unit> {
        val source = File(sources, "block-boundary.txt")
        source.writeText("x".repeat(4094) + "中中")
        val uri = Uri.fromFile(source)
        val old = library.collect(uri, encoding = "UTF-8")
        val marks = ReadingMarks(app)
        marks.setBookmark(old.id, 1, true)
        marks.setBookmark(old.id, 2, true)
        library.saveNote(PersonalNote(old.id, 2, old.revision, body = "second block"))
        val current = library.collect(uri, encoding = "GB18030")
        assertEquals(listOf(1), marks.bookmarks(current.id))
        assertEquals(listOf(old.revision to 2), marks.unmappedBookmarks(current.id))
        val note = library.notes(current.id).single()
        assertEquals("second block", note.body)
        assertNull(note.page)
    }

    private fun locked(source: File, outputName: String, restricted: Boolean): File {
        com.tom_roush.pdfbox.android.PDFBoxResourceLoader.init(app)
        val output = File(sources, outputName)
        com.tom_roush.pdfbox.pdmodel.PDDocument.load(source).use { doc ->
            val permissions = com.tom_roush.pdfbox.pdmodel.encryption.AccessPermission()
            if (restricted) permissions.setCanExtractContent(false)
            val policy = com.tom_roush.pdfbox.pdmodel.encryption.StandardProtectionPolicy("test-owner", "read-pass", permissions)
            policy.encryptionKeyLength = 128
            doc.protect(policy); doc.save(output)
        }
        return output
    }

    @Test fun passwordSessionRendersOriginalPageAndStoresOnlyCiphertext() = runBlocking {
        val source = locked(pdf("blue.pdf", 2), "locked.pdf", false)
        val uri = Uri.fromFile(source)
        val incorrect = assertThrows(PdfPasswordException::class.java) { runBlocking { library.importPdf(uri, "wrong".toCharArray()) } }
        assertTrue(incorrect.wrongPassword)
        assertTrue(library.list().isEmpty())
        val pass = "read-pass".toCharArray()
        val book = library.importPdf(uri, pass)
        assertTrue(book.encrypted)
        assertThrows(IllegalStateException::class.java) {
            library.saveNote(PersonalNote(book.id, 1, 0, body = "不应持久化"))
        }
        assertTrue(library.notes().isEmpty())
        assertEquals(book, library.list().single())
        val local = library.file(book.id)
        assertArrayEquals(source.readBytes(), local.readBytes())
        assertFalse(assertThrows(PdfPasswordException::class.java) { library.reopen(book.id) }.wrongPassword)
        val reopened = library.reopen(book.id, pass)
        assertEquals(book.opened, reopened.opened)
        library.markOpened(book.id)
        assertTrue(library.list().single().opened > book.opened)
        android.graphics.pdf.PdfRenderer(library.openReader(local, pass)).use { renderer ->
            assertEquals(2, renderer.pageCount)
            renderer.openPage(1).use { page ->
                val bitmap = android.graphics.Bitmap.createBitmap(20, 20, android.graphics.Bitmap.Config.ARGB_8888)
                try {
                    page.render(bitmap, null, null, android.graphics.pdf.PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    assertEquals(android.graphics.Color.BLUE, bitmap.getPixel(10, 10))
                } finally { bitmap.recycle() }
            }
        }
        val restricted = locked(pdf("secret.pdf", 1), "no-copy.pdf", true)
        val allowed = library.importPdf(Uri.fromFile(restricted), pass)
        for (credential in listOf("read-pass", "test-owner")) {
            val reopenedRestricted = library.reopen(allowed.id, credential.toCharArray())
            assertTrue(reopenedRestricted.encrypted)
            android.graphics.pdf.PdfRenderer(library.openReader(library.file(allowed.id), credential.toCharArray())).use {
                assertEquals(1, it.pageCount)
            }
        }
        assertArrayEquals(restricted.readBytes(), library.file(allowed.id).readBytes())
        assertThrows(IllegalStateException::class.java) { WorkingPdfStore(app).stage(allowed) }
        assertEquals(setOf(allowed.id,reopened.id), library.list().map { it.id }.toSet())
        assertEquals(setOf(local.name,library.file(allowed.id).name), local.parentFile!!.list()!!.toSet())
        pass.fill('\u0000')
    }

    private class UnlockProbe(val onStage: (String) -> Unit) : OpenProbe {
        val totals = mutableMapOf<String, Long>()
        override fun start(stage: String): Long {
            onStage(stage)
            return System.nanoTime()
        }
        override fun end(stage: String, start: Long) { totals[stage] = System.nanoTime() - start }
        override fun count(name: String) {}
        override fun total(name: String, value: Long) { totals[name] = value }
    }

    @Test fun encryptedReopenDoesNotLockShelfOrPublishBeforeValidation() = runBlocking {
        val password = "read-pass".toCharArray()
        val book = library.importPdf(Uri.fromFile(locked(pdf("input.pdf", 3), "locked.pdf", true)), password)
        val worker = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            ProtectedPdfSession().use { session ->
                val probe = UnlockProbe { stage ->
                    if (stage in setOf("pdf_parse", "pdf_save", "pdf_proxy", "pdf_renderer")) {
                        assertFalse(Thread.holdsLock(LibraryCatalog.lock))
                        assertThrows(IOException::class.java) { session.reader(app, book.id) }
                        val query = worker.submit<Book?> { library.find(book.id) }
                        assertEquals(book, query.get(5, java.util.concurrent.TimeUnit.SECONDS))
                    }
                }
                val reopened = Library(app, probe).reopen(book.id, password, session)
                assertEquals(book, reopened)
                assertTrue(probe.totals.keys.containsAll(listOf("pdf_parse","pdf_save","pdf_proxy","pdf_renderer",
                    "pdf_output_evict_count","pdf_scratch_load_count","pdf_output_spill_read_us")))
                android.graphics.pdf.PdfRenderer(library.openReader(book, library.file(book), protectedSession = session)).use { pdf ->
                    repeat(3) { index -> pdf.openPage(index).use { assertEquals(index, it.index) } }
                }
            }
        } finally {
            worker.shutdownNow()
            password.fill('\u0000')
        }
    }

    @Test fun authorizationLossOrSameStampReplacementAbortsEncryptedReopen() = runBlocking {
        val password = "read-pass".toCharArray()
        val book = library.importPdf(Uri.fromFile(locked(pdf("input.pdf", 1), "locked.pdf", false)), password)
        var authorized = true
        ProtectedPdfSession { authorized }.use { session ->
            val probe = UnlockProbe { if (it == "pdf_save") authorized = false }
            assertThrows(java.util.concurrent.CancellationException::class.java) {
                Library(app, probe).reopen(book.id, password, session)
            }
            assertThrows(IOException::class.java) { session.reader(app, book.id) }
        }
        ProtectedPdfSession().use { session ->
            val probe = UnlockProbe {
                if (it == "pdf_renderer") {
                    val old = library.file(book)
                    val copy = old.copyTo(File(sources, "replacement.pdf"))
                    check(copy.setLastModified(old.lastModified()))
                    android.system.Os.rename(copy.path, old.path)
                }
            }
            assertThrows(IOException::class.java) { Library(app, probe).reopen(book.id, password, session) }
            assertThrows(IOException::class.java) { session.reader(app, book.id) }
            assertEquals(book, library.find(book.id))
        }
        password.fill('\u0000')
    }

    @Test fun staleWholePageNoteRollsBackTextChangesInSameBatch() = runBlocking {
        val book = import(pdf("legacy-note.pdf",1)); val marks=ReadingMarks(app); val store=AnnotationStore(app)
        marks.setNote(book.id,1,"原文"); val edits=AnnotationEditSession()
        edits.add(1,0,1,"甲",listOf(android.graphics.RectF(.1f,.1f,.2f,.2f)))
        assertThrows(IllegalStateException::class.java) { runBlocking {
            store.commit(book.id,edits.diff(),listOf(PageNoteChange(1,"过期","修改")))
        } }
        assertTrue(store.page(book.id,1).isEmpty()); assertEquals("原文",marks.notes(book.id).single().text)
        store.commit(book.id,edits.diff(),listOf(PageNoteChange(1,"原文","修改")))
        assertEquals(1,store.page(book.id,1).size); assertEquals("修改",marks.notes(book.id).single().text)
        store.commit(book.id,emptyList(),listOf(PageNoteChange(1,"修改",null)))
        assertTrue(marks.notes(book.id).isEmpty())
    }

    @Test fun unsupportedLibrariesAreNeverClearedOrSilentlyOpened() {
        android.database.sqlite.SQLiteDatabase.create(null).use { db ->
            db.execSQL("CREATE TABLE books(id TEXT PRIMARY KEY,name TEXT)")
            db.execSQL("INSERT INTO books VALUES('old','旧书')")
            val helper = LibraryCatalog.get(app)
            assertThrows(IllegalStateException::class.java) { helper.onUpgrade(db, 8, 12) }
            assertThrows(IllegalStateException::class.java) { helper.onDowngrade(db, 13, 12) }
            db.rawQuery("SELECT name FROM books", null).use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("旧书", c.getString(0))
            }
        }
    }

    @Test fun viewportSurvivesPanAndReorderButDoesNotFollowDeletedPage() = runBlocking {
        val book = import(pdf("article.pdf", 3))
        val a = PdfPosition(3, 2.5f, .51f, .58f, .05f, .1f, .96f, .97f, "free")
        val b = a.copy(x = .82f)
        library.progress(book, a)
        library.progress(book, b)
        assertEquals(b, Library(app).pdfPosition(library.reopen(book.id)))
        val store = WorkingPdfStore(app)
        val stage = store.stage(book)
        pdf("new.pdf", 2).copyTo(stage, overwrite = true)
        store.publish(book, 0, stage, 2, emptyList(), listOf(3, 1))
        val next = library.reopen(book.id)
        assertEquals(b.copy(page = 1), library.pdfPosition(next))
        assertNotEquals(book.digest, next.digest)
        assertThrows(IllegalStateException::class.java) { library.progress(book, a) }
        val removed = store.stage(next)
        pdf("removed.pdf", 1).copyTo(removed, overwrite = true)
        store.publish(next, 1, removed, 1, emptyList(), listOf(2))
        assertNull(library.pdfPosition(library.reopen(book.id)))
    }

    @Test fun workingRevisionsKeepOriginalsAndRemapAllReadingState() = runBlocking {
        val original = pdf("working-source.pdf", 3)
        val book = import(original)
        val store = WorkingPdfStore(app)
        val marks = ReadingMarks(app)
        val rows = AnnotationStore(app)
        val box = android.graphics.RectF(.1f,.2f,.3f,.4f)
        marks.setBookmark(book.id, 3, true)
        marks.setBookmark(book.id, 2, true)
        marks.setNote(book.id, 3, "整页便签")
        HighlightStore(app).add(book.id, 3, listOf(box,box))
        val legacy = store.legacyMarks(book)
        assertEquals(legacy, WorkingPdfStore(app).legacyMarks(book))
        assertEquals(2, legacy.map { it.id }.distinct().size)
        assertTrue(legacy.single { it.body == "整页便签" }.rects.isEmpty())
        assertEquals(listOf(box,box), legacy.single { it.body == null }.rects)
        library.progress(book.id, 3)
        rows.add(book.id, 2, 0, 1, "x", listOf(box))
        val edits = AnnotationEditSession()
        val added = edits.add(3, 0, 1, "y", listOf(box))
        val initial = store.current(book)
        assertEquals(WorkingPdf(library.file(book.id), 0, 3, book.digest), initial)
        val stage = store.stage(book)
        val unrelatedStage = store.stage(book)
        assertNotEquals(stage, unrelatedStage)
        val output = pdf("four-pages.pdf", 4)
        output.copyTo(stage, overwrite=true)
        val first = store.publish(book, 0, stage, 4, edits.diff(), listOf(3,null,1,3))
        assertEquals(1L, first.revision)
        assertFalse(stage.exists())
        assertArrayEquals(output.readBytes(), first.file.readBytes())
        assertEquals(listOf(1,4), marks.bookmarks(book.id))
        assertEquals(added.id, rows.page(book.id,1).single().id)
        assertTrue(rows.page(book.id,2).isEmpty())
        assertTrue(store.legacyMarks(book).isEmpty())
        assertTrue(marks.notes(book.id).isEmpty())
        assertTrue(HighlightStore(app).page(book.id,3).isEmpty())
        val reopened = Library(app).reopen(book.id)
        assertEquals(1,reopened.page)
        assertEquals(4,reopened.pages)
        assertEquals(4, import(original).pages)
        assertEquals(first, WorkingPdfStore(app).current(book))
        val single = pdf("one-page.pdf", 1)
        single.copyTo(unrelatedStage, overwrite=true)
        val second = store.publish(book, 1, unrelatedStage, 1, emptyList(), listOf(null))
        assertTrue(rows.page(book.id,1).isEmpty())
        assertTrue(marks.bookmarks(book.id).isEmpty())
        assertNotEquals(first.file, second.file)
        assertEquals(2L, second.revision)
        assertArrayEquals(output.readBytes(), first.file.readBytes())
        assertArrayEquals(original.readBytes(), initial.file.readBytes())
        val orphan = File(second.file.parentFile,"saved-1234567.pdf")
        first.file.copyTo(orphan)
        assertEquals(1,library.reopen(book.id).pages)
        assertFalse(orphan.exists())
        assertTrue(first.file.isFile)
        assertTrue(second.file.isFile)
        val abandoned = store.stage(book)
        library.remove(book.id)
        assertFalse(first.file.exists()); assertFalse(second.file.exists()); assertFalse(abandoned.exists())
        assertTrue(original.isFile)
    }

    @Test fun staleOrInvalidPublishAndDatabaseFailureRetainLastSavedRevision() = runBlocking {
        val source = pdf("baseline.pdf", 2)
        val book = import(source)
        val store = WorkingPdfStore(app)
        val marks = ReadingMarks(app)
        val annotation = AnnotationStore(app)
        val db = LibraryCatalog.get(app).writableDatabase
        fun staged(file: File = source) = store.stage(book).also { file.copyTo(it, overwrite=true) }
        val first = store.publish(book,0,staged(),2,emptyList(),listOf(1,2))
        library.progress(book.id,2); marks.setBookmark(book.id,2,true)
        val session = AnnotationEditSession()
        session.add(1,0,1,"x",listOf(android.graphics.RectF(.1f,.2f,.3f,.4f)))
        val stale = staged()
        assertThrows(IllegalStateException::class.java) { runBlocking { store.publish(book,0,stale,2,emptyList(),listOf(1,2)) } }
        assertFalse(stale.exists())
        val invalidCount = staged()
        assertThrows(IllegalArgumentException::class.java) { runBlocking { store.publish(book,1,invalidCount,1,emptyList(),listOf(1)) } }
        val broken = staged().also { it.writeText("%PDF-1.7\n/Count 2\n") }
        assertThrows(IOException::class.java) { runBlocking { store.publish(book,1,broken,2,emptyList(),listOf(1,2)) } }
        // A well-formed page tree and a valid first page hide an unreadable second content stream.
        val contentError = store.stage(book)
        com.tom_roush.pdfbox.pdmodel.PDDocument.load(source).use { doc ->
            doc.getPage(1).contentStreams.next().cosObject.setItem(com.tom_roush.pdfbox.cos.COSName.FILTER,
                com.tom_roush.pdfbox.cos.COSName.getPDFName("UnknownFilter"))
            doc.save(contentError)
        }
        assertThrows(IOException::class.java) { runBlocking { store.publish(book,1,contentError,2,emptyList(),listOf(1,2)) } }
        db.execSQL("CREATE TRIGGER fail_working BEFORE UPDATE OF revision ON books BEGIN SELECT RAISE(ABORT,'test'); END")
        try {
            assertThrows(android.database.sqlite.SQLiteException::class.java) { runBlocking {
                store.publish(book,1,staged(),2,session.diff(),listOf(2,1))
            } }
        } finally { db.execSQL("DROP TRIGGER fail_working") }
        assertEquals(first,store.current(book)); assertEquals(2,library.list().single().page)
        assertEquals(listOf(2),marks.bookmarks(book.id)); assertTrue(annotation.page(book.id,2).isEmpty())
        assertEquals(setOf(first.file.name),first.file.parentFile!!.list()!!.toSet())
        assertArrayEquals(source.readBytes(),first.file.readBytes())
        val retried = store.publish(book,1,staged(),2,session.diff(),listOf(2,1))
        assertEquals(2L,retried.revision)
        assertEquals(listOf(1),marks.bookmarks(book.id)); assertEquals(1,library.list().single().page)
        assertEquals("x",annotation.page(book.id,2).single().quote)
    }

    @Test fun reimportOfSameBytesNeverReplacesTheLocalOriginal() = runBlocking<Unit> {
        val source = pdf("a.pdf", 2)
        val first = import(source)
        val local = library.file(first.id)
        val inode = android.system.Os.stat(local.path).st_ino
        import(source.copyTo(File(sources, "different.pdf")))
        assertEquals(inode, android.system.Os.stat(local.path).st_ino)
        assertTrue(source.delete())
        assertEquals(first.id, library.reopen(first.id).id)
        local.appendText("changed")
        assertThrows(IOException::class.java) { library.reopen(first.id) }
    }

    @Test fun identityOrderingProgressAndRemoval() = runBlocking {
        val a = pdf("one/manual", 3)
        val b = pdf("two/manual", 1)
        val alias = a.copyTo(File(sources, "alias.pdf"))
        val first = import(a)
        val expectedId = MessageDigest.getInstance("SHA-256").digest(a.readBytes()).joinToString("") { "%02x".format(it) }
        assertEquals(expectedId, first.id); assertEquals("manual",first.name); assertEquals(3,first.pages); assertEquals(1,first.page)
        library.progress(first.id, 2)
        assertEquals(0L, first.opened)
        library.markOpened(first.id)
        val second = import(b)
        assertEquals(first.id, library.list().first().id)
        library.markOpened(second.id)
        assertEquals(listOf(second.id, first.id), library.list().map { it.id })
        val same = import(alias); assertEquals(first.id,same.id); assertEquals(2,same.page); assertEquals(2,same.sources.size)
        assertEquals(second.id, library.list().first().id)
        library.markOpened(first.id)
        assertEquals(listOf(first.id, second.id), library.list().map { it.id })
        assertArrayEquals(alias.readBytes(), library.file(first.id).readBytes())
        a.delete(); alias.delete()
        val fresh = Library(app)
        assertEquals(2, fresh.reopen(first.id).page)
        fresh.reopen(second.id)
        assertEquals(first.id, fresh.list().first().id)
        fresh.markOpened(second.id)
        assertEquals(listOf(second.id, first.id), fresh.list().map { it.id })
        fresh.remove(second.id)
        assertTrue(b.isFile)
        assertFalse(fresh.file(second.id).exists())
        fresh.remove(first.id)
        assertTrue(fresh.list().isEmpty())
    }

    @Test fun replacedSourceDoesNotTransferFavoriteOrOverwriteOriginal() = runBlocking {
        val first = import(pdf("mutable.pdf", 1))
        library.setFavorite(first.id, true)
        val second = import(pdf("mutable.pdf", 2))
        assertNotEquals(first.id, second.id)
        assertEquals(1, library.reopen(first.id).pages)
        assertEquals(setOf(first.id), library.favoriteIds())
        assertEquals(2, library.list().size)
    }

    @Test fun anchoredAnnotationHasStableIdentityAcrossEditsAndRejectsInvalidGeometry() = runBlocking {
        val b = import(pdf("anchors.pdf",2)); val s=AnnotationStore(app); val rect=android.graphics.RectF(.1f,.2f,.3f,.4f)
        val id=s.add(b.id,2,3,5,"正文",listOf(rect),"初稿"); s.edit(b.id,id,"修订")
        val item=AnnotationStore(app).page(b.id,2).single(); assertEquals(id,item.id); assertEquals(listOf(rect),item.rects); assertEquals("修订",item.body)
        assertNull(item.color)
        assertThrows(IllegalStateException::class.java) { runBlocking { s.setColor("wrong-book",id,7) } }
        s.setColor(b.id,id,0xff336699.toInt()); s.edit(b.id,id,"再次修订")
        assertEquals(0xff336699.toInt(),AnnotationStore(app).page(b.id,2).single().color)
        assertThrows(IllegalArgumentException::class.java) { runBlocking { s.add(b.id,2,0,1,"x", listOf(android.graphics.RectF(Float.NaN,0f,1f,1f))) } }
        assertTrue(s.page(b.id,1).isEmpty()); assertEquals(1,s.page(b.id,2).size); s.remove(b.id,id); assertTrue(s.page(b.id,2).isEmpty())
    }

    @Test fun annotationBatchIsAtomicAcrossPagesAndDetectsConflicts() = runBlocking {
        val book = import(pdf("batch.pdf", 2)); val store = AnnotationStore(app)
        val box = listOf(android.graphics.RectF(.1f,.2f,.3f,.4f))
        val session = AnnotationEditSession()
        val a = session.add(1, 0, 1, "a", box); val b = session.add(2, 0, 1, "b", box, "备注")
        store.commit(book.id, session.diff()); session.clear()
        assertEquals(listOf(a), store.page(book.id, 1)); assertEquals(listOf(b), store.page(book.id, 2))
        session.remove(a); session.setColor(b, 3); val c = session.add(1, 0, 1, "c", box)
        val invalid = session.add(3, 0, 1, "越界", box)
        assertThrows(IllegalArgumentException::class.java) { runBlocking { store.commit(book.id, session.diff()) } }
        assertEquals(listOf(a), store.page(book.id, 1)); assertEquals(listOf(b), store.page(book.id, 2))
        session.remove(invalid); store.commit(book.id, session.diff()); session.clear()
        assertEquals(listOf(c), store.page(book.id, 1)); assertEquals(3, store.page(book.id, 2).single().color)
        session.remove(c); session.remove(b) // stale baseline after recoloring
        assertThrows(IllegalStateException::class.java) { runBlocking { store.commit(book.id, session.diff()) } }
        assertEquals(listOf(c), store.page(book.id, 1)); assertEquals(3, store.page(book.id, 2).single().color)
    }

    @Test fun readingMarksSurviveReopenAndReimportButNotRemoval() = runBlocking {
        val source = pdf("marked.pdf", 3)
        val book = import(source)
        val marks = ReadingMarks(app)
        marks.setBookmark(book.id, 3, true)
        marks.setBookmark(book.id, 1, true)
        marks.setBookmark(book.id, 3, true)
        marks.setNote(book.id, 1, "原便签")
        marks.setNote(book.id, 1, "  保留空格\n第二行  ")
        marks.setNote(book.id, 2, "临时便签")
        marks.setNote(book.id, 2, " ")
        library.progress(book.id, 2)
        assertEquals(2, library.reopen(book.id).page)
        assertEquals(book.id, import(source).id)
        val fresh = ReadingMarks(app)
        assertEquals(listOf(1, 3), fresh.bookmarks(book.id))
        assertEquals(listOf(PageNote(1, "  保留空格\n第二行  ")), fresh.notes(book.id))
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { fresh.setBookmark(book.id, 4, true) }
        }
        fresh.setBookmark(book.id, 3, false)
        assertEquals(listOf(1), fresh.bookmarks(book.id))
        library.remove(book.id)
        assertTrue(fresh.bookmarks(book.id).isEmpty())
        assertTrue(fresh.notes(book.id).isEmpty())
        assertTrue(source.exists())
    }

    @Test fun highlightsArePageScopedAtomicAndCascadeOnRemoval() = runBlocking {
        val book = import(pdf("highlight.pdf", 2))
        val store = HighlightStore(app)
        val boxes = listOf(android.graphics.RectF(0f,.1f,.8f,.2f),android.graphics.RectF(.1f,.2f,.3f,.4f))
        store.add(book.id, 2, boxes)
        assertThrows(IllegalArgumentException::class.java) { runBlocking { store.add(book.id, 2, boxes + android.graphics.RectF(Float.NaN,0f,1f,1f)) } }
        assertThrows(IllegalArgumentException::class.java) { runBlocking { store.add(book.id, 3, boxes) } }
        assertTrue(store.page(book.id, 1).isEmpty()); assertEquals(boxes, HighlightStore(app).page(book.id, 2))
        library.remove(book.id); assertTrue(store.page(book.id, 2).isEmpty())
    }

    @Test fun favoritesPersistAcrossInstancesAndAreIndependentOfTopics() = runBlocking {
        val book = import(pdf("favorite.pdf", 1))
        val topic = library.addTopic("收藏隔离")
        library.setFavorite(book.id, true)
        library.setTopics(book.itemId, setOf(topic.id))
        library.deleteTopic(topic.id)
        assertTrue(book.id in Library(app).favoriteIds())
        Library(app).setFavorite(book.id, false)
        assertFalse(book.id in library.favoriteIds())
    }

    @Test fun cancellationDuringDeliveryDiscardsTemporaryCopy() = runBlocking {
        val initial = import(pdf("existing.pdf", 2))
        // 用命名管道模拟尚未交付完成的来源，通过两个信号确定取消时机。
        val pipe = File(sources, "delivery")
        android.system.Os.mkfifo(pipe.path, 384)
        val delivered = java.util.concurrent.CountDownLatch(1)
        val finish = java.util.concurrent.CountDownLatch(1)
        val writer = kotlin.concurrent.thread(isDaemon = true) {
            pipe.outputStream().use { stream ->
                stream.write("%PDF-".toByteArray())
                delivered.countDown()
                finish.await(10, java.util.concurrent.TimeUnit.SECONDS)
            }
        }
        val job = launch(kotlinx.coroutines.Dispatchers.IO) { import(pipe) }
        try {
            assertTrue(delivered.await(10, java.util.concurrent.TimeUnit.SECONDS))
            job.cancel()
        } finally { finish.countDown() }
        job.join(); writer.join(10_000)
        assertTrue(job.isCancelled)
        assertEquals(listOf(initial), library.list())
        assertEquals(setOf("${initial.id}.pdf"), library.file(initial.id).parentFile!!.list()!!.toSet())
    }

    @Test fun failedOpensLeaveOrderAndStorageUntouched() = runBlocking {
        val a = import(pdf("first.pdf", 2))
        val b = import(pdf("second.pdf", 1))
        library.markOpened(a.id)
        library.markOpened(b.id)
        val (first, saved) = library.list().reversed()
        var second = saved
        val cases = listOf(
            File(sources, "missing.pdf") to "来源",
            File(sources, "fake.pdf").apply { writeText("not a pdf") } to "不是有效",
            File(sources, "broken.pdf").apply { writeText("%PDF-1.7\n") } to "损坏",
            File(sources, "encrypted.pdf").apply {
                instrumentation.context.assets.open("password.pdf").use { input -> outputStream().use { input.copyTo(it) } }
            } to "此 PDF 需要密码"
        )
        for ((source, expected) in cases) {
            try { import(source); fail("Expected $expected") } catch (e: IOException) {
                assertTrue("$expected: $e", e.message.orEmpty().contains(expected))
            }
            assertEquals(listOf(second, first), library.list())
            val names = library.file(first.id).parentFile!!.list()!!.toSet()
            assertEquals(setOf("${first.id}.pdf", "${second.id}.pdf"), names)
            // 失败之后立即尝试有效文档，覆盖 Android 8 进程级 PDFium 错误残留。
            second = library.reopen(second.id)
        }
        library.file(first.id).delete()
        try { library.reopen(first.id); fail("Missing copy") } catch (e: IOException) {
            assertTrue(e.message.orEmpty().contains("本地副本"))
        }
        assertEquals(listOf(second, first), library.list())
    }

    @Test fun newPageStateCommitsAtomicallyAndMissingRevisionOpensReadOnly() = runBlocking {
        val book = import(pdf("start.pdf", 1))
        val store = WorkingPdfStore(app)
        val stage = store.stage(book)
        pdf("changed.pdf", 2).copyTo(stage, overwrite = true)
        val changed = store.publish(book, 0, stage, 2, emptyList(), listOf(1, null),
            position = 2, addedBookmarks = setOf(2))
        assertEquals(2, library.reopen(book.id).page)
        assertEquals(listOf(2), ReadingMarks(app).bookmarks(book.id))
        assertTrue(changed.file.delete())
        val fallback = library.reopen(book.id)
        assertTrue(fallback.readOnlyOriginal)
        assertEquals(1, fallback.pages)
        assertEquals(1, fallback.page)
        assertThrows(IllegalStateException::class.java) { store.stage(fallback) }
        val saved = library.list().single()
        assertEquals(2, saved.page)
        assertEquals(1L, saved.revision)
        assertEquals(0L, saved.opened)
    }

    @Test fun failedRemovalRollsBackAndPostCommitCleanupRetries() = runBlocking {
        val book = import(pdf("remove.pdf", 2))
        val sql = LibraryCatalog.get(app).writableDatabase
        sql.execSQL("CREATE TRIGGER cancel_remove BEFORE DELETE ON books BEGIN SELECT RAISE(ABORT,'test'); END")
        try {
            assertThrows(android.database.sqlite.SQLiteException::class.java) { library.remove(book.id) }
            assertEquals(book, library.list().single())
            assertTrue(library.file(book.id).isFile)
        } finally { sql.execSQL("DROP TRIGGER cancel_remove") }
        val dir = WorkingPdfStore(app).stage(book).parentFile!!
        val nested = File(dir, "busy").also { it.mkdir() }
        val blocker = File(nested, "block").apply { writeText("test") }
        assertFalse(library.remove(book.id))
        assertTrue(library.list().isEmpty())
        assertTrue(blocker.delete())
        assertTrue(Library(app).list().isEmpty())
        assertFalse(dir.exists())
    }

    @Test fun snapshotRefreshKeepsOldVersionOnFailureAndNeverGuessesDuplicateQuote() {
        val link = library.addLink("https://example.org/paper", "测试")
        val stage = File(sources, "staged")
        fun prepare(text: String): File {
            stage.mkdirs()
            File(stage, "body.md").writeText(text)
            return stage
        }
        library.setFavorite(link.id, true)
        val web = library.publishSnapshot(link, prepare("第一段\n甲乙\n丙丁"), listOf("图一"))
        assertEquals(BookFormat.WEB, web.format)
        assertEquals(listOf("图一"), web.missing)
        assertTrue(web.id in Library(app).favoriteIds())
        val initial = library.saveNote(PersonalNote(web.id, 2, web.revision, "记录", "乙\n丙", 1, 1, endPage = 3))
        library.progress(web, 2, 1)
        val marks = ReadingMarks(app)
        runBlocking { marks.setBookmark(web.id, 2, true) }
        assertThrows(IOException::class.java) { library.publishSnapshot(web, prepare(""), emptyList()) }
        assertEquals("第一段\n甲乙\n丙丁", library.file(web).readText())
        assertEquals(initial, library.notes().single())
        val moved = library.publishSnapshot(web, prepare("新增\n第一段\n甲乙\n丙丁"), emptyList())
        assertEquals(web.itemId, moved.itemId)
        assertEquals(link.url, moved.url)
        assertEquals(3, moved.page)
        assertEquals(1, moved.offset)
        assertEquals(3, library.notes().single().page)
        assertEquals(4, library.notes().single().endPage)
        assertEquals(listOf(3), runBlocking { marks.bookmarks(web.id) })
        assertThrows(IllegalStateException::class.java) { library.progress(web, 1) }
        assertThrows(IllegalStateException::class.java) { library.textIndex(web).close() }
        val ambiguous = library.publishSnapshot(moved, prepare("甲乙\n丙丁\n甲乙\n丙丁"), emptyList())
        assertNull(library.notes().single().page)
        assertEquals(initial.body, library.notes().single().body)
        assertEquals(listOf(moved.revision to 3), runBlocking { marks.unmappedBookmarks(web.id) })
        assertTrue(ambiguous.missing.isEmpty())
        assertEquals(0L, ambiguous.opened)
        val file = library.file(ambiguous)
        assertTrue(library.remove(ambiguous.id))
        assertFalse(file.exists())
    }

    @Test fun linkConflictRequiresConsentAndPreservesRecencyTopicsAndFavorites() = runBlocking {
        val a = library.addTopic("论文")
        val b = library.addTopic("项目")
        try {
            val link = library.addLink("https://example.org/paper?token=private", "参考", setOf(a.id))
            val source = Uri.fromFile(pdf("alias.pdf", 3))
            val book = library.collect(source, topicIds = setOf(b.id))
            assertEquals(0L, book.opened)
            library.markOpened(book.id)
            library.progress(book.id, 2)
            library.setFavorite(link.id, true)
            val before = library.list()
            assertThrows(LinkConflictException::class.java) {
                runBlocking { library.collect(source, linkItemId = link.itemId) }
            }
            assertEquals(before, library.list())
            assertThrows(LinkConflictException::class.java) {
                runBlocking { library.collect(source, linkItemId = link.itemId, merge = true, expectedMergeId = "stale") }
            }
            assertEquals(before, library.list())
            val merged = library.collect(source, linkItemId = link.itemId, merge = true, expectedMergeId = book.id)
            assertEquals(link.itemId, merged.itemId)
            assertEquals(link.url, merged.url)
            assertEquals(book.id, merged.id)
            assertEquals(setOf(a.id, b.id), merged.topicIds)
            assertEquals(2, merged.page)
            assertEquals(before.first().opened, merged.opened)
            assertEquals(merged, Library(app).list().single())
            assertTrue(merged.id in library.favoriteIds())
            library.addToTopics(setOf(merged.itemId), setOf(a.id), remove = true)
            assertEquals(setOf(b.id), library.list().single().topicIds)
            library.deleteTopic(b.id)
            assertEquals(merged.copy(topicIds = emptySet()), library.list().single())
        } finally {
            library.deleteTopic(a.id)
            library.deleteTopic(b.id)
        }
    }

    @Test fun privateNotesRemainDistinctAndTrackPublicationOrLostPages() = runBlocking {
        val book = import(pdf("before.pdf", 3))
        val store = WorkingPdfStore(app)
        val initial = library.saveNote(PersonalNote(book.id, 1, 0, "第一次", "相同", 5, 7))
        val second = library.saveNote(PersonalNote(book.id, 1, 0, "同文第二次", "相同", 8, 10))
        val highlight = library.saveNote(PersonalNote(book.id, 2, 0, quote = "相同", start = 4, end = 6, highlight = true))
        val revised = library.saveNote(initial.copy(body = "更新"))
        assertThrows(IllegalStateException::class.java) { library.saveNote(initial.copy(body = "过期")) }
        assertThrows(IllegalStateException::class.java) { library.deleteNote(initial) }
        assertEquals(3, library.notes().size)
        val stage = store.stage(book)
        pdf("moved.pdf", 2).copyTo(stage, overwrite = true)
        store.publish(book,0,stage,2,emptyList(),listOf(3,1))
        val notes = Library(app).notes(book.id).associateBy { it.id }
        assertEquals(2, notes.getValue(revised.id).page)
        assertEquals("更新", notes.getValue(revised.id).body)
        assertEquals(8, notes.getValue(second.id).start)
        assertEquals(1L, notes.getValue(second.id).revision)
        assertNull(notes.getValue(highlight.id).page)
        assertTrue(AnnotationStore(app).page(book.id, 2).isEmpty())
        assertThrows(IllegalStateException::class.java) { library.saveNote(revised.copy(body = "旧版本")) }
        library.deleteNote(notes.getValue(second.id))
        assertEquals(2, library.notes().size)
        library.remove(book.id)
        assertTrue(library.notes().isEmpty())
    }

    @Test fun textCollectionPreservesOriginalEncodingAndExactPosition() = runBlocking {
        val source = "# 题名\r\n\t甲乙甲乙\r\n"
        val bytes = source.toByteArray(charset("GB18030"))
        val file = File(sources, "README.md").apply { writeBytes(bytes) }
        val uri = Uri.fromFile(file)
        val link = library.addLink("https://example.org/project")
        val book = library.collect(uri,linkItemId = link.itemId)
        assertEquals(link.itemId, book.itemId)
        assertEquals(BookFormat.MARKDOWN, book.format)
        assertEquals("GB18030", book.encoding)
        assertArrayEquals(bytes,library.file(book.id).readBytes())
        assertEquals(source.replace("\r\n","\n"), library.textIndex(book).use { index -> (1..index.size).joinToString("\n") { index[it].text } })
        library.progress(book.id,2,3)
        val note = PersonalNote(book.id,2,0,"思考","甲乙",3,5)
        val sql = LibraryCatalog.get(app).writableDatabase
        sql.execSQL("CREATE TRIGGER fail_note BEFORE INSERT ON personal_notes BEGIN SELECT RAISE(ABORT,'test'); END")
        try {
            assertThrows(android.database.sqlite.SQLiteException::class.java) { library.saveNote(note) }
            assertTrue(library.notes().isEmpty())
        } finally { sql.execSQL("DROP TRIGGER fail_note") }
        val committed = library.saveNote(note)
        assertEquals(committed, Library(app).notes().single())
        val reopened = Library(app).reopen(book.id)
        assertEquals(2,reopened.page)
        assertEquals(3,reopened.offset)
        assertEquals(0L,reopened.opened)
        val alias = file.copyTo(File(sources,"another.txt"))
        assertEquals(2, library.collect(Uri.fromFile(alias)).sources.size)
        assertEquals(1, library.list().size)
        assertArrayEquals(bytes,file.readBytes())
    }
}
