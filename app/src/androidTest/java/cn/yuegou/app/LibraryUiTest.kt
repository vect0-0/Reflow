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
    @get:org.junit.Rule val catalog = HandsetReaderRule()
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
        node(By.checked(true).hasChild(By.text(skin.title)))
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
        val library = catalog.library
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
                node(By.text("改显示名"))
                device.pressBack()
                assertTrue(device.wait(Until.gone(By.text("改显示名")),4000))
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
        val library = catalog.library
        val topic = library.addTopic("课题" + java.util.UUID.randomUUID().toString().take(4))
        val link = library.addLink("https://example.org/" + java.util.UUID.randomUUID(), "课题资料", setOf(topic.id))
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                node(By.text("分类")).click()
                node(By.desc("添加分类或资料"))
                node(By.desc("搜索")).click()
                node(By.clazz("android.widget.EditText")).text = topic.name
                node(By.clazz("android.widget.EditText").text(topic.name))
                device.waitForIdle()
                val target = By.desc("打开分类：" + topic.name)
                try { node(target).click() }
                catch (_: StaleObjectException) { node(target).click() }
                node(By.desc("分类资料"))
                assertTrue(device.wait(Until.gone(By.clazz("android.widget.EditText")), 4000))
                node(By.text(topic.name))
                node(By.text(link.name)).longClick()
                node(By.text("移出本分类"))
                node(By.desc("分类笔记")).click()
                node(By.desc("导出笔记"))
                assertFalse(device.hasObject(By.text("移出本分类")))
                node(By.desc("分类资料")).click()
                node(By.text(link.name))
                assertFalse(device.hasObject(By.text("加入分类")))
                node(By.desc("返回")).click()
                node(By.text("未分类"))
                assertFalse(device.hasObject(By.desc("分类资料")))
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
                node(By.text("2 条记录"))
                node(By.desc("查看原文"))
                assertFalse(device.hasObject(By.text("查看原文")))
                node(By.desc("筛选笔记")).click()
                node(By.desc("关闭筛选"))
                device.waitForIdle()
                node(By.text("仅高亮")).click()
                node(By.desc("资料 · 笔记范围")).click()
                node(By.text("查看 1 条笔记")).click()
                node(By.text("已筛选 · 1 条"))
                assertFalse(device.hasObject(By.text("排除在外")))
                assertEquals(1,device.findObjects(By.desc("导出笔记")).size)
                node(By.desc("导出笔记")).click()
                node(By.desc("范围：资料 · 笔记范围 / 仅高亮"))
                node(By.desc("去重后 1 条 · Markdown 明文"))
                activity.recreate()
                node(By.desc("范围：资料 · 笔记范围 / 仅高亮"))
                node(By.desc("关闭导出")).click()
                node(By.desc("清除仅高亮")).click()
                node(By.text("已筛选 · 2 条"))
                node(By.desc("导出笔记")).click()
                node(By.desc("范围：资料 · 笔记范围"))
                node(By.desc("去重后 2 条 · Markdown 明文"))
            }
        } finally {
            library.remove(book.id)
            source.delete()
        }
    }

    @Test fun anchoredSortAndTopicChangesSurviveCancelledRemoval() {
        val library = Library(ctx)
        val token = java.util.UUID.randomUUID().toString()
        val a = library.addTopic("搜索实验" + token.take(4))
        val b = library.addTopic("数据结构" + token.take(4))
        val book = library.addLink("https://example.org/$token", "图索引实验", setOf(a.id))
        val sort = stringPreferencesKey("shelfSort")
        val old = runBlocking { ctx.settings.data.first()[sort] }
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                node(By.desc("排序")).click()
                node(By.text("名称升序")).click()
                assertTrue(device.wait(Until.gone(By.text("名称升序")), 4000))
                device.waitForIdle()
                assertEquals(ShelfSort.NAME_ASC.name,runBlocking { ctx.settings.data.first()[sort] })
                node(By.desc("更多操作：" + book.name)).click()
                node(By.text("管理分类")).click()
                node(By.text("应用 · 已选 1 个分类"))
                node(By.text(b.name)).click()
                node(By.text("应用 · 已选 2 个分类")).click()
                node(By.desc("更多操作：" + book.name)).click()
                node(By.text("从书架移除")).click()
                node(By.text("确认移除"))
                node(By.text("取消")).click()
                node(By.desc("更多操作：" + book.name))
                val saved = library.list().single { it.itemId == book.itemId }
                assertEquals(setOf(a.id,b.id),saved.topicIds)
                assertEquals(0L,saved.lastOpened)
            }
        } finally {
            library.remove(book.id)
            library.deleteTopic(a.id)
            library.deleteTopic(b.id)
            runBlocking { ctx.settings.edit { if (old == null) it.remove(sort) else it[sort] = old } }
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
                node(By.text("仅记录网址，不下载网页内容。"))
                assertNull(library.list().find { b -> b.url==url })
                node(By.text("添加网址"))
                node(By.clazz("android.widget.EditText").text(url))
                node(By.text("保存离线")).click()
                node(By.text("确认后下载网页内容，下载失败仍保留链接。"))
                val action = node(By.desc("确认收集")).visibleBounds
                assertTrue(device.findObjects(By.text("保存离线")).any {
                    action.contains(it.visibleCenter.x, it.visibleCenter.y)
                })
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
