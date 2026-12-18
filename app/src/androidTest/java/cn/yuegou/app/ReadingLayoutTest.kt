package cn.yuegou.app

import android.os.Build
import androidx.core.content.FileProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.*
import cn.yuegou.storage.Library
import cn.yuegou.storage.PersonalNote
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.UUID

/** Opt-in screenshots: synthetic content on an isolated emulator only. */
class ReadingLayoutTest {
    @Test fun shelfNotesAndReadingToolsFit() {
        val mode = InstrumentationRegistry.getArguments().getString("layoutSample")
        org.junit.Assume.assumeNotNull(mode)
        require(Build.HARDWARE in setOf("ranchu", "goldfish"))
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        val device = UiDevice.getInstance(inst)
        val library = Library(ctx)
        require(library.list().isEmpty())
        val dir = File(ctx.cacheDir,"finished-outputs").apply { mkdirs() }
        val ids = mutableListOf<String>()
        fun node(by: BySelector) = requireNotNull(device.wait(Until.findObject(by),12000)) { by.toString() }
        fun shot(name: String) {
            device.waitForIdle(600)
            android.os.SystemClock.sleep(300)
            assertTrue(device.takeScreenshot(File(ctx.cacheDir,"$name-$mode.png")))
        }
        try {
            for (title in listOf("图索引的构建与优化","Kotlin 协程实践","实验记录 12.08","计算机网络","深度学习","向量检索系统设计")) {
                val source = File(dir,UUID.randomUUID().toString() + (if (title.startsWith("实验")) ".txt" else ".md"))
                source.writeText("# $title\n\n近似最近邻检索\n\n" + (1..45).joinToString("\n\n") {
                    "第 ${it} 组实验对比了相同召回率下的查询延迟。索引构建阶段增加候选数量，可以改善搜索质量，但也会提高内存开销。"
                } + "\n" + source.name)
                val book = try {
                    val uri = FileProvider.getUriForFile(ctx, ctx.packageName+".fixtures",source,source.name)
                    runBlocking { library.collect(uri, title = title) }
                } finally { source.delete() }
                ids.add(book.id)
                if (ids.size >= 4) {
                    library.markOpened(book)
                    library.progress(book, if (ids.size==6) 1 else ids.size*5)
                    library.saveNote(PersonalNote(book.id,3,0,quote="近似最近邻检索",body="对比不同索引的延迟与内存占用。"))
                }
            }
            ActivityScenario.launch(MainActivity::class.java).use {
                val first = By.descStartsWith("继续阅读：")
                node(first)
                shot("shelf")
                node(By.text("笔记")).click()
                node(By.text("3 条记录"))
                shot("notes")
                node(By.text("按资料")).click()
                node(By.text("向量检索系统设计"))
                node(By.text("按时间")).click()
                node(By.text("书架")).click()
                node(first).click()
                node(By.textContains("第 1 组实验"))
                shot("document")
                device.click(device.displayWidth / 2,device.displayHeight / 2)
                node(By.desc("搜索"))
                shot("tools")
                val buttons = listOf("目录","书签","笔记","设置").map { label -> node(By.text(label)).visibleBounds }
                assertTrue(buttons.all { !it.isEmpty } && buttons.zipWithNext().all { (a,b) -> a.right <= b.left })
            }
        } finally { ids.forEach { library.remove(it) } }
    }
}
