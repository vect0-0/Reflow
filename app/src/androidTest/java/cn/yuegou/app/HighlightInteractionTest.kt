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
import androidx.test.uiautomator.Configurator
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
class HighlightInteractionTest {
    private val app: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
    private val library = Library(app)
    private val store = AnnotationStore(app)
    private val timeout = 10000L

    private fun <T : Any> await(message: String, probe: () -> T?): T {
        val end = SystemClock.elapsedRealtime() + timeout
        do { probe()?.let { return it }; SystemClock.sleep(60) } while (SystemClock.elapsedRealtime() < end)
        throw AssertionError("$message; foreground=${device.currentPackageName}; UI=" + device.findObjects(By.clickable(true)).mapNotNull { it.text ?: it.contentDescription }.take(20))
    }

    private fun click(label: String) = requireNotNull(device.wait(Until.findObject(By.text(label)), timeout)) {
        "Missing action: $label; foreground=${device.currentPackageName}; controls=" +
            device.findObjects(By.clickable(true)).mapNotNull { it.text ?: it.contentDescription }.take(20)
    }.click()

    private fun description(prefix: String) = requireNotNull(device.wait(Until.findObject(By.descStartsWith(prefix)), timeout)) {
        "Missing action description: $prefix; foreground=${device.currentPackageName}; UI=" + device.findObjects(By.clickable(true)).mapNotNull { it.text ?: it.contentDescription }.take(25)
    }

    private fun pdfView(view: View): PdfView? {
        if (view is PdfView) return view.takeIf { it.isAttachedToWindow && it.isShown && it.hasWindowFocus() && it.pageCount > 0 }
        if (view is ViewGroup) for (i in view.childCount - 1 downTo 0) pdfView(view.getChildAt(i))?.let { return it }
        return null
    }

    // The page transform is used only to locate fixture glyphs. Every mutation goes through
    // a physical pointer gesture or an accessibility click, never a Reader callback or store API.
    private fun touch(activity: ActivityScenario<MainActivity>, r: ContentRect, hold: Boolean = false) {
        device.waitForIdle()
        var last: Pair<PdfView, Point>? = null
        val pt = await("First-page glyph not stable: $r") {
            var result: Pair<PdfView, Point>? = null
            activity.onActivity { a ->
                val v = pdfView(a.window.decorView) ?: return@onActivity
                if (!v.isShown || !v.hasWindowFocus() || v.pageCount == 0 || v.onFirstPaint != null) return@onActivity
                val p = v.pageToScreen(1,(r.left+r.right)/2,(r.top+r.bottom)/2) ?: return@onActivity
                if (p.x !in 0f..v.width.toFloat() || p.y !in 0f..v.height.toFloat()) return@onActivity
                val xy = IntArray(2); v.getLocationOnScreen(xy)
                result = v to Point(xy[0]+p.x.roundToInt(), xy[1]+p.y.roundToInt())
            }
            val stable = result?.takeIf { it == last }?.second
            last = result
            stable
        }
        if (hold) device.executeShellCommand("input swipe ${pt.x} ${pt.y} ${pt.x} ${pt.y} ${ViewConfiguration.getLongPressTimeout()+350}")
        else assertTrue(device.click(pt.x, pt.y))
    }

    private fun rows(id: String, description: String, predicate: (List<TextAnnotation>) -> Boolean) =
        await(description) { runBlocking { store.page(id,1) }.takeIf(predicate) }

    private inner class Fixture : java.io.Closeable {
        private val unique = UUID.randomUUID().toString()
        val name = "selection-ui-$unique.pdf"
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

    private fun stageColor(reader: ActivityScenario<MainActivity>, r: ContentRect, color: String) {
        touch(reader,r,true)
        pdfAction("PDF 高亮")
        touch(reader,r)
        pdfAction("更改标记颜色")
        description("$color，").click()
        assertTrue(device.wait(Until.gone(By.descStartsWith("$color，")), timeout))
    }

    // Toggle chrome on blank paper, never on one of the selected glyphs.
    private val blank = ContentRect(.50f,.50f,.50f,.50f)
    private fun chrome(reader: ActivityScenario<MainActivity>, action: () -> Unit = {}) {
        // Every UiAutomator lookup waits for global idle, which can outlast the
        // three-second toolbar. Keep the actual element timeouts and assertions.
        val config = Configurator.getInstance()
        val previous = config.waitForIdleTimeout
        try {
            config.setWaitForIdleTimeout(minOf(previous, 200L))
            if (!device.wait(Until.hasObject(By.desc("阅读设置")), 400)) touch(reader,blank)
            assertTrue("Reader tools missing: " + device.currentPackageName, device.wait(Until.hasObject(By.desc("阅读设置")), timeout))
            action()
        } finally {
            config.setWaitForIdleTimeout(previous)
        }
    }

    @Test fun explicitlySaveThenReselectOnlyAAndVerifyBAfterReopen() = Fixture().use { f ->
        val (a,b) = f.rects
        val untouched = f.launch().use { reader ->
            stageColor(reader,a,"草绿")
            stageColor(reader,b,"天蓝")
            assertEquals(emptyList<TextAnnotation>(), db(f.id))
            chrome(reader) { click("保存副本") }
            val both = rows(f.id,"Expected both independent highlights after save") { it.size == 2 }
            val target = both.single { it.quote.contains("按") }; assertEquals(0x668BC34A,target.color)
            val other = both.single { it.quote.contains("跨") }; assertEquals(0x6642A5F5,other.color)
            touch(reader,a); pdfAction("更改标记颜色"); description("粉红，").click()
            chrome(reader) {
                assertEquals(both, db(f.id))
                click("保存副本")
            }
            val recolored = rows(f.id,"Expected only A recolored") { changes -> changes.any { it.id == target.id && it.color == 0x66F06292 } }
            val pink = recolored.single { it.id == target.id }
            assertEquals(target.copy(color=0x66F06292, updatedAt=pink.updatedAt), pink)
            assertEquals(other,recolored.single { it.id == other.id })
            // Long-press again rather than tap: this must identify the existing A, not add a new A.
            touch(reader,a,true); pdfAction("取消 PDF 高亮")
            assertEquals(recolored, db(f.id))
            device.pressBack(); click("继续阅读")
            assertTrue("Leave prompt did not close", device.wait(Until.gone(By.text("保存并离开")), timeout))
            device.waitForIdle()
            assertEquals(recolored, db(f.id))
            device.pressBack(); click("保存并离开")
            rows(f.id,"Save on exit must remove A and preserve B") { it == listOf(other) }
            assertTrue("Saved copy must stay recent", library.reopen(f.id).opened > 0)
            description("添加资料")
            description("继续阅读："); Unit
            other
        }
        ActivityScenario.launch(MainActivity::class.java).use { reopened ->
            description("继续阅读：").click()
            touch(reopened,a); assertTrue(device.wait(Until.hasObject(By.desc("阅读设置")), timeout))
            touch(reopened,b); pdfAction("更改标记颜色"); description("天蓝，当前颜色")
            assertEquals(listOf(untouched),db(f.id))
        }
    }

    @Test fun incomingDocumentCanBeDeclinedThenAcceptedWithoutLeakingEdits() = Fixture().use { first ->
        Fixture().use { second -> first.launch().use { reader ->
            stageColor(reader,first.rects.first(),"草绿")
            reader.onActivity { it.startActivity(second.intent()) }
            click("继续阅读")
            chrome(reader) { shown(first.name) }
            assertFalse(library.list().any { it.name == second.name })
            reader.onActivity { it.startActivity(second.intent()) }
            click("放弃修改")
            val secondId = second.id
            await("Second document did not reach a readable frame") { library.reopen(secondId).opened.takeIf { it > 0 } }
            chrome(reader) { shown(second.name) }
            stageColor(reader,second.rects.last(),"天蓝")
            chrome(reader) { click("保存副本") }
            rows(secondId,"Second document did not save its own mark") { it.size == 1 && it.single().quote.contains("跨") }
            assertTrue("Discarded first-document draft leaked",db(first.id).isEmpty())
        } }
    }

    @Test fun nativeCommentSurvivesIndependentHighlightRemoval() = Fixture().use { f ->
        f.launch().use { reader ->
            val r=f.rects.first();touch(reader,r,true);pdfAction("PDF 高亮");touch(reader,r,true);pdfAction("写 PDF 批注")
            val fields=By.clazz("android.widget.EditText")
            await("Expected only comment input") { device.findObjects(fields).singleOrNull() }.text="Please review"
            // The IME can move the dialog between locating the button and dispatching its tap.
            val done = By.text("完成").enabled(true).pkg("cn.yuegou.app")
            assertTrue("Enabled save action not found",device.wait(Until.hasObject(done),timeout))
            device.waitForIdle()
            var previous: android.graphics.Rect? = null
            await("Save button did not settle") {
                val action = device.findObject(done) ?: return@await null
                val bounds = action.visibleBounds
                action.takeIf { bounds == previous && !bounds.isEmpty }.also { previous=bounds }
            }.click()
            assertTrue("Comment editor did not close",device.wait(Until.gone(fields), timeout))
            description("查看未署名的批注").click(); shown("Please review")
            assertFalse(device.hasObject(By.text("写回复")))
            assertFalse(device.hasObject(By.text("更改署名")))
            click("关闭")
            touch(reader,r,true);pdfAction("取消 PDF 高亮")
            chrome(reader) { click("保存副本") }
            rows(f.id,"Native comment was lost or highlight survived") { all ->
                all.singleOrNull()?.let { it.kind=="discussion" && it.author==null && it.body=="Please review" } == true
            }
            // The committed row precedes the new review layer. Let the old bar
            // close before tapping the new paper for a fresh toolbar interval.
            assertTrue("Save still pending", device.wait(Until.gone(By.text("保存副本")), timeout))
            assertTrue("Saved reader did not settle", device.wait(Until.gone(By.desc("阅读设置")), timeout))
            chrome(reader) { description("返回书架").click() }
            description("继续阅读：" + f.name).click()
            description("查看未署名的批注").click(); shown("Please review")
        }
    }

    @Test fun togglingAndTimingOutToolsDoesNotResizePaper() = Fixture().use { f ->
        f.launch().use { reader ->
            fun location() = await("Expected rendered PDF") {
                var result: List<Int>? = null
                reader.onActivity { a ->
                    val v = pdfView(a.window.decorView) ?: return@onActivity
                    if (v.onFirstPaint != null) return@onActivity
                    val p = v.pageToScreen(1,.5f,.5f) ?: return@onActivity
                    val xy = IntArray(2); v.getLocationOnScreen(xy)
                    result = listOf(v.width, v.height, xy[0] + p.x.roundToInt(), xy[1] + p.y.roundToInt())
                }
                result
            }
            val before = location()
            chrome(reader)
            assertEquals(before, location())
            assertTrue(device.wait(Until.gone(By.desc("阅读设置")), 5000))
            assertEquals(before, location())
        }
    }

    @Test fun backWithUnfinishedNotePreservesTextUntilDecision() = Fixture().use { f ->
        f.launch().use { reader ->
            touch(reader,f.rects.first(),true); pdfAction("写 PDF 批注")
            val note = "unfinished note"
            val field = By.clazz("android.widget.EditText")
            val editor = await("New-comment editor was not ready") { device.findObjects(field).lastOrNull() }
            editor.text = note
            // The IME may consume the first Back; only send another if the editor still exists.
            fun backFromEditor() {
                device.pressBack(); device.waitForIdle()
                if (!device.hasObject(By.text("继续阅读")) && device.hasObject(field)) device.pressBack()
            }
            backFromEditor(); click("继续阅读")
            assertTrue("Leave prompt did not close", device.wait(Until.gone(By.text("继续阅读")), timeout))
            val restored = requireNotNull(device.wait(Until.findObject(By.clazz("android.widget.EditText").text(note)), timeout)) { "Draft text was not restored" }
            assertEquals(note,restored.text)
            assertTrue(db(f.id).isEmpty())
            backFromEditor(); click("保存并离开")
            val saved = rows(f.id,"Save on exit lost unfinished note") { it.size == 1 && it.single().body == note }.single()
            assertTrue("First paint did not persist recency", library.reopen(f.id).opened > 0)
            description("添加资料")
            description("继续阅读：").click(); description("查看${saved.author ?: "未署名"}的批注").click()
            shown(note); click("关闭")
            chrome(reader) { description("返回书架").click() }
            description("继续阅读："); Unit
            assertEquals(listOf(saved),db(f.id))
        }
    }
}
