package cn.yuegou.app

import android.app.Activity
import android.app.Instrumentation
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Rect
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.yuegou.engine.PdfView
import java.util.concurrent.FutureTask
import kotlin.math.abs

/** A00 paper.pdf only. Geometric evidence, not a test of raster quality. */
internal fun checkHandsetRotation(inst: Instrumentation, page: Activity, log: (String) -> Unit) {
    fun <T> main(block: () -> T): T {
        val task = FutureTask<T> { block() }
        inst.runOnMainSync(task)
        return task.get()
    }
    val original = main { page.requestedOrientation }
    val taskId = main { page.taskId }
    fun resumed() = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
        .singleOrNull { it.javaClass == page.javaClass && it.taskId == taskId && !it.isFinishing && !it.isDestroyed }
    fun paper(view: View): PdfView? {
        if (view is PdfView && view.isShown && view.hasWindowFocus() &&
            view.pageCount == 68 && view.onFirstPaint == null) return view
        if (view is ViewGroup) repeat(view.childCount) { paper(view.getChildAt(it))?.let { pdf -> return pdf } }
        return null
    }
    data class Projection(val width: Int, val height: Int, val x: Float, val y: Float) {
        fun same(other: Projection) = width == other.width && height == other.height &&
            abs(x - other.x) <= 1f && abs(y - other.y) <= 1f
    }
    fun projection(orientation: Int): Projection? {
        val activity = resumed() ?: return null
        if (activity.resources.configuration.orientation != orientation) return null
        val view = paper(activity.window.decorView) ?: return null
        if ((view.width > view.height) != (orientation == Configuration.ORIENTATION_LANDSCAPE)) return null
        val pos = view.captureViewport() ?: return null
        if (pos.page != 42 || abs(pos.x - .74f) > .001f || abs(pos.y - .42f) > .001f ||
            pos.zoom != 2.5 || pos.fitWidth || pos.fitWholePage) return null
        val left = view.pageToScreen(42,.08f,.06f) ?: return null
        val right = view.pageToScreen(42,.96f,.91f) ?: return null
        if (abs(right.x - left.x - view.width * 2.5f) > 1f ||
            abs(right.y - left.y - view.width * 2.5f * 792 / 612 * .85f / .88f) > 2f) return null
        // ReportLab right-aligns the formula at (577,396) in a 612x792 page.
        val point = view.pageToScreen(42,532f / 612,392f / 792) ?: return null
        val visible = Rect()
        if (!view.getLocalVisibleRect(visible) || !visible.contains(point.x.toInt(),point.y.toInt())) return null
        val location = IntArray(2)
        view.getLocationOnScreen(location)
        return Projection(view.width,view.height,location[0]+point.x,location[1]+point.y)
    }
    fun stable(orientation: Int): Projection {
        val until = SystemClock.elapsedRealtime() + 12000
        var last: Projection? = null
        var repeats = 0
        do {
            val next = main { projection(orientation) }
            if (next != null && last?.same(next) == true) {
                if (++repeats == 3) return next
            } else repeats = 0
            last = next
            SystemClock.sleep(80)
        } while (SystemClock.elapsedRealtime() < until)
        error("A00 projection not stable in orientation $orientation")
    }
    fun awaitTools(shown: Boolean) {
        // Compose exposes virtual children that are not always found by platform text search.
        fun visible(node: AccessibilityNodeInfo?): Boolean {
            if (node == null || node.packageName != inst.targetContext.packageName) return false
            if (node.isVisibleToUser && node.contentDescription?.toString() == "返回书架") return true
            repeat(node.childCount) { if (visible(node.getChild(it))) return true }
            return false
        }
        val until = SystemClock.elapsedRealtime() + 2000
        do {
            val root = inst.uiAutomation.rootInActiveWindow
            if (root != null && root.packageName == inst.targetContext.packageName) {
                val present = visible(root)
                if (present == shown) return
            }
            SystemClock.sleep(40)
        } while (SystemClock.elapsedRealtime() < until)
        error("A00 toolbar state mismatch: expected visible=$shown")
    }
    fun verify(orientation: Int): Projection {
        val base = stable(orientation)
        awaitTools(false)
        for (shown in listOf(true,false)) {
            main { check(requireNotNull(paper(requireNotNull(resumed()).window.decorView)).performClick()) }
            awaitTools(shown)
            val after = stable(orientation)
            awaitTools(shown)
            check(base.same(after)) { "A00 toolbar displaced document" }
        }
        log("rotation_orientation=$orientation page=42 zoom=2.5 anchor_x=0.74 anchor_y=0.42 " +
            "width=${base.width} height=${base.height} formula_screen_x=${base.x} formula_screen_y=${base.y} toolbar_stable=true")
        return base
    }
    fun request(value: Int) {
        val until = SystemClock.elapsedRealtime() + 12000
        do {
            if (main { resumed()?.apply { requestedOrientation = value } != null }) return
            SystemClock.sleep(50)
        } while (SystemClock.elapsedRealtime() < until)
        error("A00 reader not resumed for orientation request")
    }
    val initial = verify(Configuration.ORIENTATION_PORTRAIT)
    try {
        request(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE)
        verify(Configuration.ORIENTATION_LANDSCAPE)
        request(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT)
        check(initial.same(verify(Configuration.ORIENTATION_PORTRAIT))) { "A00 rotation displaced document" }
    } finally {
        request(original)
    }
}
