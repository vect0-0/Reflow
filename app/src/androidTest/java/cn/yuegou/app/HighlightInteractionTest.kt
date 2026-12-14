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
class HighlightInteractionTest {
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
        "Missing action: $label"
    }.click()

    private fun description(prefix: String) = requireNotNull(device.wait(Until.findObject(By.descStartsWith(prefix)), timeout)) {
        "Missing action description: $prefix; UI=" + device.findObjects(By.pkg(app.packageName)).mapNotNull { it.text ?: it.contentDescription }.take(25)
    }

    private fun pdfView(view: View): PdfView? {
        if (view is PdfView) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) pdfView(view.getChildAt(i))?.let { return it }
        return null
    }

    // The page transform is used only to locate fixture glyphs. Every mutation goes through
    // a physical pointer gesture or an accessibility click, never a Reader callback or store API.
    private fun touch(activity: ActivityScenario<MainActivity>, r: ContentRect, hold: Boolean = false) {
        device.waitForIdle()
        val pt = await("First-page glyph not visible: $r") {
            var result: Point? = null
            activity.onActivity { a ->
                val v = pdfView(a.window.decorView) ?: return@onActivity
                val p = v.pageToScreen(1,(r.left+r.right)/2,(r.top+r.bottom)/2) ?: return@onActivity
                if (p.x !in 0f..v.width.toFloat() || p.y !in 0f..v.height.toFloat()) return@onActivity
                val xy = IntArray(2); v.getLocationOnScreen(xy)
                result = Point(xy[0]+p.x.roundToInt(), xy[1]+p.y.roundToInt())
            }
            result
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

    private fun shown(label: String) = assertTrue("Missing: $label", device.wait(Until.hasObject(By.text(label)), timeout))

    private fun db(id: String) = runBlocking { store.page(id, 1) }

    private fun stageColor(reader: ActivityScenario<MainActivity>, r: ContentRect, color: String) {
        touch(reader,r,true)
        click("PDF 高亮")
        touch(reader,r)
        description("更改标记颜色").click()
        description("$color，").click()
        assertTrue(device.wait(Until.gone(By.descStartsWith("$color，")), timeout))
    }

    // Toggle chrome on blank paper, never on one of the selected glyphs.
    private val blank = ContentRect(.50f,.10f,.50f,.10f)
    private fun chrome(reader: ActivityScenario<MainActivity>) {
        device.waitForIdle()
        if (!device.hasObject(By.text("适合宽度"))) touch(reader,blank)
        shown("适合宽度")
    }

    @Test fun explicitlySaveThenReselectOnlyAAndVerifyBAfterReopen() = Fixture().use { f ->
        val (a,b) = f.rects
        val untouched = f.launch().use { reader ->
            stageColor(reader,a,"草绿")
            stageColor(reader,b,"天蓝")
            assertEquals(emptyList<TextAnnotation>(), db(f.id))
            chrome(reader); click("保存副本")
            val both = rows(f.id,"Expected both independent highlights after save") { it.size == 2 }
            val target = both.single { it.quote.contains("按") }; assertEquals(0x668BC34A,target.color)
            val other = both.single { it.quote.contains("跨") }; assertEquals(0x6642A5F5,other.color)
            touch(reader,a); description("更改标记颜色").click(); description("粉红，").click()
            chrome(reader); assertEquals(both, db(f.id)); click("保存副本")
            val recolored = rows(f.id,"Expected only A recolored") { changes -> changes.any { it.id == target.id && it.color == 0x66F06292 } }
            val pink = recolored.single { it.id == target.id }
            assertEquals(target.copy(color=0x66F06292, updatedAt=pink.updatedAt), pink)
            assertEquals(other,recolored.single { it.id == other.id })
            // Long-press again rather than tap: this must identify the existing A, not add a new A.
            touch(reader,a,true); click("取消 PDF 高亮")
            assertEquals(recolored, db(f.id))
            device.pressBack(); click("继续阅读")
            assertTrue("Leave prompt did not close", device.wait(Until.gone(By.text("保存并离开")), timeout))
            device.waitForIdle()
            assertEquals(recolored, db(f.id))
            device.pressBack(); click("保存并离开")
            rows(f.id,"Save on exit must remove A and preserve B") { it == listOf(other) }
            description("继续阅读："); Unit
            other
        }
        ActivityScenario.launch(MainActivity::class.java).use { reopened ->
            description("继续阅读：").click()
            touch(reopened,a); shown("适合宽度")
            touch(reopened,b); description("更改标记颜色").click(); description("天蓝，当前颜色")
            assertEquals(listOf(untouched),db(f.id))
        }
    }

    @Test fun incomingDocumentCanBeDeclinedThenAcceptedWithoutLeakingEdits() = Fixture().use { first ->
        Fixture().use { second -> first.launch().use { reader ->
            stageColor(reader,first.rects.first(),"草绿")
            reader.onActivity { it.startActivity(second.intent()) }
            click("继续阅读")
            chrome(reader); shown(first.name)
            assertFalse(library.list().any { it.name == second.name })
            reader.onActivity { it.startActivity(second.intent()) }
            click("放弃修改")
            val secondId = second.id
            chrome(reader); shown(second.name)
            stageColor(reader,second.rects.last(),"天蓝")
            chrome(reader); click("保存副本")
            rows(secondId,"Second document did not save its own mark") { it.size == 1 && it.single().quote.contains("跨") }
            assertTrue("Discarded first-document draft leaked",db(first.id).isEmpty())
        } }
    }

    @Test fun bubbleReplySurvivesRemovingOnlyTheHighlight() = Fixture().use { f ->
        val pref=app.getSharedPreferences("reader_ink",Context.MODE_PRIVATE)
        val original=pref.getString("author",null)
        try { f.launch().use { reader ->
            val r=f.rects.first();touch(reader,r,true);click("PDF 高亮");touch(reader,r,true);click("写 PDF 批注")
            val fields=By.clazz("android.widget.EditText")
            await("Need author and comment inputs") { device.findObjects(fields).takeIf { it.size==2 } }.also { it.first().text="Lin";it.last().text="Please review" }
            click("完成"); description("查看Lin的批注").click();shown("Please review")
            click("写回复")
            // The saved byline is collapsed during ordinary replies.
            assertEquals(1, device.findObjects(fields).size)
            click("更改署名")
            await("Need reply input") { device.findObjects(fields).takeIf { it.size==2 } }.also { it.first().text="Chen"; it.last().text="Confirmed" }
            click("回复");shown("Confirmed");click("关闭")
            touch(reader,r,true);click("取消 PDF 高亮");chrome(reader);click("保存副本")
            rows(f.id,"Discussion/reply were lost or highlight survived") { all -> all.size==2 && all.any { it.kind=="discussion" && it.author=="Lin" } && all.any { it.kind=="reply" && it.author=="Chen" && it.body=="Confirmed" } }
            click("返回书架");description("继续阅读：").click();description("查看Lin的批注，1条回复").click(); shown("Please review");shown("Confirmed");shown("Chen")
        } } finally {pref.edit().putString("author",original).commit()}
    }

    @Test fun backWithUnfinishedNotePreservesTextUntilDecision() = Fixture().use { f ->
        f.launch().use { reader ->
            touch(reader,f.rects.first(),true); click("写 PDF 批注")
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
            description("继续阅读：").click(); description("查看${saved.author ?: "未署名"}的批注").click(); description("批注操作").click(); click("编辑")
            shown("编辑批注")
            requireNotNull(device.wait(Until.findObject(By.clazz("android.widget.EditText").text(note)), timeout)).text = "discard this revision"
            click("取消"); click("放弃输入"); shown(note); click("关闭"); chrome(reader); click("返回书架"); description("继续阅读："); Unit
            assertEquals(listOf(saved),db(f.id))
        }
    }
}
