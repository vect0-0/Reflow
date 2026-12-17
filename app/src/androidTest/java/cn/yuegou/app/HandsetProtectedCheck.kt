package cn.yuegou.app

import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import cn.yuegou.engine.PdfBoxContent
import cn.yuegou.engine.PdfContentSession
import cn.yuegou.engine.ProtectedContent
import cn.yuegou.storage.BookFormat
import cn.yuegou.storage.Library
import cn.yuegou.storage.PdfPasswordException
import cn.yuegou.storage.ProtectedPdfSession
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.encryption.AccessPermission
import com.tom_roush.pdfbox.pdmodel.encryption.StandardProtectionPolicy
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import org.junit.Assert.assertThrows

/** Dedicated, untimed check. Never imports or changes the shelf, logs pixels or exports content. */
internal class HandsetProtectedCheck {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val context = inst.targetContext
    private val sha = "723e2001573429ce6dbc4a2fd38b1308e33fac9b768b4850984d6c90e1c8f0ed"
    private fun log(line: String) = inst.sendStatus(1, Bundle().apply { putString("a00",line) })

    private fun verify(file: File) {
        check(file.length() == 264638098L)
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val data = ByteArray(128 * 1024)
            while (true) {
                val n = input.read(data)
                if (n < 0) break
                digest.update(data, 0, n)
            }
        }
        check(digest.digest().joinToString("") { "%02x".format(it) } == sha)
    }

    fun run() {
        val library = Library(context)
        val book = checkNotNull(library.find(sha))
        check(book.format == BookFormat.PDF && book.encrypted && book.name == "A00-protected.pdf")
        check(book.revision == 0L && book.pages == 65 && book.id == sha && book.digest == sha)
        val file = library.file(book)
        verify(file)
        val wrong = "incorrect".toCharArray()
        try {
            check(assertThrows(PdfPasswordException::class.java) { library.reopen(sha, wrong) }.wrongPassword)
        } finally { wrong.fill('\u0000') }
        log("protected_wrong_password=denied")

        val session = ProtectedPdfSession()
        session.use {
            val pass = "test21".toCharArray()
            try { check(library.reopen(sha, pass, session) == book) } finally { pass.fill('\u0000') }
            val content = ProtectedContent({ session.canExtract(sha) },
                { library.openReader(book, file, protectedSession = session) })
            PdfContentSession(context, file, protected = content).use { reader ->
                kotlinx.coroutines.runBlocking {
                    check(!reader.permissions().extract && reader.protectedMarks().isEmpty())
                    check(reader.labels().size == 65 && reader.page(33).text.isEmpty())
                }
                log("protected_proxy_navigation=verified protected_proxy_extract=denied")
            }
            library.openReader(book, file, protectedSession = session).use { descriptor ->
                PdfRenderer(descriptor).use { renderer ->
                    check(renderer.pageCount == 65)
                    val signatures = mutableSetOf<Int>()
                    val bitmap = Bitmap.createBitmap(306, 396, Bitmap.Config.ARGB_8888)
                    val pixels = IntArray(128 * 128)
                    try {
                        for (number in listOf(1, 33, 65)) {
                            bitmap.eraseColor(android.graphics.Color.WHITE)
                            renderer.openPage(number - 1).use { page ->
                                check(page.index == number - 1)
                                page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            }
                            bitmap.getPixels(pixels, 0, 128, 80, 110, 128, 128)
                            val min = pixels.minOf { it and 255 }
                            val max = pixels.maxOf { it and 255 }
                            check(max - min > 32 && signatures.add(pixels.contentHashCode()))
                            log("protected_page=$number raster=verified")
                        }
                    } finally {
                        pixels.fill(0)
                        bitmap.eraseColor(0)
                        bitmap.recycle()
                    }
                }
            }
        }
        assertThrows(IOException::class.java) { library.openReader(book, file, protectedSession = session).close() }
        verify(file)
        check(library.find(sha) == book)
        log("protected_revoked=yes protected_original=verified")
        restrictedUser()
    }

    // A00 uses one password for owner and user. A distinct user credential is needed to test denial.
    private fun restrictedUser() {
        val file = File.createTempFile("restricted-", ".pdf", context.cacheDir)
        try {
            PDDocument().use { doc ->
                doc.addPage(PDPage())
                val policy = AccessPermission().apply { setCanExtractContent(false) }
                doc.protect(StandardProtectionPolicy("owner", "reader", policy))
                doc.save(file)
            }
            PdfBoxContent.open(context, file, "reader").use { content ->
                check(!content.permissions.extract && content.page(1).text.isEmpty())
                assertThrows(IllegalStateException::class.java) { content.search("probe") }
            }
        } finally { check(file.delete()) }
        log("protected_distinct_user_extract=denied")
    }
}
