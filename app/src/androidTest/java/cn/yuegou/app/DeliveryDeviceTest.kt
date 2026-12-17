package cn.yuegou.app

import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import cn.yuegou.storage.*
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.io.OutputStream
import java.net.ServerSocket
import java.net.InetAddress
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

internal fun deliveryFixture(context: android.content.Context, name: String, bytes: ByteArray) {
    val dir = File(context.cacheDir,"v21-output")
    dir.mkdirs()
    val output = File(dir,name)
    if (context is HandsetDeliveryContext) {
        check(output.canonicalFile == output && output.parentFile == dir)
        java.nio.file.Files.write(output.toPath(),bytes,java.nio.file.StandardOpenOption.CREATE_NEW)
    } else output.writeBytes(bytes)
}

class DeliveryDeviceTest {
    internal var context = InstrumentationRegistry.getInstrumentation().targetContext
    private val library by lazy { Library(context) }

    private fun verify(book: Book) {
        val file = library.file(book)
        val before = file.readBytes()
        library.saveNote(PersonalNote(book.id,1,book.revision,body="DO_NOT_COPY"))
        for (target in targets(book.format)) {
            val output = ByteArrayOutputStream()
            convertDocument(context,book,file,target,"",output) {}
            val data = output.toByteArray()
            assertTrue(data.isNotEmpty())
            deliveryFixture(context,book.format.name+"."+target.ext,data)
            if (target == Target.PDF) {
                PDFBoxResourceLoader.init(context)
                PDDocument.load(data).use { pdf -> assertTrue(pdf.numberOfPages > 0) }
            } else {
                val text = data.decodeToString()
                assertTrue(text,text.contains("Latency"))
                assertFalse(text.contains("DO_NOT_COPY"))
                if (target==Target.HTML) assertTrue(text.contains("<h1>"))
            }
            assertArrayEquals(before,file.readBytes())
        }
    }

    @Test fun textAndMarkdownToDeliveryFormats() = runBlocking {
        for (extension in listOf(".txt",".md")) {
            val file = File.createTempFile("output",extension,context.cacheDir)
            try {
                file.writeText("# Latency\n\n" + UUID.randomUUID())
                val book = library.collect(Uri.fromFile(file))
                try { verify(book) } finally { library.remove(book.id) }
            } finally { file.delete() }
        }
    }

    @Test fun longLineConversionPreservesTextAndRedactsAcrossFragments() = runBlocking {
        val file = File.createTempFile("long-line", ".txt", context.cacheDir)
        try {
            val header = UUID.randomUUID().toString()
            val prefix = "a".repeat(256 * 1024 - 3)
            val suffix = "文".repeat(900_000)
            val source = "$header\n${prefix}https://example.org/data?token=private $suffix\nend"
            file.writeText(source)
            val book = library.collect(Uri.fromFile(file))
            try {
                val original = library.file(book)
                val output = ByteArrayOutputStream()
                convertDocument(context, book, original, Target.Markdown, "", output) {}
                val expected = "    $header\n    ${prefix}https://example.org/data $suffix\n    end\n"
                val actual = output.toString("UTF-8")
                if (expected != actual) {
                    var pos = 0
                    while (pos < minOf(expected.length, actual.length) && expected[pos] == actual[pos]) pos++
                    fail("encoding=${book.encoding} offset=$pos expected=${expected.getOrNull(pos)?.code} " +
                        "actual=${actual.getOrNull(pos)?.code} lengths=${expected.length}/${actual.length}")
                }

                output.reset()
                val cancelled = runCatching {
                    convertDocument(context, book, original, Target.Markdown, "", output) {
                        if (output.size() > 0) throw InterruptedIOException("cancel")
                    }
                }.exceptionOrNull()
                assertTrue(cancelled is InterruptedIOException)
                assertTrue(output.size().toLong() in 1L until file.length())
                val broken = object : OutputStream() {
                    override fun write(b: Int) { throw IOException("write failed") }
                }
                val failure = runCatching {
                    convertDocument(context, book, original, Target.Markdown, "", broken) {}
                }.exceptionOrNull()
                assertTrue(failure is IOException)
                assertEquals("write failed", failure?.message)
                assertEquals(source, original.readText())
            } finally { library.remove(book.id) }
        } finally { file.delete() }
    }

    @Test fun indexedMultibyteBoundariesSurviveColdAndCachedReads() {
        val directory = java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(), "encoding-").toFile()
        try {
            for (name in listOf("UTF-8", "GB18030", "UTF-16LE", "UTF-16BE")) {
                val text = (1..3).joinToString("\r\n") { offset ->
                    "a".repeat(4096 - offset) + "\uD840\uDC00" + "文".repeat(9000)
                }
                val file = File(directory, name)
                val bom = if (name.startsWith("UTF-16")) "\uFEFF" else ""
                file.writeBytes((bom + text).toByteArray(charset(name)))
                val expected = text.replace("\r\n", "\n")
                repeat(2) { run ->
                    TextIndex.open(file, null, directory, name, false).use { index ->
                        assertEquals(name, index.encoding)
                        val actual = buildString {
                            for (page in 1..index.size) {
                                val block = index[page]
                                append(block.text)
                                if (!block.continues && page < index.size) append('\n')
                            }
                        }
                        assertTrue("$name run=$run lengths=${expected.length}/${actual.length}", expected == actual)
                    }
                }
            }
        } finally { directory.deleteRecursively() }
    }

    @Test fun onlyExplicitDownloadsMayRequestAndFailureKeepsLocalSnapshot() = runBlocking {
        val count = AtomicInteger()
        val server = ServerSocket(0,5,InetAddress.getByName("127.0.0.1"))
        val url = "http://127.0.0.1:" + server.localPort + "/" + UUID.randomUUID()
        val worker = thread(isDaemon=true) {
            try {
                while (!server.isClosed) server.accept().use { socket ->
                    val request = socket.getInputStream().bufferedReader()
                    while (!request.readLine().isNullOrEmpty()) Unit
                    val body = when(count.incrementAndGet()) {
                        1 -> "<article><p>Latency</p><img src='/absent'></article>"
                        else -> "<p>Please sign in</p>"
                    }
                    socket.getOutputStream().write(("HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nContent-Length: " +
                        body.length + "\r\nConnection: close\r\n\r\n" + body).toByteArray())
                }
            } catch (_: java.net.SocketException) { check(server.isClosed) }
        }
        try {
            val link = library.addLink(url)
            assertEquals(0,count.get())
            val book = saveOffline(library,link,context.cacheDir,null) {}
            assertEquals(2,count.get())
            assertTrue(book.missing.isNotEmpty())
            verify(book)
            assertTrue(runCatching { saveOffline(library,book,context.cacheDir,null) {} }.isFailure)
            assertEquals(3,count.get())
            server.close()
            val reopened = library.reopen(book.id)
            assertEquals(book.revision,reopened.revision)
            assertEquals(book.itemId,link.itemId)
            assertTrue(library.file(book).readText().contains("Latency"))
            assertEquals("DO_NOT_COPY",library.notes(book.id).single().body)
        } finally {
            server.close()
            worker.join(2000)
            library.list().singleOrNull { it.url == url }?.let { library.remove(it.id) }
        }
        Unit
    }

    @Test fun pdfTextLayerAndEmptyPageRange() = runBlocking {
        PDFBoxResourceLoader.init(context)
        val file = File.createTempFile("extract",".pdf",context.cacheDir)
        try {
            PDDocument().use { pdf ->
                val page = PDPage()
                pdf.addPage(page)
                PDPageContentStream(pdf,page).use {
                    it.beginText()
                    it.setFont(PDType1Font.HELVETICA,12f)
                    it.newLineAtOffset(20f,500f)
                    it.showText("Latency " + UUID.randomUUID())
                    it.endText()
                }
                pdf.addPage(PDPage())
                pdf.save(file)
            }
            val book = library.collect(Uri.fromFile(file))
            try {
                val original = file.readBytes()
                library.saveNote(PersonalNote(book.id,1,book.revision,body="DO_NOT_COPY"))
                for (format in targets(book.format)) {
                    val out = ByteArrayOutputStream()
                    convertDocument(context,book,library.file(book),format,"1",out) {}
                    deliveryFixture(context,"PDF."+format.ext,out.toByteArray())
                    assertTrue(out.toByteArray().decodeToString().contains("Latency"))
                    assertFalse(out.toByteArray().decodeToString().contains("DO_NOT_COPY"))
                    assertArrayEquals(original,library.file(book).readBytes())
                    val error = runCatching { convertDocument(context,book,file,format,"2",out) {} }.exceptionOrNull()
                    assertTrue(error?.message.orEmpty().contains("文字层"))
                }
            } finally { library.remove(book.id) }
        } finally { file.delete() }
    }

    @Test fun conversionTraversesOnceAndOnlyExtractsSelectedPages() {
        PDFBoxResourceLoader.init(context)
        val file = File.createTempFile("page-visits-", ".pdf", context.cacheDir)
        try {
            PDDocument().use { pdf ->
                repeat(100) { i ->
                    val page = PDPage()
                    pdf.addPage(page)
                    PDPageContentStream(pdf,page).use {
                        it.beginText()
                        it.setFont(PDType1Font.HELVETICA,12f)
                        it.newLineAtOffset(20f,500f)
                        it.showText("Page ${i + 1} https://example.org/a?secret=token")
                        it.endText()
                    }
                }
                pdf.save(file)
            }
            val before = file.readBytes()
            for (range in listOf("", "2,50,100")) {
                val seen = mutableListOf<Int>()
                val visits = PageVisits()
                extractPdfText(context,file,range,{},visits) { page,text ->
                    assertEquals("Page $page https://example.org/a",text.trim())
                    seen += page
                }
                assertEquals(if (range.isEmpty()) (1..100).toList() else listOf(2,50,100),seen)
                assertEquals(PageVisits(1,100,seen.size),visits)
            }
            assertArrayEquals(before,file.readBytes())
        } finally { file.delete() }
    }

    @Test fun batchOutputChecksLastPageAndDiscardsCancelledWork() {
        val file = File.createTempFile("batches-", ".pdf", context.cacheDir)
        try {
            Typesetter(context) {}.use { pages ->
                pages.add("42 lines per page\n".repeat(42 * 32) + "final")
                val count = file.outputStream().use { pages.finish(it) }
                assertEquals(33,count)
                assertEquals(2,pages.batches)
            }
            verifyPdf(file,33) {}
            val text = mutableListOf<String>()
            extractPdfText(context,file,"1,33",{}) { _,value -> text += value }
            assertTrue(text.first().contains("42 lines"))
            assertEquals("final",text.last().trim())
            var stage: File? = null
            var delivered = false
            val failure = runCatching {
                stagedOutput(context,{},{ delivered = true }) {
                    stage = it
                    it.writeText("partial")
                    throw InterruptedIOException("cancel")
                }
            }.exceptionOrNull()
            assertTrue(failure is InterruptedIOException)
            assertFalse(delivered)
            assertFalse(requireNotNull(stage).exists())
        } finally { file.delete() }
    }
}
