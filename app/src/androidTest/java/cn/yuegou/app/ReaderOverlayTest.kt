package cn.yuegou.app

import android.content.Intent
import android.graphics.Point
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import androidx.core.content.FileProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import cn.yuegou.engine.PdfView
import cn.yuegou.storage.Library
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.UUID

class ReaderOverlayTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx = inst.targetContext
    private val device = UiDevice.getInstance(inst)
    private fun node(selector: BySelector) = requireNotNull(device.wait(Until.findObject(selector), 10000)) {
        "Missing $selector; foreground=" + device.currentPackageName
    }

    private fun paperCenter(activity: ActivityScenario<MainActivity>): Point {
        fun find(view: View): PdfView? {
            if (view is PdfView && view.isShown && view.hasWindowFocus() &&
                view.pageCount > 0 && view.onFirstPaint == null) return view
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) find(view.getChildAt(i))?.let { return it }
            }
            return null
        }
        val end = SystemClock.elapsedRealtime() + 12000
        do {
            var center: Point? = null
            activity.onActivity { a ->
                val view = find(a.window.decorView) ?: return@onActivity
                val p = view.pageToScreen(1, .5f, .5f) ?: return@onActivity
                val xy = IntArray(2)
                view.getLocationOnScreen(xy)
                center = Point(xy[0] + p.x.toInt(), xy[1] + p.y.toInt())
            }
            center?.let { return it }
            SystemClock.sleep(50)
        } while (SystemClock.elapsedRealtime() < end)
        throw AssertionError("First page did not become readable")
    }

    @Test fun swipeDismissesToolsButIdleTimeoutDoesNotInterruptSearch() {
        val id = UUID.randomUUID()
        val source = File(File(ctx.cacheDir, "finished-outputs").apply { mkdirs() }, "overlay-$id.pdf")
        try {
            source.outputStream().use { out ->
                ctx.assets.open("reflow-selection.pdf").use { it.copyTo(out) }
                out.write("\n% $id\n".toByteArray())
            }
            val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".fixtures", source, source.name)
            val intent = Intent(Intent.ACTION_VIEW).setClass(ctx, MainActivity::class.java)
                .setDataAndType(uri, "application/pdf")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            ActivityScenario.launch<MainActivity>(intent).use { activity ->
                val p = paperCenter(activity)
                device.waitForIdle()
                assertTrue(device.click(p.x, p.y))
                node(By.desc("返回书架"))
                node(By.desc("更多"))
                node(By.desc("阅读设置"))
                node(By.desc("添加第 1 页书签").enabled(true)).click()
                node(By.text("第 1 页已加入书签"))
                node(By.text("撤销")).click()
                node(By.desc("添加第 1 页书签").enabled(true))
                repeat(2) {
                    node(By.desc("添加第 1 页书签").enabled(true)).click()
                    node(By.desc("取消第 1 页书签").enabled(true)).click()
                    node(By.desc("添加第 1 页书签").enabled(true))
                }
                assertTrue("Overlay moved the document", p == paperCenter(activity))
                // Drag down at the first page so the next tap still targets the same blank area.
                assertTrue(device.swipe(p.x, p.y, p.x, p.y + device.displayHeight / 8, 24))
                assertTrue("Swipe did not hide tools", device.wait(Until.gone(By.desc("返回书架")), 1400))
                assertFalse(device.hasObject(By.desc("更多")))

                assertTrue(device.click(p.x, p.y))
                node(By.desc("搜索")).click()
                val field = By.clazz("android.widget.EditText").pkg(ctx.packageName)
                node(field).click()
                device.waitForIdle()
                node(field).text = "overlay-test-no-match-" + id
                val input = By.clazz("android.widget.EditText").text("overlay-test-no-match-" + id)
                node(input)
                assertFalse("Search input disappeared during idle timeout", device.wait(Until.gone(input), 3600))
                node(By.text("找到 0 处"))
                node(By.desc("清除搜索")).click()
                node(By.text("取消")).click()
                assertTrue(device.wait(Until.gone(field), 3000))
            }
        } finally {
            val library = Library(ctx)
            library.list().singleOrNull { it.name == source.name }?.let { library.remove(it.id) }
            source.delete()
        }
    }
}
