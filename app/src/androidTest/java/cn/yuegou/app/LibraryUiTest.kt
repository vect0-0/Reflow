package cn.yuegou.app

import android.content.Intent
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.*
import cn.yuegou.storage.*
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import org.junit.Test
import org.junit.Assert.*

class LibraryUiTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx = inst.targetContext
    private val device = UiDevice.getInstance(inst)
    private fun node(by: BySelector) = requireNotNull(device.wait(Until.findObject(by),12000)) { by.toString() }

    @Test fun nameUsesVisibleGraphemeClusters() {
        assertFalse(validTitle("  "))
        assertFalse(validTitle("\u200b"))
        assertTrue(validTitle(" 字 "))
        assertTrue(validTitle("e\u0301".repeat(12)))
        assertFalse(validTitle("e\u0301".repeat(13)))
    }

    @Test fun previewDoesNotOverwriteAppearanceOrProgress() {
        val before = runBlocking { ctx.settings.data.first().libraryStyle() }
        val books = Library(ctx).list()
        ActivityScenario.launch(MainActivity::class.java).use {
            node(By.desc("装扮文库")).click()
            for (skin in Skin.entries) node(By.text(skin.title)).click()
            node(By.desc("取消试用")).click()
            node(By.desc("装扮文库"))
        }
        assertEquals(before,runBlocking { ctx.settings.data.first().libraryStyle() })
        assertEquals(books,Library(ctx).list())
    }

    @Test fun incomingLinkRequiresConfirmationAndIsNotRecent() {
        val url = "https://example.org/test/" + java.util.UUID.randomUUID()
        val intent = Intent(ctx,MainActivity::class.java).setAction(Intent.ACTION_SEND)
            .setType("text/plain").putExtra(Intent.EXTRA_TEXT,"资料 "+url)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val library = Library(ctx)
        try {
            ActivityScenario.launch<MainActivity>(intent).use {
                node(By.textContains("仅链接"))
                assertNull(library.list().find { b -> b.url==url })
                node(By.desc("确认收集")).click()
                node(By.text("已存入书架"))
                val b = library.list().single { b -> b.url==url }
                assertEquals(0L,b.lastOpened)
                assertEquals(BookFormat.LINK,b.format)
                assertTrue(b.topicIds.isEmpty())
            }
        } finally { library.list().find { it.url==url }?.let { library.remove(it.id) } }
    }
}
