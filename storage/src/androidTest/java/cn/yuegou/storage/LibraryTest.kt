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
        assertEquals(book, library.reopen(book.id, pass))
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
        for (credential in listOf("read-pass", "test-owner")) {
            assertThrows(IOException::class.java) { runBlocking { library.importPdf(Uri.fromFile(restricted), credential.toCharArray()) } }
        }
        assertEquals(listOf(book), library.list())
        assertEquals(setOf(local.name), local.parentFile!!.list()!!.toSet())
        pass.fill('\u0000')
    }

    @Test fun identityOrderingProgressAndRemoval() = runBlocking {
        val a = pdf("one/manual", 3)
        val b = pdf("two/manual", 1)
        val alias = a.copyTo(File(sources, "alias.pdf"))
        val first = import(a)
        val expectedId = MessageDigest.getInstance("SHA-256").digest(a.readBytes()).joinToString("") { "%02x".format(it) }
        assertEquals(Book(expectedId, "manual", 1, 3), first)
        library.progress(first.id, 2)
        val second = import(b)
        assertEquals(listOf(second.id, first.id), library.list().map { it.id })
        assertEquals(first.copy(page = 2), import(alias))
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
        val second = import(pdf("second.pdf", 1))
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
            assertEquals(second, library.reopen(second.id))
        }
        library.file(first.id).delete()
        try { library.reopen(first.id); fail("Missing copy") } catch (e: IOException) {
            assertTrue(e.message.orEmpty().contains("本地副本"))
        }
        assertEquals(listOf(second, first), library.list())
    }
}
