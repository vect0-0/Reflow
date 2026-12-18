package cn.yuegou.app

import android.content.Intent
import android.net.Uri
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import cn.yuegou.storage.*
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.rules.ExternalResource

/** Opt-in for the synthetic reader cases only. Keep the regular launcher on emulators. */
class HandsetReaderRule : ExternalResource() {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val isolated = if (InstrumentationRegistry.getArguments().getString("stageHandset") == "reader")
        HandsetDeliveryContext(inst.targetContext) else null
    val library by lazy { Library(isolated ?: inst.targetContext) }
    private val bind = ActivityLifecycleCallback { host, stage ->
        if (host is MainActivity && stage == Stage.CREATED) {
            check(!host.window.decorView.isAttachedToWindow)
            host.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            val ctx = requireNotNull(isolated)
            val themed = object : android.content.ContextWrapper(host) {
                override fun getApplicationContext() = ctx
                override fun getCacheDir() = ctx.cacheDir
                override fun getFilesDir() = ctx.filesDir
                override fun getSharedPreferences(name: String, mode: Int) = ctx.getSharedPreferences(name, mode)
            }
            val inbox = Inbox()
            host.setContent {
                CompositionLocalProvider(LocalContext provides themed) {
                    Reflow(host, library, inbox)
                }
            }
        }
    }

    override fun before() {
        val ctx = isolated ?: return
        check(ctx.cacheDir.parentFile == inst.targetContext.cacheDir.canonicalFile)
        check(ctx.filesDir.parentFile == ctx.cacheDir && ctx.applicationContext === ctx)
        val db = ctx.getDatabasePath("library.db")
        check(!db.exists() && db.parentFile == ctx.cacheDir)
        check(library.list().isEmpty() && db.isFile)
        ActivityLifecycleMonitorRegistry.getInstance().addLifecycleCallback(bind)
    }

    override fun after() {
        val ctx = isolated ?: return
        ActivityLifecycleMonitorRegistry.getInstance().removeLifecycleCallback(bind)
        check(ctx.cacheDir.canonicalFile == ctx.cacheDir && ctx.cacheDir.parentFile == inst.targetContext.cacheDir.canonicalFile)
        check(ctx.cacheDir.deleteRecursively())
    }
}

/** Opt in only. Real Compose screens, private fixture catalog, no system output provider. */
class HandsetUiCheck {
    @Test fun isolatedShelfNotesAndLink() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("stageHandset") == "ui")
        val inst = InstrumentationRegistry.getInstrumentation()
        val app = inst.targetContext
        val isolated = HandsetDeliveryContext(app)
        val root = isolated.cacheDir
        check(root.canonicalFile == root && root.parentFile == app.cacheDir.canonicalFile)
        check(isolated.applicationContext === isolated && isolated.filesDir.parentFile == root)
        val db = isolated.getDatabasePath("library.db")
        check(db.parentFile == root && !db.exists())
        val library = Library(isolated)
        val token = UUID.randomUUID().toString()
        val title = "UI-" + token.take(8)
        val url = "https://example.invalid/$token"
        val source = File(root, "$token.txt").apply { writeText("原句\n$token") }
        val book = runBlocking { library.collect(Uri.fromFile(source),title = title) }
        val second = library.addLink("https://example.invalid/other/$token", "Other")
        library.setFavorite(book.id,true)
        library.saveNote(PersonalNote(book.id,1,0,quote = "原句",start = 0,end = 2,highlight = true))
        val thought = library.saveNote(PersonalNote(book.id,1,0,body = "First draft"))
        check(db.isFile && library.list().size == 2)
        val installed = AtomicBoolean()
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        // CREATED is delivered after onCreate but before the window's first attachment.
        // Replace the pending root composition before Reflow can load the device catalog.
        val bind = ActivityLifecycleCallback { host, stage ->
            if (host is MainActivity && stage == Stage.CREATED && host.intent.action == token) {
                check(!host.window.decorView.isAttachedToWindow)
                host.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                host.setContent {
                    var epoch by remember { mutableLongStateOf(0L) }
                    var intake by remember { mutableStateOf<Intake?>(null) }
                    val records = remember(epoch) { library.notes().groupBy { it.bookId } }
                    val books = remember(epoch) { library.list() }
                    Box(Modifier.fillMaxSize().safeDrawingPadding()) {
                        Shelf(books = books, favoriteIds = setOf(book.id), library = library, topics = emptyList(),
                            notes = records, notesEpoch = epoch, onNotes = { _,_ -> error("Unexpected load") },
                            decor = LibraryStyle(title), mutate = { op -> runBlocking { op() }; epoch++ },
                            reference = { error("Unexpected reader") }, sort = ShelfSort.RECENT, changeSort = {},
                            pick = {}, addLink = { intake = it.copy(text = url) }, open = {}, openTool = { _,_ -> },
                            remove = { error("Removal disabled") }, favorite = { _,_ -> },
                            creatingTopic = false, createTopic = { _,_ -> })
                        intake?.let { request ->
                            CollectDialog(request,library,emptyList(),create = { _,_ -> },close = { intake = null }) {
                                intake = null
                                epoch++
                            }
                        }
                    }
                }
                installed.set(true)
            }
        }
        val device = UiDevice.getInstance(inst)
        fun find(by: BySelector) = requireNotNull(device.wait(Until.findObject(by.pkg(app.packageName)),12000)) {
            "Missing synthetic control: $by"
        }
        fun text(value: String) = find(By.text(value))
        fun icon(value: String) = find(By.desc(value))
        monitor.addLifecycleCallback(bind)
        try {
            val intent = Intent(app,MainActivity::class.java).setAction(token).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ActivityScenario.launch<MainActivity>(intent).use {
                check(installed.get())
                text(title)
                text("收藏").click()
                icon("更多操作：" + book.name)
                check(!device.hasObject(By.desc("更多操作：" + second.name)))
                text("笔记").click()
                text("2 条记录")
                icon("筛选笔记").click()
                text("个人笔记").click()
                icon("资料 · " + book.name).click()
                text("查看 1 条笔记").click()
                text("已筛选 · 1 条")
                text(thought.body).click()
                find(By.clazz("android.widget.EditText").text(thought.body)).text = "Revised draft"
                find(By.clazz("android.widget.EditText").text("Revised draft"))
                text("已存本机")
                text("完成").click()
                icon("导出笔记").click()
                icon("范围：资料 · " + book.name + " / 个人笔记")
                icon("去重后 1 条 · Markdown 明文")
                text("Revised draft")
                text("选择保存位置")
                icon("关闭导出").click()
                check(library.notes(book.id).single { n -> n.id == thought.id }.body == "Revised draft")
                text("书架").click()
                icon("添加资料").click()
                text("粘贴链接").click()
                text("仅记录网址，不下载网页内容。")
                text("保存链接")
                check(library.list().none { b -> b.url == url })
                icon("确认收集").click()
                check(device.wait(Until.gone(By.desc("确认收集")),12000))
                val saved = library.list().single { b -> b.url == url }
                check(saved.format == BookFormat.LINK && saved.lastOpened == 0L)
            }
        } finally {
            monitor.removeLifecycleCallback(bind)
            // This unique cache tree belongs only to this invocation.
            check(root.canonicalFile == root && root.parentFile == app.cacheDir.canonicalFile)
            root.deleteRecursively()
        }
    }
}
