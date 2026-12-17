package cn.yuegou.storage

import android.graphics.pdf.PdfRenderer
import androidx.test.platform.app.InstrumentationRegistry
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.encryption.AccessPermission
import com.tom_roush.pdfbox.pdmodel.encryption.StandardProtectionPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import android.os.ParcelFileDescriptor.AutoCloseInputStream
import java.io.IOException
import org.junit.Test
import java.io.File

class PasswordBoundaryTest {
    private val limit = 16 * 1024 * 1024
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun independentReadersAreBoundToOneAuthorization() {
        PDFBoxResourceLoader.init(ctx)
        val file = File.createTempFile("session-", ".pdf", ctx.cacheDir)
        try {
            PDDocument().use { doc ->
                doc.addPage(PDPage())
                doc.protect(StandardProtectionPolicy("owner", "reader", AccessPermission()))
                doc.save(file)
            }
            val session = ProtectedPdfSession()
            session.use {
                val (validation, encrypted) = PasswordReader.open(ctx, file, "reader".toCharArray(), session, "one")
                check(encrypted)
                validation.use { fd -> PdfRenderer(fd).use { renderer -> assertEquals(1, renderer.pageCount) } }
                assertThrows(IOException::class.java) { session.reader(ctx, "other") }
                AutoCloseInputStream(session.reader(ctx, "one")).use { a ->
                    AutoCloseInputStream(session.reader(ctx, "one")).use { b ->
                        assertEquals('%'.code, a.read())
                        assertEquals('%'.code, b.read())
                        assertEquals('P'.code, a.read())
                        assertEquals('P'.code, b.read())
                    }
                }
                session.reader(ctx, "one").use { fd -> PdfRenderer(fd).use { renderer -> assertEquals(1, renderer.pageCount) } }
            }
            assertThrows(IOException::class.java) { session.reader(ctx, "one") }
            assertThrows(IOException::class.java) { PasswordReader.open(ctx, file, "reader".toCharArray(), session, "one") }
        } finally { file.delete() }
    }

    @Test fun encryptedOriginalOpensBeyondPrevious16MiBLimit() {
        PDFBoxResourceLoader.init(ctx)
        val file = File.createTempFile("password-limit-", ".pdf", ctx.cacheDir)
        try {
            PDDocument().use { doc ->
                doc.addPage(PDPage())
                doc.protect(StandardProtectionPolicy("owner", "reader", AccessPermission()))
                doc.save(file)
            }
            val pdf = file.readBytes()
            val trailerOffset = pdf.toString(Charsets.ISO_8859_1).lastIndexOf("startxref")
            check(trailerOffset > 0)
            // Padding at the end of the trailer leaves every indirect object and xref offset intact.
            for (length in listOf(limit, limit + 1)) {
                file.outputStream().use { out ->
                    out.write(pdf, 0, trailerOffset)
                    var padding = length - pdf.size
                    val spaces = ByteArray(65536) { 32 }
                    while (padding > 0) {
                        val count = minOf(spaces.size, padding)
                        out.write(spaces, 0, count)
                        padding -= count
                    }
                    out.write(pdf, trailerOffset, pdf.size - trailerOffset)
                }
                assertEquals(length.toLong(), file.length())
                val (fd, encrypted) = PasswordReader.open(ctx, file, "reader".toCharArray())
                fd.use { PdfRenderer(it).use { renderer -> assertEquals(1, renderer.pageCount) } }
                check(encrypted)
            }
        } finally { file.delete() }
    }

    @Test fun encryptedSpillReopensMoreThan16MiBWithoutVisibleScratchFile() {
        val marker = "文档内容不落盘".toByteArray()
        val root = File(ctx.cacheDir, "private-buffer").apply { mkdirs() }
        try {
            PrivatePdfBuffer(root).use { scratch ->
                val stream = scratch.createBuffer()
                val block = ByteArray(65536)
                repeat(limit / block.size) { stream.write(block) }
                stream.write(marker)
                assertEquals(0, root.listFiles()!!.size)
                stream.seek(0)
                stream.write(marker)
                stream.seek(limit.toLong())
                check(stream.readFully(marker.size).contentEquals(marker))
                stream.seek(0)
                check(stream.readFully(marker.size).contentEquals(marker))
            }
        } finally { root.delete() }
    }
}
