package cn.yuegou.app

import android.net.Uri
import android.os.SystemClock
import androidx.activity.compose.setContent
import cn.yuegou.storage.*
import cn.yuegou.engine.*
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.*
import java.io.File
import java.util.regex.Pattern
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Opt-in with tools/pdf-stage-roundtrip.py. Exercise the workspace, then real SAF and Sharesheet UI. */
@RunWith(AndroidJUnit4::class)
class StageRegistrationUi {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val device = UiDevice.getInstance(inst)
    private val ctx = inst.targetContext
    private fun find(sel: BySelector, ms: Long = 12000): UiObject2 = device.wait(Until.findObject(sel),ms) ?: run {
        shot("failure"); device.dumpWindowHierarchy(File(ctx.cacheDir,"stage-ui.xml"))
        error("Missing $sel; UI=" + device.findObjects(By.pkg(Pattern.compile(".+"))).mapNotNull { it.text ?: it.contentDescription }.take(70))
    }
    private fun text(value:String) = find(By.text(value))
    private fun tap(sel: BySelector) {
        for (attempt in 0..2) {
            try { find(sel).click(); return } catch (stale: StaleObjectException) { if (attempt == 2) throw stale }
        }
    }
    private fun click(value:String) = tap(By.text(value))
    private fun choose(vararg values:String) = tap(By.text(Pattern.compile(values.joinToString("|"){Pattern.quote(it)},Pattern.CASE_INSENSITIVE)))
    private fun shot(name:String) { device.takeScreenshot(File(ctx.cacheDir,"stage-$name.png")) }
    private fun entry(name: String): UiObject2? = device.findObject(By.text(name)) ?: device.findObject(By.descStartsWith("$name,")) ?: device.findObject(By.desc(name))
    private fun openEntry(name: String) {
        val until = SystemClock.elapsedRealtime() + 12000
        do { try { entry(name)?.let { it.click(); return } } catch (_: StaleObjectException) { }
            SystemClock.sleep(200)
        } while (SystemClock.elapsedRealtime() < until)
        error("DocumentsUI did not list $name")
    }
    @Test fun editExportAndShare() {
        val options = InstrumentationRegistry.getArguments()
        if (options.getString("stageHandset") == "checkMarkdown")
            return HandsetTextCheck().prepareMarkdown(options.getString("expectedPosition"))
        if (options.getString("stageHandset") == "fullText") return HandsetTextCheck().fullText()
        if (options.getString("stageHandset") == "protected") return HandsetProtectedCheck().run()
        if (options.getString("stageHandset") == "delivery") return HandsetDeliveryCheck().run()
        if (options.getString("stageHandset") == "paper") return HandsetProbe(inst,options).measure()
        val arg=InstrumentationRegistry.getArguments().getString("stageFixture")
        assumeTrue("Requires dedicated fixture and receiver", arg!=null && arg.matches(Regex("stage-[a-zA-Z0-9_-]+")))
        val base=arg!!;val source=File(ctx.cacheDir,"finished-outputs/$base.pdf");check(source.isFile)
        // Remove only this synthetic fixture's content-addressed book from an earlier replay.
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(source.readBytes()).joinToString("") { "%02x".format(it) }
        cn.yuegou.storage.Library(ctx).apply { list().firstOrNull { it.id == digest && it.name.matches(Regex("stage-[a-zA-Z0-9_-]+\\.pdf")) }?.let { remove(it.id) } }
        val library = Library(ctx)
        val book = runBlocking {
            val imported = library.importPdf(Uri.fromFile(source))
            assertEquals(digest, imported.id)
            val marks = ReadingMarks(ctx)
            marks.setBookmark(imported.id, 1, true)
            library.saveNote(PersonalNote(imported.id, 1, 0, "PRIVATE-V21-NOTE"))
            val position = PdfPosition(1, 2.5f, .72f, .6f, .04f, .08f, .94f, .96f, "free")
            library.progress(imported, position)
            PdfWorkspace.open(ctx, imported).use { workspace ->
                workspace.loaded(PdfAnnotations.read(ctx, source))
                PdfContentSession(ctx, source).use { session ->
                    val page = session.page(1)
                    val term = page.search("付款期限 30 天").single()
                    val second = page.search("275 元").also { assertEquals(2, it.size) }[1]
                    workspace.annotate(requireNotNull(page.select(term.start, term.end)), "建议改为 15 天")
                    workspace.annotate(requireNotNull(page.select(second.start, second.end)), "请核对这一项")
                }
                val prepared = workspace.materialize()
                val preview = workspace.newPaper()
                PdfWorkshop.assemble(ctx, listOf(Sheet(prepared, 2), Sheet(prepared, 1)), preview)
                workspace.stage(preview, listOf(2, 1))
                assertEquals(0L, library.reopen(imported.id).revision)
                assertEquals(listOf(1), marks.bookmarks(imported.id))
                workspace.save()
            }
            val saved = library.reopen(imported.id)
            assertEquals(1L, saved.revision)
            assertEquals(position.copy(page = 2), library.pdfPosition(saved))
            assertEquals(listOf(2), marks.bookmarks(saved.id))
            assertEquals(2, library.notes(saved.id).single { it.body == "PRIVATE-V21-NOTE" }.page)
            assertArrayEquals(source.readBytes(), library.file(saved.id).readBytes())
            saved
        }
        val edited = WorkingPdfStore(ctx).current(book).file
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent { FileTools(library, book, {}, edited, preferSaved = true) }
            }
            click("导出已保存编辑副本")
            val pkg=find(By.pkg(Pattern.compile(".*\\.documentsui")).depth(0)).applicationPackage
            if (entry(base) == null) {
                if (entry("Download") != null) openEntry("Download") else {
                    find(By.clazz("android.widget.ImageButton").hasAncestor(By.res(pkg,"toolbar"))).click();choose("Downloads","下载")
                }
            }
            openEntry(base); choose("Select","Use this folder","选择","使用此文件夹")
            val grant = By.text(Pattern.compile("Allow|允许", Pattern.CASE_INSENSITIVE))
            val done = By.textStartsWith("已导出已保存编辑副本")
            val deadline = SystemClock.elapsedRealtime() + 12000
            while (!device.hasObject(done) && SystemClock.elapsedRealtime() < deadline) {
                if (device.hasObject(grant)) {
                    // Android's SAF confirmation must identify this run's unique test directory.
                    find(By.textContains(base).pkg(Pattern.compile(".*\\.documentsui")), 3000)
                    tap(grant)
                    break
                }
                SystemClock.sleep(150)
            }
            find(By.textStartsWith("已导出已保存编辑副本"));click("原件");click("分享原件")
            if (!device.wait(Until.hasObject(By.text("Stage PDF QA")), 3000)) {
                val x = device.displayWidth / 2
                device.swipe(x, device.displayHeight * 8 / 10, x, device.displayHeight / 10, 28)
            }
            click("Stage PDF QA")
            device.waitForIdle();if(device.hasObject(By.text(Pattern.compile("Just once|仅此一次",Pattern.CASE_INSENSITIVE)))) choose("Just once","仅此一次")
            // Keep the task and its temporary grant alive until the external receiver has closed its stream.
            find(By.text("分享原件").pkg(ctx.packageName))
        }
    }
}
