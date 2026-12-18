package cn.yuegou.app

import android.content.Intent
import androidx.core.content.FileProvider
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
                node(By.clazz("android.widget.EditText")).text = "notfound-" + java.util.UUID.randomUUID()
                node(By.text("清除搜索"))
                assertFalse(device.hasObject(By.textContains("添加资料")))
                node(By.desc("清除搜索")).click()
                node(By.desc("搜索")).click()
                assertTrue(device.wait(Until.gone(By.clazz("android.widget.EditText")),4000))
                node(By.desc("更多操作：SearchTarget"))
                assertTrue(item.id in library.favoriteIds())
            }
        } finally { library.remove(item.id) }
    }

    @Test fun progressAndCoverBothResumeAndLongPressKeepsTheMenu() {
        val library = Library(ctx)
        val token = java.util.UUID.randomUUID().toString()
        val folder = java.io.File(ctx.cacheDir, "finished-outputs").apply { mkdirs() }
        val source = java.io.File(folder, "$token.txt").apply { writeText("原文位置\n$token") }
        val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".fixtures", source, source.name)
        val book = runBlocking { library.collect(uri) }
        try {
            library.markOpened(book.id)
            ActivityScenario.launch(MainActivity::class.java).use {
                val cover = By.desc("继续阅读：" + book.name)
                node(cover).longClick()
                node(By.text("资料操作"))
                device.pressBack()
                assertTrue(device.wait(Until.gone(By.text("资料操作")),4000))
                node(By.text("第 1 段")).click()
                node(By.text("原文位置"))
                device.pressBack()
                node(cover).click()
                node(By.text("原文位置"))
            }
        } finally {
            library.remove(book.id)
            source.delete()
        }
    }

    @Test fun switchingFromTopicBooksToNotesExitsMultiSelect() {
        val library = Library(ctx)
        val topic = library.addTopic("课题" + java.util.UUID.randomUUID().toString().take(4))
        val link = library.addLink("https://example.org/" + java.util.UUID.randomUUID(), "课题资料", setOf(topic.id))
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                node(By.text("分类")).click()
                node(By.desc("添加分类或资料"))
                node(By.desc("搜索")).click()
                node(By.clazz("android.widget.EditText")).text = topic.name
                node(By.desc("打开分类：" + topic.name)).click()
                node(By.text(topic.name))
                node(By.text(link.name)).longClick()
                node(By.text("移出本分类"))
                node(By.desc("分类笔记")).click()
                node(By.text("导出笔记"))
                assertFalse(device.hasObject(By.text("移出本分类")))
                node(By.desc("分类资料")).click()
                node(By.text(link.name))
                assertFalse(device.hasObject(By.text("加入分类")))
            }
        } finally {
            library.remove(link.id)
            library.deleteTopic(topic.id)
        }
    }

    @Test fun noteFiltersApplyTogetherAndPreviewUsesVisibleRange() {
        val library = Library(ctx)
        val token = java.util.UUID.randomUUID().toString()
        val folder = java.io.File(ctx.cacheDir, "finished-outputs").apply { mkdirs() }
        val source = java.io.File(folder, "$token.txt").apply { writeText("原句\n$token") }
        val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".fixtures", source, source.name)
        val book = runBlocking { library.collect(uri, title = "笔记范围") }
        try {
            library.saveNote(PersonalNote(book.id,1,0,quote = "原句",start = 0,end = 2,highlight = true))
            library.saveNote(PersonalNote(book.id,1,0,body = "排除在外"))
            ActivityScenario.launch(MainActivity::class.java).use { activity ->
                node(By.text("笔记")).click()
                node(By.text("笔记 · 2"))
                node(By.text("筛选笔记")).click()
                node(By.text("仅高亮")).click()
                node(By.text("资料 · 笔记范围")).click()
                node(By.text("应用")).click()
                node(By.text("笔记 · 1"))
                assertFalse(device.hasObject(By.text("排除在外")))
                assertFalse(device.hasObject(By.desc("导出笔记")))
                node(By.text("导出笔记")).click()
                node(By.text("范围：资料 · 笔记范围 / 仅高亮"))
                node(By.text("去重后 1 条 · Markdown 明文"))
                activity.recreate()
                node(By.text("范围：资料 · 笔记范围 / 仅高亮"))
                node(By.desc("关闭导出")).click()
                node(By.desc("清除仅高亮")).click()
                node(By.text("笔记 · 2"))
                node(By.text("导出笔记")).click()
                node(By.text("范围：资料 · 笔记范围"))
                node(By.text("去重后 2 条 · Markdown 明文"))
            }
        } finally {
            library.remove(book.id)
            source.delete()
        }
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
                node(By.text("添加网址"))
                node(By.text("下载离线副本")).click()
                val action = node(By.text("保存离线")).visibleCenter
                assertTrue(node(By.desc("确认收集")).visibleBounds.contains(action.x, action.y))
                assertFalse(device.hasObject(By.text("保存链接")))
                assertNull(library.list().find { b -> b.url==url })
                node(By.text("仅保存链接")).click()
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
