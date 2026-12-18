package cn.yuegou.app

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.Rect
import android.net.Uri
import android.os.*
import android.view.*
import android.view.accessibility.AccessibilityNodeInfo
import cn.yuegou.storage.Library
import cn.yuegou.storage.PdfPosition
import cn.yuegou.engine.PdfView
import cn.yuegou.engine.ReaderPerf
import kotlin.math.abs
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking

/** Explicit instrument only. Never scans user documents, never removes books or clears data. */
internal class HandsetProbe(private val inst: Instrumentation, private val args: Bundle) {
    private val targetContext get() = inst.targetContext
    private val uiAutomation get() = inst.uiAutomation
    private fun runOnMainSync(action: Runnable) = inst.runOnMainSync(action)
    private val clock get() = SystemClock.elapsedRealtime()
    private val main = Handler(Looper.getMainLooper())
    private fun log(message: String) = inst.sendStatus(1, Bundle().apply { putString("a00",message) })
    private fun find(node: AccessibilityNodeInfo?, title: String): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.packageName != targetContext.packageName) return null
        if (node.isVisibleToUser && (node.contentDescription?.toString() in setOf("继续阅读：$title","打开：$title") ||
            node.text?.toString() == title)) {
            var target: AccessibilityNodeInfo? = node
            while (target != null && !target.isClickable) target = target.parent
            if (target?.isEnabled == true) return target
        }
        repeat(node.childCount) { find(node.getChild(it),title)?.let { result -> return result } }
        return null
    }
    private fun paper(node: View): View? {
        if (node.javaClass.name == "cn.yuegou.engine.PdfView" && node.isShown) return node
        if (node is ViewGroup) repeat(node.childCount) { paper(node.getChildAt(it))?.let { v -> return v } }
        return null
    }
    private fun awaitNode(test: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo {
        val until = clock + 12000
        do {
            matching(uiAutomation.rootInActiveWindow, test)?.let { return it }
            SystemClock.sleep(8)
        } while (clock < until)
        error("Synthetic control not visible")
    }

    private fun shelfReady(start: Long, title: String? = null): Long {
        val until = start + 12000
        do {
            val root = uiAutomation.rootInActiveWindow
            if (title != null && find(root,title) != null) return clock - start
            var action = matching(root) { it.contentDescription?.toString() == "装扮文库" }
            while (action != null && !action.isClickable) action = action.parent
            if (action?.isEnabled == true) return clock - start
            SystemClock.sleep(8)
        } while (clock < until)
        error("No actionable shelf item")
    }

    private fun interaction(activity: Activity, i: Int, corpus: HandsetCorpus) {
        fun button(name: String): AccessibilityNodeInfo {
            var node = awaitNode { it.contentDescription?.toString() == name || it.text?.toString() == name }
            while (!node.isClickable) node = requireNotNull(node.parent)
            check(node.isEnabled)
            return node
        }
        val pdf = corpus.sample == "paper.pdf"
        val term = if (pdf) "latency" else requireNotNull(corpus.text)
        fun showTools() {
            if (matching(uiAutomation.rootInActiveWindow) { it.contentDescription?.toString() == "搜索" } != null) return
            if (pdf) runOnMainSync { check((paper(activity.window.decorView) as PdfView).performClick()) }
            else {
                // Tap the text margin, outside inline links and selectable words.
                val bounds = Rect()
                awaitNode { it.text?.toString()?.contains(term) == true }.getBoundsInScreen(bounds)
                val x = (bounds.left - 2).coerceAtLeast(1).toFloat()
                val y = bounds.exactCenterY()
                val start = SystemClock.uptimeMillis()
                for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                    val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, x, y, 0)
                    event.source = InputDevice.SOURCE_TOUCHSCREEN
                    try { inst.sendPointerSync(event) } finally { event.recycle() }
                }
            }
        }
        showTools()
        val tool = button("搜索")
        val touch = clock
        check(tool.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        val edit = awaitNode { it.isEnabled && it.isEditable && !it.isPassword }
        log("run=$i toolbar_ms=${clock-touch}")
        val input = clock
        check(edit.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, term)
        }))
        // The title may precede the first match. Check the visible result heading
        // and its snippet together, never the query field or the reader underneath.
        val first = Regex("第 [1-9][0-9]* 段 · 第 1 处")
        awaitNode { label ->
            val text = label.text?.toString().orEmpty()
            val heading = if (pdf) text.startsWith("第 1 页") else first.matches(text)
            heading && matching(label.parent) {
                !it.isEditable && it.text?.contains(term, ignoreCase = true) == true
            } != null
        }
        log("run=$i first_hit_ms=${clock-input}")
        check(button(if (pdf) "取消" else "关闭").performAction(AccessibilityNodeInfo.ACTION_CLICK))
        val until = clock + 12000
        while (matching(uiAutomation.rootInActiveWindow) { it.isEditable } != null) {
            check(clock < until) { "Search input did not close" }
            SystemClock.sleep(25)
        }
        inst.waitForIdleSync()
        if (!pdf) awaitNode { it.text?.toString()?.contains(term) == true && !it.isEditable }
        else runOnMainSync { check(paper(activity.window.decorView) is PdfView) }
        // Let Compose publish the restored overlay before deciding whether to tap.
        SystemClock.sleep(300)
        showTools()
        awaitNode { it.contentDescription?.toString() == "搜索" }
    }

    private fun gestures(page: Activity, probe: HandsetDiagnostics, i: Int) {
        val landscape = args.getString("landscape") == "yes"
        val original = page.requestedOrientation
        try {
            if (landscape) runOnMainSync { page.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
            val until = clock + 12000
            var pdf: PdfView? = null
            while (pdf == null && clock < until) {
                runOnMainSync {
                    pdf = (paper(page.window.decorView) as? PdfView)?.takeIf {
                        it.hasWindowFocus() && it.width > 0 && it.height > 0 && (it.width > it.height) == landscape
                    }
                }
                SystemClock.sleep(50)
            }
            val view = requireNotNull(pdf)
            if (landscape) {
                runOnMainSync { view.fit(); view.jump(1) }
                SystemClock.sleep(700)
            }
            log("landscape=$landscape")
            runHandsetGestures(inst,page,view,probe,i,::log)
        } finally {
            if (landscape) {
                runOnMainSync { page.requestedOrientation = original }
                SystemClock.sleep(700)
            }
        }
    }
    private fun awaitShelf(title: String): AccessibilityNodeInfo {
        val until = clock + 12000
        var direction = AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        do {
            val rect = Rect()
            find(uiAutomation.rootInActiveWindow,title)?.getBoundsInScreen(rect)
            if (!rect.isEmpty) {
                SystemClock.sleep(450)
                // The shelf is recomposed on return. A cached node can have the same
                // bounds as its replacement but no longer dispatch ACTION_CLICK.
                if (Build.VERSION.SDK_INT >= 33) uiAutomation.clearCache()
                val stable = find(uiAutomation.rootInActiveWindow,title) ?: continue
                if (stable.refresh() && stable.isVisibleToUser && stable.isEnabled && stable.isClickable &&
                    Rect().also(stable::getBoundsInScreen) == rect) return stable
            } else {
                val list = matching(uiAutomation.rootInActiveWindow) { it.isScrollable }
                if (list != null) {
                    if (!list.performAction(direction)) direction = AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                    SystemClock.sleep(280)
                }
            }
            SystemClock.sleep(80)
        } while (clock<until)
        error("Synthetic book not visible")
    }

    private fun matching(root: AccessibilityNodeInfo?, test: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        if (root == null || root.packageName != targetContext.packageName) return null
        if (root.isVisibleToUser && test(root)) return root
        repeat(root.childCount) { matching(root.getChild(it),test)?.let { result -> return result } }
        return null
    }

    private fun unlock(start: Long): Long {
        val until = start + 60000
        while (clock < until) {
            val field = matching(uiAutomation.rootInActiveWindow) { it.isEditable && it.isPassword }
            if (field == null) { SystemClock.sleep(40); continue }
            check(field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "test21")
            }))
            SystemClock.sleep(250)
            var button = requireNotNull(matching(uiAutomation.rootInActiveWindow) { it.text?.toString() == "打开" })
            while (!button.isClickable) button = requireNotNull(button.parent)
            val submitted = clock
            check(button.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            return submitted
        }
        error("No password dialog")
    }

    private fun readable(activity: Activity, start: Long, corpus: HandsetCorpus?, frame: HandsetFrame?): Long {
        val bitmap = Bitmap.createBitmap(306,396,Bitmap.Config.ARGB_8888)
        val pixels = if (frame != null) IntArray(bitmap.width * bitmap.height) else null
        try {
            val text = corpus?.text
            var firstView = 0L
            var maxContrast = 0
            var matched = 0
            var pixelStatus = -1
            var diagnosed = false
            while (clock-start < 180000) {
                val area = Rect()
                ReaderPerf.stage("probe_scan") {
                    if (frame != null) {
                        runOnMainSync { frame.area()?.let { area.set(it) } }
                    } else if (text != null) {
                        val root = uiAutomation.rootInActiveWindow
                        val window = activity.window.decorView
                        val location = IntArray(2)
                        runOnMainSync { window.getLocationOnScreen(location) }
                        val found = matching(root) {
                            if (it.text?.toString()?.contains(text) != true) return@matching false
                            it.getBoundsInScreen(area)
                            area.offset(-location[0],-location[1])
                            area.intersect(0,0,window.width,window.height) && area.height() >= 20 && area.width() >= 60
                        }
                        if (found == null) area.setEmpty()
                        if (area.height() > 450) area.bottom = area.top + 450
                        if (!area.isEmpty) matched++
                        if (!diagnosed && clock-start > 5000) {
                            diagnosed = true
                            val reader = matching(root) { it.contentDescription?.toString() == "返回书架" } != null
                            val retry = matching(root) { it.text?.toString() == "重试" } != null
                            val first = matching(root) { (it.text?.length ?: 0) >= 16 }
                            log("reader=$reader retry=$retry text_length=${first?.text?.length} matched=$matched contrast=$maxContrast pixels=$pixelStatus area=$area")
                        }
                    } else runOnMainSync {
                        (paper(activity.window.decorView) as? PdfView)?.let { v ->
                            if (v.captureViewport()?.page != 1) return@let
                            val location = IntArray(2)
                            v.getLocationInWindow(location)
                            val height = minOf(v.height,v.width*792/612)
                            area.set(location[0],location[1],location[0]+v.width,location[1]+height)
                        }
                    }
                }
                if (area.isEmpty) { SystemClock.sleep(8); continue }
                if (firstView == 0L) firstView = clock
                val latch = CountDownLatch(1)
                var status = -1
                var copyDone = 0L
                if (text != null) bitmap.eraseColor(android.graphics.Color.WHITE)
                ReaderPerf.count("pixel_copy")
                ReaderPerf.stage("pixel_copy") {
                    PixelCopy.request(activity.window,area,bitmap,{
                        status=it
                        copyDone = System.nanoTime()
                        latch.countDown()
                    },main)
                    check(latch.await(1,TimeUnit.SECONDS))
                }
                pixelStatus = status
                if (corpus?.sample == "protected.pdf" && status == PixelCopy.ERROR_SOURCE_INVALID)
                    error("Protected surface unavailable for pixel verification")
                if (status != PixelCopy.SUCCESS) continue
                val verify = ReaderPerf.start("probe_verify")
                try {
                    if (text != null || corpus?.image == true) {
                        val counts = if (pixels == null) rasterCounts(bitmap::getPixel) else bitmap.bulkCounts(pixels)
                        if (frame != null) {
                            if (args.getString("probe") == "compare") {
                                check(counts == rasterCounts(bitmap::getPixel))
                                ReaderPerf.count("same_image")
                            }
                            var valid = false
                            runOnMainSync { valid = frame.area() == area }
                            if (!valid) continue
                        }
                        val (contrast, color) = counts
                        maxContrast = maxOf(contrast,maxContrast)
                        if (if (text != null) contrast > 40 else color > 2000 && contrast > 100) {
                            val now = clock
                            ReaderPerf.mark("verified")
                            ReaderPerf.markImage(copyDone)
                            ReaderPerf.add("pixel_confirm_lag",System.nanoTime() - copyDone)
                            if (corpus?.sample == "protected.pdf")
                                log("submit_to_view_ms=${firstView-start} view_to_pixels_ms=${now-firstView}")
                            return now-start
                        }
                        continue
                    }
                    // A00 paper: 24 short, separated, left-aligned lines of dark type.
                    var lines=0
                    var previous=false
                    for (y in 28..290) {
                        var dark=0
                        for (x in 16..158) if ((bitmap.getPixel(x,y) and 255) < 210) dark++
                        val ink = dark in 6..115
                        if (ink && !previous) lines++
                        previous=ink
                    }
                    if (lines in 20..31) {
                        val now = clock
                        ReaderPerf.add("pixel_confirm_lag",System.nanoTime() - copyDone)
                        return now-start
                    }
                } finally { ReaderPerf.end("probe_verify",verify) }
                SystemClock.sleep(8)
            }
            error("Target raster not confirmed: matched=$matched contrast=$maxContrast pixels=$pixelStatus")
        } finally { bitmap.recycle() }
    }
    fun measure() {
        log("probe_pid=${android.os.Process.myPid()} stage=prepare device_ns=${System.nanoTime()}")
        var activity: Activity? = null
        var retention: HandsetRetention? = null
        try {
            val intent = Intent(Intent.ACTION_MAIN).setClassName(targetContext,"cn.yuegou.app.MainActivity")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (args.getString("mode") == "startup") {
                val started = android.os.Process.getStartElapsedRealtime()
                activity = inst.startActivitySync(intent)
                log("process_to_shelf_ms=${shelfReady(started)}")
                return
            }
            val library = Library(targetContext)
            val corpus = args.getString("sample")?.let { HandsetCorpus(targetContext.cacheDir,library,args,::log) }
            val fixture = corpus?.prepare()
            if (corpus?.mode == "conversion") {
                runHandsetConversion(targetContext,library,requireNotNull(fixture),corpus.sample,::log)
                return
            }
            val title = corpus?.title ?: "A00-paper.pdf"
            val file = File(targetContext.cacheDir,"v21-measure/$title")
            if (args.getString("import")=="yes") {
                check(file.length()==61337L)
                val start=clock
                val book = runBlocking { library.importPdf(Uri.fromFile(file)) }
                check(book.pages==68 && book.name==title)
                log("import_ms=" + (clock-start))
            }
            val viewportMode = args.getString("viewport")
            val id = "9587a94f6674844bb4396a8244f6bf3bc28ecae1e026472a6043e29e0145bc18"
            if (viewportMode != null) {
                val book = library.reopen(id)
                check(book.name==title && book.pages==68 && book.revision==0L)
                if (viewportMode=="set")
                    library.progress(book,PdfPosition(42,2.5f,.61f,.42f,.08f,.06f,.96f,.91f,"free"))
            }
            log("stage=launch device_ns=${System.nanoTime()}")
            val page = inst.startActivitySync(intent)
            activity=page
            runOnMainSync { page.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
            val count = if (corpus?.mode == "stability") 30 else args.getString("count")?.toInt()?.coerceIn(1,6) ?: 1
            // Identify the first matching source block independently of Compose. Read
            // only a small prefix, before cache invalidation; never build a missing index here.
            val target = corpus?.text?.takeIf { args.getString("probe") in setOf("layout", "compare") }
            val targetPage = if (target == null) null else {
                val book = requireNotNull(fixture)
                if (book.format == cn.yuegou.storage.BookFormat.TXT) 1 else {
                    library.file(book).bufferedReader(Charsets.UTF_8).useLines { lines ->
                        val row = lines.take(32).indexOfFirst { target in it }
                        check(row >= 0)
                        row + 1
                    }
                }
            }
            retention = HandsetRetention.start(inst,args,library,::log)
            repeat(count) { i ->
                log("stage=shelf iteration=$i device_ns=${System.nanoTime()}")
                if (corpus?.mode == "miss") corpus.invalidate(requireNotNull(fixture))
                val row=awaitShelf(title)
                val frame = targetPage?.let {
                    HandsetFrame(page, requireNotNull(fixture), requireNotNull(target), it)
                }
                runOnMainSync { frame?.install() }
                val probe = HandsetDiagnostics(inst,args.getString("strict")=="yes",::log)
                probe.record(i) {
                    val start=clock
                    ReaderPerf.stage("click") { check(row.performAction(AccessibilityNodeInfo.ACTION_CLICK)) }
                    if (viewportMode!=null) {
                        probe.phase = "viewport"
                        val expected = if (viewportMode=="set" && i==0) .61f else .74f
                        var restored=false
                        while (clock-start < 8000 && !restored) {
                            SystemClock.sleep(60)
                            runOnMainSync {
                                val view=paper(page.window.decorView) as? PdfView ?: return@runOnMainSync
                                val pos=view.captureViewport() ?: return@runOnMainSync
                                val left=view.pageToScreen(42,.08f,.06f) ?: return@runOnMainSync
                                val right=view.pageToScreen(42,.96f,.91f) ?: return@runOnMainSync
                                restored = pos.page==42 && abs(pos.x-expected)<.001 && abs(pos.y-.42)<.001 &&
                                    pos.zoom==2.5 && abs(right.x-left.x-view.width*2.5f)<1f
                            }
                        }
                        check(restored) { "Viewport mismatch" }
                        SystemClock.sleep(1000)
                        log("run=$i restored_page=42 crop_width=0.88 zoom=2.5 x=$expected y=0.42")
                        if (expected==.61f) {
                            runOnMainSync {
                                val view=paper(page.window.decorView) as PdfView
                                view.restoreViewport(requireNotNull(view.captureViewport()).copy(x=.74f))
                            }
                            SystemClock.sleep(650)
                        }
                        if (args.getString("checkRotation") == "yes") checkHandsetRotation(inst,page,::log)
                        inst.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                        awaitShelf(title)
                        val saved = requireNotNull(library.pdfPosition(library.reopen(id)))
                        check(saved.page==42 && abs(saved.x-.74f)<.001f && saved.zoom==2.5f)
                        return@record
                    }
                    probe.phase = "unlock"
                    val submitted = if (fixture?.encrypted == true) unlock(start) else start
                    probe.phase = "raster"
                    val elapsed=readable(page,submitted,corpus,frame)
                    ReaderPerf.mark("readable")
                    SystemClock.sleep(700)
                    log("run=$i raster_ms=$elapsed prompt_and_input_ms=${submitted-start} sampled_pss_kb=" + Debug.getPss())
                    if (corpus?.mode == "gesture") {
                        probe.phase = "gesture"
                        check(corpus.sample == "paper.pdf")
                        gestures(page,probe,i)
                    }
                    if (corpus?.mode == "interaction") {
                        probe.phase = "interaction"
                        interaction(page,i,corpus)
                    }
                    if (corpus?.mode == "miss" && corpus.text != null) {
                        probe.phase = "rebuild"
                        library.textIndex(requireNotNull(fixture)).use { it.awaitComplete() }
                        ReaderPerf.mark("rebuild_verified")
                    }
                    probe.phase = "back"
                    val back = clock
                    inst.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                    log("run=$i return_ms=${shelfReady(back,title)}")
                    probe.phase = "shelf_stability"
                    awaitShelf(title)
                    if (corpus?.text != null) {
                        val saved = library.list().single { it.id == requireNotNull(fixture).id }
                        log("run=$i saved_page=${saved.page} saved_offset=${saved.offset}")
                        check(saved.page == 1 && saved.offset == corpus.firstVisibleOffset) {
                            "Text viewport drifted without scrolling"
                        }
                    }
                }
                retention?.sample(i)
            }
        } finally {
            retention?.close()
            runOnMainSync { TextFrameProbe.observer = null }
            val current=activity
            if (current!=null) runOnMainSync { current.finish() }
        }
    }
}
