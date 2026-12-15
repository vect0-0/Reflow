package cn.yuegou.app

import android.content.Intent
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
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
    private fun savedStyle() = runBlocking { ctx.settings.data.first().libraryStyle() }

    private fun openDecor(expected: LibraryStyle) {
        node(By.text(expected.name))
        node(By.desc("装扮文库")).click()
        node(By.clazz("android.widget.EditText").text(expected.name))
        device.waitForIdle()
        checkSkin(expected.skin)
    }

    private fun checkSkin(skin: Skin) {
        node(By.pkg(ctx.packageName).hasChild(By.text(skin.title))
            .hasChild(By.clazz("android.widget.RadioButton").checked(true)))
    }

    private fun checkShelf(expected: LibraryStyle) {
        assertTrue(device.wait(Until.gone(By.desc("取消试用")), 5000))
        node(By.desc("装扮文库"))
        node(By.text(expected.name))
        assertEquals(expected, savedStyle())
    }

    @Test fun nameUsesVisibleGraphemeClusters() {
        assertFalse(validTitle("  "))
        assertFalse(validTitle("\u200b"))
        assertTrue(validTitle(" 字 "))
        assertTrue(validTitle("e\u0301".repeat(12)))
        assertFalse(validTitle("e\u0301".repeat(13)))
    }

    @Test fun previewDoesNotOverwriteAppearanceOrProgress() {
        val before = savedStyle()
        val books = Library(ctx).list()
        ActivityScenario.launch(MainActivity::class.java).use {
            for (skin in Skin.entries) {
                for (useBack in listOf(false, true)) {
                    openDecor(before)
                    node(By.text(skin.title)).click()
                    checkSkin(skin)
                    node(By.clazz("android.widget.EditText")).text = "试用" + skin.title
                    node(By.clazz("android.widget.EditText").text("试用" + skin.title))
                    device.waitForIdle()
                    assertEquals(before, savedStyle())
                    if (useBack) {
                        device.pressBack()
                        // The IME may consume the first Back without dismissing the sheet.
                        if (!device.wait(Until.gone(By.desc("取消试用")), 1500)) device.pressBack()
                    } else node(By.desc("取消试用")).click()
                    checkShelf(before)
                }
            }
        }
        assertEquals(books,Library(ctx).list())
    }

    @Test fun applyEachSkinAndTrimmedTitleSurvivesActivityRecreation() {
        val before = runBlocking { ctx.settings.data.first() }
        val books = Library(ctx).list()
        val keys = listOf("librarySkin", "libraryTitle").map { stringPreferencesKey(it) }
        fun title(value: String, valid: Boolean) {
            node(By.clazz("android.widget.EditText")).text = value
            device.waitForIdle()
            node(By.pkg(ctx.packageName).enabled(valid).hasChild(By.text("应用")))
        }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { activity ->
                var expected = before.libraryStyle()
                for (skin in listOf(Skin.STARS, Skin.CITY, Skin.PINE)) {
                    openDecor(expected)
                    node(By.text(skin.title)).click()
                    checkSkin(skin)
                    val name = skin.title + "文".repeat(10)
                    title("", false)
                    title("书", true)
                    title(name + "库", false)
                    title("  $name  ", true)
                    assertEquals(expected, savedStyle())
                    node(By.text("应用")).click()
                    expected = LibraryStyle(name, skin)
                    checkShelf(expected)
                    activity.recreate()
                    checkShelf(expected)
                    openDecor(expected)
                    node(By.desc("取消试用")).click()
                    checkShelf(expected)
                }
            }
            assertEquals(books, Library(ctx).list())
            assertEquals(before.asMap() - keys, runBlocking { ctx.settings.data.first().asMap() } - keys)
        } finally {
            runBlocking {
                ctx.settings.edit { prefs ->
                    for (key in keys) {
                        val original = before[key]
                        if (original == null) prefs.remove(key) else prefs[key] = original
                    }
                }
            }
        }
    }

    @Test fun inlineSearchKeepsBannerAndFavoriteFilter() {
        val library = Library(ctx)
        val item = library.addLink("https://example.org/" + java.util.UUID.randomUUID(),"SearchTarget")
        try {
            library.setFavorite(item.id,true)
            ActivityScenario.launch(MainActivity::class.java).use {
                node(By.text("收藏")).click()
                val banner = node(By.desc("装扮文库")).visibleBounds
                node(By.desc("搜索")).click()
                node(By.clazz("android.widget.EditText")).text = "SearchTarget"
                node(By.desc("更多操作：SearchTarget"))
                assertEquals(banner,node(By.desc("装扮文库")).visibleBounds)
                assertFalse(device.hasObject(By.desc("返回")))
                node(By.desc("清除搜索")).click()
                node(By.desc("搜索")).click()
                assertTrue(device.wait(Until.gone(By.clazz("android.widget.EditText")),4000))
                node(By.desc("更多操作：SearchTarget"))
                assertTrue(item.id in library.favoriteIds())
            }
        } finally { library.remove(item.id) }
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
                device.waitForIdle()
                val button = device.wait(Until.findObject(By.text("保存链接")),12000)
                if (button == null) {
                    device.takeScreenshot(java.io.File(ctx.cacheDir,"link-failure.png"))
                    fail("Save link unavailable: package="+device.currentPackageName+
                        ", confirmation="+device.hasObject(By.desc("确认收集")))
                }
                requireNotNull(button).click()
                node(By.text("已存入书架"))
                val b = library.list().single { b -> b.url==url }
                assertEquals(0L,b.lastOpened)
                assertEquals(BookFormat.LINK,b.format)
                assertTrue(b.topicIds.isEmpty())
            }
        } finally { library.list().find { it.url==url }?.let { library.remove(it.id) } }
    }
}
