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
        assertEquals(book, library.list().single())
        val local = library.file(book.id)
        assertArrayEquals(source.readBytes(), local.readBytes())
        assertFalse(assertThrows(PdfPasswordException::class.java) { library.reopen(book.id) }.wrongPassword)
        val reopened = library.reopen(book.id, pass)
        assertTrue(reopened.opened > book.opened)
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

    @Test fun upgradeV4PreservesLegacyRowsAndDoesNotInventAnchors() {
        val db = android.database.sqlite.SQLiteDatabase.create(null)
        db.use {
            it.execSQL("CREATE TABLE books(id TEXT PRIMARY KEY,name TEXT,pages INTEGER,opened INTEGER,encrypted INTEGER)")
            it.execSQL("CREATE TABLE roots(uri TEXT PRIMARY KEY,name TEXT)")
            it.execSQL("CREATE TABLE page_notes(book_id TEXT,page INTEGER,body TEXT)")
            it.execSQL("INSERT INTO books VALUES('old','旧书',4,9,0)")
            it.execSQL("INSERT INTO page_notes VALUES('old',2,'无锚点')")
            LibraryCatalog.get(app).onUpgrade(it,4,5)
            it.rawQuery("SELECT opened,opened_at FROM books",null).use { c -> assertTrue(c.moveToFirst()); assertEquals(9,c.getInt(0)); assertTrue(c.isNull(1)) }
            it.rawQuery("SELECT body FROM page_notes",null).use { c -> assertTrue(c.moveToFirst()); assertEquals("无锚点",c.getString(0)) }
            it.rawQuery("SELECT id FROM annotations",null).use { c -> assertFalse(c.moveToFirst()) }
            it.execSQL("INSERT INTO annotations VALUES('old','a',2,0,1,'x',zeroblob(16),NULL,11,12)")
            LibraryCatalog.get(app).onUpgrade(it,5,6)
            it.rawQuery("SELECT quote,updated,color FROM annotations WHERE id='a'",null).use { c -> assertTrue(c.moveToFirst()); assertEquals("x",c.getString(0)); assertEquals(12,c.getInt(1)); assertTrue(c.isNull(2)) }
            it.rawQuery("SELECT id FROM book_sources",null).use { c -> assertFalse(c.moveToFirst()) }
        }
    }

    @Test fun upgradeV7SplitsCommentsWithoutRekeyingHighlightsOrInventingBylines() {
        android.database.sqlite.SQLiteDatabase.create(null).use { db ->
            db.execSQL("CREATE TABLE annotations(book_id TEXT,id TEXT,page INTEGER,start INTEGER,end INTEGER,quote TEXT,boxes BLOB,body TEXT,created INTEGER,updated INTEGER,color INTEGER,PRIMARY KEY(book_id,id))")
            db.execSQL("INSERT INTO annotations VALUES('book','original',2,14,16,'原句',zeroblob(16),'旧评论',11,12,?)",arrayOf(0x66559933))
            db.execSQL("INSERT INTO annotations VALUES('book','plain',2,0,1,'x',zeroblob(16),NULL,5,6,NULL)")
            LibraryCatalog.get(app).onUpgrade(db,7,8)
            val rows = db.rawQuery("SELECT $ANNOTATION_COLUMNS FROM annotations ORDER BY id",null).use { c ->
                buildMap { while (c.moveToNext()) { val row = c.storedTextAnnotation(); put(row.id,row) } }
            }
            assertEquals(setOf("original","legacy-discussion:original","plain"),rows.keys)
            val highlight = rows.getValue("original"); val root = rows.getValue("legacy-discussion:original")
            assertNull(highlight.body); assertEquals("highlight",highlight.kind); assertEquals(0x66559933,highlight.color)
            assertEquals("discussion",root.kind); assertEquals("旧评论",root.body); assertEquals("原句",root.quote)
            assertEquals(14,root.start); assertEquals(16,root.end); assertEquals(11L,root.created); assertEquals(12L,root.updated)
            assertArrayEquals(highlight.boxes,root.boxes); assertNull(root.author); assertNull(root.parentId)
            assertNull(rows.getValue("plain").color)
        }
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
        assertEquals(WorkingPdf(library.file(book.id), 0, 3), initial)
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
        assertEquals(1,library.reopen(book.id).pages)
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

    @Test fun sourceReverificationHandlesAbsentAndChangedMetadata() = runBlocking {
        val source = pdf("metadata.pdf",1)
        val id = Uri.fromFile(source).toString()
        val db = LibraryCatalog.get(app).writableDatabase
        for ((modified,size,expected) in listOf(Triple(source.lastModified(),source.length(),true),
            Triple(null,source.length(),false), Triple(source.lastModified(),null,false), Triple(null,null,false),
            Triple(source.lastModified()+1,source.length(),false), Triple(source.lastModified(),source.length()+1,false))) {
            val book = import(source)
            invalidateUnverifiedSource(db,id,modified,size)
            assertEquals(expected,library.list().single { it.id == book.id }.sources.isNotEmpty())
        }
        import(source)
        db.execSQL("UPDATE book_sources SET modified=NULL WHERE id=?",arrayOf(id))
        invalidateUnverifiedSource(db,id,source.lastModified(),source.length())
        assertTrue(library.list().single().sources.isEmpty())
    }

    @Test fun identityOrderingProgressAndRemoval() = runBlocking {
        val a = pdf("one/manual", 3)
        val b = pdf("two/manual", 1)
        val alias = a.copyTo(File(sources, "alias.pdf"))
        val first = import(a)
        val expectedId = MessageDigest.getInstance("SHA-256").digest(a.readBytes()).joinToString("") { "%02x".format(it) }
        assertEquals(expectedId, first.id); assertEquals("manual",first.name); assertEquals(3,first.pages); assertEquals(1,first.page)
        library.progress(first.id, 2)
        val second = import(b)
        assertEquals(listOf(second.id, first.id), library.list().map { it.id })
        val same = import(alias); assertEquals(first.id,same.id); assertEquals(2,same.page); assertEquals(2,same.sources.size)
        assertEquals(listOf(first.id, second.id), library.list().map { it.id })
        assertArrayEquals(alias.readBytes(), library.file(first.id).readBytes())
        a.delete(); alias.delete()
        val fresh = Library(app)
        assertEquals(2, fresh.reopen(first.id).page)
        fresh.reopen(second.id)
        assertEquals(listOf(second.id, first.id), fresh.list().map { it.id })
        fresh.remove(second.id)
        assertTrue(b.isFile)
        assertFalse(fresh.file(second.id).exists())
        fresh.remove(first.id)
        assertTrue(fresh.list().isEmpty())
    }

    @Test fun verifiedSourceSharesFavoriteAndRebindsWhenBytesChange() = runBlocking {
        val flags = DirectoryLibrary(app); val source = pdf("mutable.pdf",1); val id = Uri.fromFile(source).toString()
        flags.setFavorite(id,true)
        val first = import(source)
        assertTrue(first.id in flags.favoriteIds()); assertEquals(source.lastModified(),first.modifiedAt)
        flags.setFavorite(id,false); assertFalse(first.id in flags.favoriteIds())
        val changed = import(pdf("mutable.pdf",2)); assertNotEquals(first.id,changed.id)
        assertEquals(listOf(id),changed.sources.map { it.id }); assertTrue(library.list().single { it.id==first.id }.sources.isEmpty())
        flags.setFavorite(id,true); assertTrue(changed.id in flags.favoriteIds()); assertFalse(first.id in flags.favoriteIds())
        flags.setFavorite(id,false)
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

    @Test fun favoritesPersistAcrossInstancesAndAreIndependentOfHiddenState() = runBlocking {
        val id = "content://test.documents/document/same-name"
        val indexed = DirectoryLibrary(app)
        try {
            indexed.setHidden(id, true)
            indexed.setFavorite(id, true)
            val fresh = DirectoryLibrary(app)
            assertTrue(id in fresh.favoriteIds())
            fresh.setHidden(id, false)
            assertTrue(id in indexed.favoriteIds())
            fresh.setFavorite(id, false)
            assertFalse(id in indexed.favoriteIds())
        } finally {
            indexed.setHidden(id, false)
            indexed.setFavorite(id, false)
        }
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
        val first = import(pdf("first.pdf", 2))
        var second = import(pdf("second.pdf", 1))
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
}
