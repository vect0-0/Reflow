package cn.yuegou.app

import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import androidx.core.content.FileProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import cn.yuegou.engine.PdfContentSession
import cn.yuegou.engine.PdfView
import cn.yuegou.storage.Book
import cn.yuegou.storage.Library
import cn.yuegou.storage.PersonalNote
import cn.yuegou.storage.PdfPosition
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.Closeable
import java.io.File
import java.util.UUID

class PdfRecallTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app = inst.targetContext
    private val library = Library(app)
    private val device = UiDevice.getInstance(inst)
    private fun node(label: String) = requireNotNull(device.wait(Until.findObject(By.text(label)), 12000)) { label }
    private fun await(label: String, probe: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + 12000
        do {
            if (probe()) return
            SystemClock.sleep(100)
        } while (SystemClock.elapsedRealtime() < end)
        throw AssertionError(label)
    }

    private fun pdf(view: View): PdfView? {
        if (view is PdfView) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) pdf(view.getChildAt(i))?.let { return it }
        return null
    }

    private inner class Fixture : Closeable {
        val file = File.createTempFile("recall", ".pdf", File(app.cacheDir,"finished-outputs").apply { mkdirs() })
        val book: Book
        init {
            val paint = Paint().apply { textSize = 17f }
            val doc = PdfDocument()
            try {
                for (index in 1..42) {
                    val page = doc.startPage(PdfDocument.PageInfo.Builder(400,1600,index).create())
                    page.canvas.drawText(file.name, 12f, 48f, paint)
                    if (index == 7) {
                        page.canvas.drawText("latency", 48f, 120f, paint)
                        page.canvas.drawText("latency", 48f, 1250f, paint)
                    }
                    doc.finishPage(page)
                }
                file.outputStream().use { doc.writeTo(it) }
            } finally { doc.close() }
            val uri = FileProvider.getUriForFile(app, "${app.packageName}.fixtures", file, file.name)
            book = runBlocking { library.collect(uri) }
        }
        override fun close() { library.remove(book.id); file.delete() }
    }

    @Test fun samePagePanReopensAtOriginalCropAndScale() {
        Fixture().use { a ->
            val position = PdfPosition(42, 2.5f, .61f, .42f, .08f, .06f, .96f, .91f, "free")
            library.markOpened(a.book)
            library.progress(a.book, position)
            ActivityScenario.launch(MainActivity::class.java).use { activity ->
                fun openAt(x: Float) {
                    requireNotNull(device.wait(Until.findObject(By.descStartsWith("继续阅读：")), 12000)).click()
                    await("Page 42 viewport was not restored") {
                        var ok = false
                        activity.onActivity { host ->
                            val view = pdf(host.window.decorView) ?: return@onActivity
                            val anchor = view.captureViewport() ?: return@onActivity
                            if (anchor.page == 42 && kotlin.math.abs(anchor.x - x) < .001f &&
                                kotlin.math.abs(anchor.y - position.y) < .001f && anchor.zoom == 2.5) {
                                val left = view.pageToScreen(42, position.left, position.top)!!
                                val right = view.pageToScreen(42, position.right, position.bottom)!!
                                ok = kotlin.math.abs((right.x - left.x) - view.width * 2.5f) <= 1f
                            }
                        }
                        ok
                    }
                }
                openAt(.61f)
                activity.onActivity { host ->
                    val view = requireNotNull(pdf(host.window.decorView))
                    view.restoreViewport(requireNotNull(view.captureViewport()).copy(x = .74f))
                }
                await("Same-page motion did not update SQLite") {
                    library.pdfPosition(a.book)?.let { kotlin.math.abs(it.x - .74f) < .001f } == true
                }
                device.pressBack()
                openAt(.74f)
            }
        }
    }

    @Test fun secondOccurrenceReturnsToNotesAndResumesOnlyOnConfirmation() {
        Fixture().use { a -> Fixture().use { b ->
            library.markOpened(a.book.id)
            val position = PdfPosition(42, 2.5f, .70f, .42f, .08f, .06f, .96f, .91f, "free")
            library.progress(a.book, position)
            library.markOpened(b.book.id)
            val before = library.reopen(a.book.id)
            val hits = PdfContentSession(app,a.file).use { session ->
                runBlocking { session.page(7).search("latency") }
            }
            assertEquals(2, hits.size)
            val hit = hits.last()
            val note = library.saveNote(PersonalNote(a.book.id,7,0,"对比延迟 ${UUID.randomUUID().toString().take(4)}",hit.text,hit.start,hit.end))
            ActivityScenario.launch(MainActivity::class.java).use { activity ->
                fun locate() {
                    node(note.body)
                    node("查看原文").click()
                    node("临时查阅 · 续读仍在第 42 页")
                    await("Did not reveal the second occurrence") {
                        var found = false
                        activity.onActivity { host ->
                            val reader = pdf(host.window.decorView) ?: return@onActivity
                            val rect = hit.rects.first()
                            val target = reader.pageToScreen(7,rect.left,rect.top) ?: return@onActivity
                            found = target.y in 0f..reader.height.toFloat() &&
                                (reader.pageToScreen(7,rect.left,hits.first().rects.first().top)?.y ?: 0f) < 0
                        }
                        return@await found
                    }
                }
                node("笔记").click()
                locate()
                node("返回").click()
                node(note.body)
                assertEquals(before, library.reopen(a.book.id))
                assertEquals(position, library.pdfPosition(before))
                assertEquals(b.book.id, library.list().first().id)
                locate()
                node("从这里继续读").click()
                await("Explicit resume did not take over") {
                    library.list().first().let { it.id == a.book.id && it.page == 7 }
                }
            }
        } }
    }
}
