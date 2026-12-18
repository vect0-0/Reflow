package cn.yuegou.app

import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import androidx.core.content.FileProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import cn.yuegou.storage.Book
import cn.yuegou.storage.Library
import cn.yuegou.storage.PdfPosition
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class ShelfToolsTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx = inst.targetContext
    private val device = UiDevice.getInstance(inst)
    private val library = Library(ctx)

    private fun node(selector: BySelector) =
        requireNotNull(device.wait(Until.findObject(selector), 12000)) { selector.toString() }

    private fun sample(): Book {
        val token = UUID.randomUUID().toString()
        val folder = File(ctx.cacheDir, "finished-outputs").apply { mkdirs() }
        val source = File(folder, "$token.pdf")
        try {
            val pdf = PdfDocument()
            try {
                for (n in 1..3) {
                    val page = pdf.startPage(PdfDocument.PageInfo.Builder(480, 720, n).create())
                    page.canvas.drawText("$token / $n", 32f, 120f, Paint().apply { textSize = 14f })
                    pdf.finishPage(page)
                }
                source.outputStream().use { pdf.writeTo(it) }
            } finally {
                pdf.close()
            }
            val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".fixtures", source, source.name)
            return runBlocking { library.collect(uri, title = "Tools-" + token.take(8)) }
        } finally {
            source.delete()
        }
    }

    @Test fun shelfPdfToolsPreserveRecentsAndExactPosition() {
        val created = mutableListOf<Book>()
        try {
            val book = sample().also { created.add(it) }
            val latest = sample().also { created.add(it) }
            library.setFavorite(book.id, true)
            library.markOpened(book)
            val position = PdfPosition(2, 1.75f, .38f, .28f, .03f, .02f, .96f, .97f, "free")
            library.progress(book, position)
            library.markOpened(latest)
            val before = library.list().map { it.id to it.lastOpened }
            val menu = By.desc("更多操作：" + book.name)

            fun checkShelf() {
                node(menu)
                device.waitForIdle()
                val books = library.list()
                assertEquals(before, books.map { it.id to it.lastOpened })
                val unchanged = books.single { it.id == book.id }
                assertEquals(position.page, unchanged.page)
                assertEquals(position, library.pdfPosition(unchanged))
            }

            ActivityScenario.launch(MainActivity::class.java).use {
                node(By.text("收藏")).click()
                node(menu).click()
                node(By.text("页面整理")).click()
                node(By.text("下一页")).click()
                node(By.textContains("源页 3"))
                node(By.text("关闭")).click()
                checkShelf()

                node(menu).click()
                node(By.text("分享、导出与转换")).click()
                node(By.text("文档工具"))
                node(By.text("分享或导出")).click()
                node(By.text("分享原件"))
                node(By.text("导出原件"))
                node(By.desc("关闭")).click()
                node(By.text("文档工具"))
                node(By.desc("关闭")).click()
                checkShelf()
            }
        } finally {
            created.forEach { library.remove(it.id) }
        }
    }
}
