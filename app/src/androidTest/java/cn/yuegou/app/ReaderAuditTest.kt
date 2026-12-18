package cn.yuegou.app

import android.content.Context
import android.content.Intent
import android.graphics.Point
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.ViewConfiguration
import androidx.core.content.FileProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import cn.yuegou.engine.ContentRect
import cn.yuegou.engine.PdfContentSession
import cn.yuegou.engine.PdfView
import cn.yuegou.storage.AnnotationStore
import cn.yuegou.storage.Library
import cn.yuegou.storage.TextAnnotation
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import kotlin.math.roundToInt

@RunWith(AndroidJUnit4::class)
class ReaderAuditTest {
    private val app: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
    private val library = Library(app)
    private val store = AnnotationStore(app)
    private val timeout = 10000L

    private fun <T : Any> await(message: String, probe: () -> T?): T {
        val end = SystemClock.elapsedRealtime() + timeout
        do { probe()?.let { return it }; SystemClock.sleep(60) } while (SystemClock.elapsedRealtime() < end)
        throw AssertionError(message)
    }

    private fun click(label: String) = requireNotNull(device.wait(Until.findObject(By.text(label)), timeout)) {
        "Missing action: $label; foreground=${device.currentPackageName}; controls=" +
            device.findObjects(By.clickable(true)).mapNotNull { it.text ?: it.contentDescription }.take(20)
    }.click()

    private fun pdfView(view: View): PdfView? {
        if (view is PdfView) return view.takeIf { it.isAttachedToWindow && it.isShown && it.hasWindowFocus() }
        if (view is ViewGroup) for (i in view.childCount - 1 downTo 0) pdfView(view.getChildAt(i))?.let { return it }
        return null
    }

    // The page transform is used only to locate fixture glyphs. Every mutation goes through
    // a physical pointer gesture or an accessibility click, never a Reader callback or store API.
    private fun touch(activity: ActivityScenario<MainActivity>, r: ContentRect, hold: Boolean = false,
                      replaced: PdfView? = null) {
        device.waitForIdle()
        var last: Pair<PdfView, Point>? = null
        var stableSince = 0L
        val pt = await("First-page glyph not stable: $r") {
            var result: Pair<PdfView, Point>? = null
            activity.onActivity { a ->
                val v = pdfView(a.window.decorView) ?: return@onActivity
                if (v === replaced || v.pageCount == 0 || v.onFirstPaint != null) return@onActivity
                val p = v.pageToScreen(1,(r.left+r.right)/2,(r.top+r.bottom)/2) ?: return@onActivity
                if (p.x !in 0f..v.width.toFloat() || p.y !in 0f..v.height.toFloat()) return@onActivity
                val xy = IntArray(2); v.getLocationOnScreen(xy)
                result = v to Point(xy[0]+p.x.roundToInt(), xy[1]+p.y.roundToInt())
            }
            // Saving publishes the database row before the saved PDF and its review
            // layer replace the old view. Identical coordinates alone are not stable.
            val now = SystemClock.uptimeMillis()
            if (result != last) stableSince = now
            last = result
            result?.second?.takeIf { now - stableSince >= (if (replaced == null) 60 else 250) }
        }
        if (hold) device.executeShellCommand("input swipe ${pt.x} ${pt.y} ${pt.x} ${pt.y} ${ViewConfiguration.getLongPressTimeout()+350}")
        else assertTrue(device.click(pt.x, pt.y))
    }

    private fun rows(id: String, description: String, predicate: (List<TextAnnotation>) -> Boolean) =
        await(description) { runBlocking { store.page(id,1) }.takeIf(predicate) }

    private inner class Fixture : java.io.Closeable {
        private val unique = UUID.randomUUID().toString()
        val name = "audit-probe-$unique.pdf"
        private val source = File(File(app.cacheDir,"finished-outputs").apply { mkdirs() },name)
        init {
            // Unique bytes isolate content-addressed imports without clearing anyone's shelf.
            source.outputStream().use { out ->
                app.assets.open("reflow-selection.pdf").use { it.copyTo(out) }
                out.write("\n% $unique\n".toByteArray())
            }
        }
        val rects by lazy { PdfContentSession(app, source).use { parser -> runBlocking {
            val p = parser.page(1)
            listOf("按", "跨").map { word ->
                val i = p.text.indexOf(word); check(i >= 0) { "Missing fixture word: $word" }
                p.select(i,i+1)!!.rects.single()
            }
        } } }
        val id by lazy { await("Not imported: $name") { library.list().singleOrNull { it.name == name }?.id } }
        fun intent(): Intent {
            val uri = FileProvider.getUriForFile(app,"${app.packageName}.fixtures",source,name)
            return Intent(Intent.ACTION_VIEW).setClass(app,MainActivity::class.java).setDataAndType(uri,"application/pdf")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        fun launch() = ActivityScenario.launch<MainActivity>(intent().addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        override fun close() {
            library.list().singleOrNull { it.name == name }?.let { library.remove(it.id) }
            source.delete()
        }
    }

    private fun pdfAction(label: String) {
        requireNotNull(device.wait(Until.findObject(By.desc("PDF 标记")), timeout)).click()
        click(label)
    }

    private fun shown(label: String) = assertTrue("Missing: $label; foreground=${device.currentPackageName}", device.wait(Until.hasObject(By.text(label)), timeout))

    private fun db(id: String) = runBlocking { store.page(id, 1) }

    // Toggle chrome on blank paper, never on one of the selected glyphs.
    private val blank = ContentRect(.50f,.50f,.50f,.50f)
    private fun chrome(reader: ActivityScenario<MainActivity>) {
        device.waitForIdle()
        if (!device.hasObject(By.desc("阅读设置"))) touch(reader,blank)
        assertTrue(device.wait(Until.hasObject(By.desc("阅读设置")), timeout))
    }


    @Test fun activityRecreationPreservesUnfinishedComment() = Fixture().use { f ->
        f.launch().use { reader ->
            touch(reader, f.rects.first(), true)
            pdfAction("写 PDF 批注")
            val text = "unfinished note"
            val field = By.clazz("android.widget.EditText")
            val editor = await("New-comment editor was not ready") { device.findObjects(field).lastOrNull() }
            editor.text = text
            device.pressBack(); device.waitForIdle()
            if (!device.hasObject(By.text("继续阅读")) && device.hasObject(field)) device.pressBack()
            click("继续阅读")
            shown(text)
            assertTrue(db(f.id).isEmpty())
            reader.recreate()
            val restored = device.wait(Until.hasObject(By.clazz("android.widget.EditText").text(text)), timeout)
            val plainReader = device.hasObject(By.descStartsWith("PDF 原页"))
            val shelf = device.hasObject(By.desc("装扮文库"))
            assertTrue("Draft editor missing after same-process recreation: plainReader=$plainReader shelf=$shelf committedRows=${db(f.id).size}", restored)
        }
    }

    @Test fun activityRecreationPreservesStagedHighlight() = Fixture().use { f ->
        f.launch().use { reader ->
            touch(reader, f.rects.first(), true)
            pdfAction("PDF 高亮")
            chrome(reader)
            shown("保存副本")
            assertTrue(db(f.id).isEmpty())
            reader.recreate()
            chrome(reader)
            val hasSave = device.hasObject(By.text("保存副本"))
            touch(reader, f.rects.first(), true)
            requireNotNull(device.wait(Until.findObject(By.desc("PDF 标记")), timeout)).click()
            val canRemove = device.wait(Until.hasObject(By.text("取消 PDF 高亮")), timeout)
            val canCreate = device.hasObject(By.text("PDF 高亮"))
            assertTrue("After recreation, staged highlight: save=$hasSave remove=$canRemove create=$canCreate committedRows=${db(f.id).size}",hasSave && canRemove)
        }
    }

    @Test fun personalHighlightIsIndependentOfPdfAnnotations() = Fixture().use { f ->
        f.launch().use { reader ->
            touch(reader, f.rects.first(), true)
            click("高亮")
            val saved = await("Highlight was not committed") { library.notes(f.id).singleOrNull() }
            assertTrue(saved.highlight)
            assertEquals("按", saved.quote)
            assertTrue(db(f.id).isEmpty())
            assertFalse(device.hasObject(By.text("保存副本")))
        }
    }

    @Test fun personalNoteSurvivesRecreationAndDoesNotBecomePdfAnnotation() = Fixture().use { f ->
        f.launch().use { reader ->
            touch(reader, f.rects.first(), true)
            click("记笔记")
            val field = By.clazz("android.widget.EditText")
            val body = "private observation"
            val editor = await("No personal editor") { device.findObjects(field).lastOrNull() }
            editor.text = body
            reader.recreate()
            assertTrue("Personal draft missing", device.wait(Until.hasObject(By.clazz("android.widget.EditText").text(body)), timeout))
            shown("已存本机")
            click("完成")
            val note = await("Missing committed note") { library.notes(f.id).singleOrNull() }
            assertEquals(body, note.body)
            assertEquals("按", note.quote)
            assertFalse(note.highlight)
            assertTrue(db(f.id).isEmpty())
        }
    }

    @Test fun standardAccessibilityClickOpensReaderTools() = Fixture().use { f ->
        f.launch().use { reader ->
            await("No rendered PDF") {
                var clicked = false
                reader.onActivity { activity ->
                    val view = pdfView(activity.window.decorView)
                    if (view != null && view.pageCount > 0) {
                        clicked = view.performAccessibilityAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK, null)
                    }
                }
                clicked.takeIf { it }
            }
            assertTrue(device.wait(Until.hasObject(By.desc("阅读设置")), timeout))
        }
    }

    private fun output(reader: ActivityScenario<MainActivity>) {
        chrome(reader)
        requireNotNull(device.wait(Until.findObject(By.desc("更多")),timeout)).click()
        click("分享或导出")
        shown("输出版本")
    }

    @Test fun lastSavedVersionIgnoresPendingHighlight() = Fixture().use { f ->
        f.launch().use { reader ->
            touch(reader, f.rects.first(), true)
            pdfAction("PDF 高亮")
            val original = await("Reader did not regain focus after the annotation menu closed") {
                var view: PdfView? = null
                reader.onActivity { view = pdfView(it.window.decorView) }
                view
            }
            click("保存副本")
            rows(f.id,"First highlight was not committed") { it.singleOrNull()?.quote == "按" }
            assertTrue("Save still pending", device.wait(Until.gone(By.text("保存副本")), timeout))
            touch(reader, f.rects.last(), true, replaced = original)
            pdfAction("PDF 高亮")
            output(reader)
            click("已保存副本")
            shown("分享副本")
            assertEquals("按",db(f.id).single().quote)
            requireNotNull(device.wait(Until.findObject(By.desc("关闭")),timeout)).click()
            shown("保存副本")
        }
    }

    @Test fun saveAndOutputSelectsSavedCopy() = Fixture().use { f ->
        f.launch().use { reader ->
            touch(reader, f.rects.first(), true)
            pdfAction("PDF 高亮")
            output(reader)
            click("保存当前修改并输出")
            assertTrue(db(f.id).isEmpty())
            click("导出副本")
            rows(f.id, "Save failed to publish one annotation") { it.size == 1 }
            assertTrue(device.wait(Until.hasObject(By.pkg(java.util.regex.Pattern.compile(".*\\.documentsui")).depth(0)), timeout))
            device.pressBack()
            shown("已取消，未导出文件")
            val original = device.hasObject(By.text("分享原件"))
            val edited = device.hasObject(By.text("分享副本"))
            assertTrue("Save-and-output lost its choice: shareOriginal=$original shareEdited=$edited; annotation is committed", edited && !original)
        }
    }
}
