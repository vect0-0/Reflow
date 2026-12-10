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
import org.junit.Test
import java.io.File
import java.io.OutputStream

class PasswordBoundaryTest {
    private val limit = 16 * 1024 * 1024
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun encryptedOriginalAtLimitOpensAndOneExtraByteIsRefused() {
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
                if (length == limit) {
                    val (fd, encrypted) = PasswordReader.open(ctx, file, "reader".toCharArray())
                    fd.use { PdfRenderer(it).use { renderer -> assertEquals(1, renderer.pageCount) } }
                    check(encrypted)
                } else {
                    val error = assertThrows(PdfPolicyException::class.java) {
                        PasswordReader.open(ctx, file, "reader".toCharArray()).first.close()
                    }
                    check(error.message.orEmpty().contains("加密文档超过"))
                }
            }
        } finally { file.delete() }
    }

    @Test fun decryptedSinkAdmitsExactly16MiBForSingleAndBulkWrites() {
        // Directly exercise the distinct sink limit without relying on PDFBox serialization size.
        val type = Class.forName(PasswordReader::class.java.name + "\$PageBytes")
        val ctor = type.getDeclaredConstructor().apply { isAccessible = true }
        val erase = type.getDeclaredMethod("erase").apply { isAccessible = true }
        val stream = ctor.newInstance() as OutputStream
        try {
            val block = ByteArray(65536)
            repeat(limit / block.size - 1) { stream.write(block) }
            stream.write(block, 0, block.size - 1)
            stream.write(0)
            assertThrows(PdfPolicyException::class.java) { stream.write(1) }
            assertThrows(PdfPolicyException::class.java) { stream.write(block, 0, 1) }
        } finally { erase.invoke(stream) }
    }
}
