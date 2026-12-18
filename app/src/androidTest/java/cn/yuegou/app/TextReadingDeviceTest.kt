package cn.yuegou.app

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.core.content.FileProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import cn.yuegou.storage.BookFormat
import cn.yuegou.storage.Library
import cn.yuegou.storage.PersonalNote
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class TextReadingDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app: Context = instrumentation.targetContext
    private val device = UiDevice.getInstance(instrumentation)
    private val library = Library(app)
    private val timeout = 12_000L
    private var screen: ReadingText? = null

    @After fun resetTextObserver() {
        instrumentation.runOnMainSync { TextFrameProbe.observer = null }
    }

    private fun awaitReader(predicate: (ReadingText) -> Boolean) {
        await {
            var matched = false
            instrumentation.runOnMainSync { matched = screen?.let(predicate) == true }
            matched
        }
    }

    private fun node(label: String) = requireNotNull(device.wait(Until.findObject(By.text(label)),timeout)) {
        "Missing action: $label"
    }

    private fun tool(label: String) = requireNotNull(device.wait(Until.findObject(By.desc(label)),timeout)) {
        "Missing tool: $label"
    }

    private fun searchFor(term: String) {
        requireNotNull(device.wait(Until.findObject(By.clazz("android.widget.EditText")), timeout)).text = term
    }

    private fun await(predicate: () -> Boolean) {
        val until = SystemClock.elapsedRealtime() + timeout
        while (!predicate() && SystemClock.elapsedRealtime() < until) SystemClock.sleep(80)
        assertTrue(predicate())
    }

    private inner class Source(ext: String, encoding: String) : java.io.Closeable {
        val token = UUID.randomUUID().toString()
        val file = File(File(app.cacheDir,"finished-outputs").apply { mkdirs() },"probe-$token.$ext")
        val bytes = (1..120).joinToString("\r\n") { i ->
            when (i) {
                1 -> "# 本地研究"
                7 -> "甲乙甲乙"
                8 -> "第二处对比"
                9 -> "[说明](https://example.org/help)"
                42 -> "续读位置"
                120 -> token
                else -> "Paragraph $i"
            }
        }.toByteArray(charset(encoding))
        init { file.writeBytes(bytes) }
        val uri = FileProvider.getUriForFile(app,app.packageName+".fixtures",file,file.name)

        override fun close() {
            library.list().singleOrNull { it.name == file.name }?.let { library.remove(it.id) }
            file.delete()
        }
    }

    @Test fun gb18030TextOpensReadOnlyAndKeepsItsSourceAfterRecreation() = Source("txt","GB18030").use { source ->
        val view = Intent(Intent.ACTION_VIEW).setClass(app, MainActivity::class.java)
            .setDataAndType(source.uri,"text/plain")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        ActivityScenario.launch<MainActivity>(view).use { scenario ->
            node("# 本地研究")
            scenario.recreate()
            node("# 本地研究")
            val first = node("Paragraph 5").visibleBounds
            node("Paragraph 5").click()
            node("第 1 段")
            assertEquals(first, node("Paragraph 5").visibleBounds)
            assertTrue(device.wait(Until.gone(By.desc("返回书架")), 4500))
            assertEquals(first, node("Paragraph 5").visibleBounds)
            node("Paragraph 5").click()
            tool("返回书架").click()
            await { library.list().any { it.name == source.file.name && it.opened > 0 } }
            val book = library.list().single { it.name == source.file.name }
            assertEquals("GB18030",book.encoding)
            assertEquals(BookFormat.TXT,book.format)
            assertArrayEquals(source.bytes,source.file.readBytes())
            assertArrayEquals(source.bytes,library.file(book.id).readBytes())
        }
    }

    @Test fun changingTheQueryRestoresTheOriginalParagraphAndDropsTheOldHit() =
        Source("md", "UTF-8").use { source ->
            val a = runBlocking { library.collect(source.uri) }
            library.markOpened(a.id)
            library.progress(a.id, 42)
            instrumentation.runOnMainSync { TextFrameProbe.observer = { s, _, _, _ -> screen = s } }
            ActivityScenario.launch(MainActivity::class.java).use {
                requireNotNull(device.wait(Until.findObject(By.descStartsWith("继续阅读：")), timeout)).click()
                var height = 0
                awaitReader {
                    height = it.list.layoutInfo.viewportSize.height
                    it.pending == null && it.position().page == 42 && height > 0
                }
                node("Paragraph 46").click()
                tool("搜索").click()
                searchFor("甲乙")
                tool("第 7 段，第 2 处")
                assertFalse(device.hasObject(By.text("从这里继续读")))
                awaitReader {
                    it.position().page == 42 && it.target == null && it.list.layoutInfo.viewportSize.height == height
                }
                tool("第 7 段，第 2 处").click()
                node("甲乙甲乙")
                node("2/2")
                awaitReader { it.canResume && it.target?.page == 7 && it.target?.start == 2 }
                node("上一处").click()
                node("1/2")
                node("下一处").click()
                node("2/2")
                node("修改搜索").click()
                searchFor("不存在的词")
                node("无匹配")
                awaitReader {
                    it.pending == null && it.position().page == 42 && it.target == null &&
                        it.list.layoutInfo.viewportSize.height == height
                }
                assertFalse(device.hasObject(By.text("从这里继续读")))
                assertFalse(device.hasObject(By.text("下一处")))
                tool("清除搜索").click()
                node("关闭").click()
                node("续读位置")
                assertEquals(42, library.reopen(a.id).page)
            }
        }

    @Test fun crossBookRecallKeepsParagraphAndRecencyUntilExplicitResume() =
        Source("md","UTF-8").use { source -> Source("txt","UTF-8").use { other ->
            val a = runBlocking { library.collect(source.uri) }
            val b = runBlocking { library.collect(other.uri) }
            library.markOpened(a.id)
            library.progress(a.id,42)
            library.markOpened(b.id)
            val before = library.reopen(a.id)
            val note = library.saveNote(PersonalNote(a.id,7,0,"对比延迟","甲乙",2,4))
            ActivityScenario.launch(MainActivity::class.java).use {
                node("笔记").click()
                node(note.body)
                node("查看原文").click()
                node("临时查阅 · 续读仍在第 42 段")
                node("第 7 段")
                node("Paragraph 11").click()
                tool("搜索").click()
                searchFor("续读位置")
                tool("第 42 段，第 1 处").click()
                node("续读位置")
                node("1/1")
                device.pressBack()
                node("甲乙甲乙")
                node("临时查阅 · 续读仍在第 42 段")
                node("返回").click()
                node(note.body)
                assertEquals(before, library.reopen(a.id))
                assertEquals(b.id, library.list().first().id)
                node("查看原文").click()
                node("第 7 段")
                node("从这里继续读").click()
                await { library.list().first().let { book -> book.id == a.id && book.page == 7 } }
                assertEquals(note,library.notes(a.id).single())
                assertArrayEquals(source.bytes,library.file(a.id).readBytes())
            }
        } }
}
