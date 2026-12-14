package cn.yuegou.app

import android.content.Intent
import android.graphics.Point
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import androidx.core.content.FileProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.*
import cn.yuegou.engine.PdfContentSession
import cn.yuegou.engine.PdfView
import java.io.File
import java.util.regex.Pattern
import kotlinx.coroutines.runBlocking
import kotlin.math.roundToInt
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Opt-in with tools/pdf-stage-roundtrip.py. All document mutations go through visible Reader/Workshop actions. */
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
    private fun tree(v:View):PdfView? {
        if(v is PdfView) return v
        if(v is ViewGroup) for(i in 0 until v.childCount) tree(v.getChildAt(i))?.let{return it}
        return null
    }
    private lateinit var active: ActivityScenario<MainActivity>
    private fun surface(): android.graphics.Rect {
        val end = SystemClock.elapsedRealtime() + 30000
        do {
            var bounds: android.graphics.Rect? = null
            active.onActivity { ac -> tree(ac.window.decorView)?.let { v ->
                val r = android.graphics.Rect(); if (v.getGlobalVisibleRect(r) && !r.isEmpty) bounds = r
            } }; bounds?.let { return it }; SystemClock.sleep(100)
        } while (SystemClock.elapsedRealtime() < end)
        error("Reader PDF view did not appear")
    }
    private fun menu() {
        repeat(4) {
            if (!device.hasObject(By.text("返回书架"))) {
                surface()
                active.onActivity { check(requireNotNull(tree(it.window.decorView)).performClick()) }
                device.wait(Until.hasObject(By.text("返回书架")), 1200)
            }
            if (!device.hasObject(By.text("更多"))) device.findObject(By.text("适合宽度"))?.let {
                device.swipe(device.displayWidth - 35, it.visibleCenter.y, 25, it.visibleCenter.y, 20)
                device.waitForIdle()
            }
        }
        click("更多")
    }
    private fun mark(a: ActivityScenario<MainActivity>, source:File, term:String, nth:Int, comment:String) {
        val edges = PdfContentSession(ctx,source).use { s -> runBlocking {
            val page = s.page(1); val hit = page.search(term)[nth]
            page.select(hit.start, hit.start+1)!!.rects.first() to page.select(hit.end-1, hit.end)!!.rects.last()
        } }
        fun pos(x:Float,y:Float): Point { var result:Point?=null; a.onActivity { ac -> val v=tree(ac.window.decorView)!!; val p=v.pageToScreen(1,x,y)!!; val xy=IntArray(2);v.getLocationOnScreen(xy); result=Point((xy[0]+p.x).roundToInt(),(xy[1]+p.y).roundToInt()) };return result!! }
        val (first,last)=edges
        var shown = false
        for (attempt in 1..3) {
            val center = pos((first.left+first.right)/2,(first.top+first.bottom)/2)
            device.executeShellCommand("input swipe ${center.x} ${center.y} ${center.x} ${center.y} 850")
            shown = device.wait(Until.hasObject(By.text("写 PDF 批注")),1600)
            if (shown) break
        }; check(shown) { "Selection toolbar missing for $term" }
        val center=pos((first.left+first.right)/2,(first.top+first.bottom)/2);val tip=pos(first.right,first.bottom);val end=pos((last.left+last.right)/2,(last.top+last.bottom)/2)
        val scale=ctx.resources.displayMetrics.density;val hx=(tip.x+8*scale).roundToInt();val hy=(tip.y+9*scale).roundToInt()
        device.swipe(hx,hy,hx+end.x-center.x,hy+end.y-center.y,26); click("写 PDF 批注")
        find(By.textContains(term));device.findObjects(By.clazz("android.widget.EditText")).last().text=comment
        if(!device.hasObject(By.text("完成"))) { device.pressBack(); device.waitForIdle() }
        click("完成"); device.waitForIdle()
    }
    private fun clickScrollable(label:String, horizontal:Boolean) {
        if(device.hasObject(By.text(label))) { click(label);return }
        val scroller=UiScrollable(UiSelector().scrollable(true)).apply { if(horizontal)setAsHorizontalList() else setAsVerticalList() }
        scroller.scrollIntoView(UiSelector().text(label));click(label)
    }
    private fun entry(name: String): UiObject2? = device.findObject(By.text(name)) ?: device.findObject(By.descStartsWith("$name,")) ?: device.findObject(By.desc(name))
    private fun openEntry(name: String) {
        val until = SystemClock.elapsedRealtime() + 12000
        do { try { entry(name)?.let { it.click(); return } } catch (_: StaleObjectException) { }
            SystemClock.sleep(200)
        } while (SystemClock.elapsedRealtime() < until)
        error("DocumentsUI did not list $name")
    }
    private fun pickFile() {
        val filename="stage-proof-landscape.png"
        device.waitForIdle()
        if (entry(filename) == null) {
            val pkg=find(By.pkg(Pattern.compile(".*\\.documentsui")).depth(0)).applicationPackage
            find(By.clazz("android.widget.ImageButton").hasAncestor(By.res(pkg,"toolbar"))).click()
            choose("Downloads","下载"); device.waitForIdle(); if (entry(filename) == null) openEntry("pdf-stage")
        }; openEntry(filename)
    }
    @Test fun editExportAndShare() {
        val arg=InstrumentationRegistry.getArguments().getString("stageFixture")
        assumeTrue("Requires dedicated fixture and receiver", arg!=null && arg.matches(Regex("stage-[a-zA-Z0-9_-]+")))
        val base=arg!!;val source=File(ctx.cacheDir,"finished-outputs/$base.pdf");check(source.isFile)
        // Remove only this synthetic fixture's content-addressed book from an earlier replay.
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(source.readBytes()).joinToString("") { "%02x".format(it) }
        cn.yuegou.storage.Library(ctx).apply { list().firstOrNull { it.id == digest && it.name.matches(Regex("stage-[a-zA-Z0-9_-]+\\.pdf")) }?.let { remove(it.id) } }
        val uri=FileProvider.getUriForFile(ctx,"${ctx.packageName}.fixtures",source,source.name)
        val intent=Intent(Intent.ACTION_VIEW).setClass(ctx,MainActivity::class.java).setDataAndType(uri,"application/pdf").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        ActivityScenario.launch<MainActivity>(intent).use { a ->
            active = a; surface(); device.waitForIdle(); SystemClock.sleep(500)
            device.findObject(By.text(Pattern.compile("Got it|知道了", Pattern.CASE_INSENSITIVE))
                .pkg("com.android.systemui"))?.click()
            mark(a,source,"付款期限 30 天",0,"建议改为 15 天");mark(a,source,"275 元",1,"请核对这一项")
            menu();click("填写、签名与页面整理");click("交互表单");find(By.clazz("android.widget.EditText")).text="报名甲";click("registration_attend");click("原页编辑")
            val image=text("图片").visibleBounds
            if(!device.hasObject(By.text("手写签名"))) device.swipe(image.right,image.centerY(),35,image.centerY(),22)
            click("手写签名");val canvas=find(By.descContains("第 1 页原页预览")).visibleBounds
            fun coord(f:Float, size:Int, offset:Int)=offset+(size*f).roundToInt()
            fun pen(x:Float,y:Float):Point=Point(coord(x,canvas.width(),canvas.left),coord(y,canvas.height(),canvas.top))
            val points=listOf(.34f to .815f,.38f to .79f,.41f to .835f,.45f to .79f,.52f to .81f)
            device.swipe(points.map{pen(it.first,it.second)}.toTypedArray(),8);click("完成笔迹");click("下一页")
            val newCanvas=find(By.descContains("第 2 页原页预览")).visibleBounds
            if(!device.hasObject(By.text("图片"))) device.swipe(55,image.centerY(),device.displayWidth-45,image.centerY(),24)
            click("图片");pickFile();find(By.text("缩小"));repeat(4){click("缩小")}
            // 90° PDF mapping: displayed x follows unrotated y; displayed top follows unrotated x.
            device.click(coord((254f-18)/534,newCanvas.width(),newCanvas.left),coord((200f-12)/404,newCanvas.height(),newCanvas.top));shot("photo")
            click("页面整理");val second=find(By.textStartsWith("2. $base"));val row=second.parent!!
            val grips=device.findObjects(By.text("拖动")).map { it.visibleCenter }.sortedBy { it.y }
            check(grips.size==2); device.drag(grips[1].x,grips[1].y,grips[0].x,grips[0].y,30)
            find(By.textStartsWith("1/2 ·")); shot("order");click("暂存");surface();menu();click("分享、导出与打印");click("保存并输出");click("导出已保存编辑副本")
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
        }
    }
}
