package cn.yuegou.app

import android.app.Activity
import android.app.Instrumentation
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.FrameMetrics
import android.view.InputDevice
import android.view.MotionEvent
import android.view.Window
import cn.yuegou.engine.PdfGestureTrace
import cn.yuegou.engine.PdfView
import java.util.concurrent.FutureTask
import kotlin.math.abs
import kotlin.math.ceil

private data class WindowFrame(val vsync: Long, val duration: Long, val missedReports: Int)

/** Called only after HandsetProbe verifies the synthetic A00-paper.pdf, fit to width on page 1. */
internal fun runHandsetGestures(
    inst: Instrumentation, page: Activity, view: PdfView, probe: HandsetDiagnostics, run: Int,
    report: (String) -> Unit
) {
    fun <T> ui(action: () -> T): T {
        val task = FutureTask<T> {
            check(view.isShown && view.hasWindowFocus() && view.rootView === page.window.decorView)
            action()
        }
        inst.runOnMainSync(task)
        return task.get()
    }
    val initial = ui {
        check(view.pageCount == 68 && view.onFirstPaint == null)
        val pos = requireNotNull(view.captureViewport())
        val origin = requireNotNull(view.pageToScreen(1, 0f, 0f))
        val corner = requireNotNull(view.pageToScreen(1, 1f, 1f))
        check(pos.page == 1 && pos.zoom == 1.0 && abs(origin.x) < 1 && abs(origin.y) < 1 &&
            abs(corner.x - view.width) < 1 && abs(corner.y - view.width * 792f / 612f) < 2)
        pos
    }
    val w = initial.viewWidth.toFloat()
    val h = initial.viewHeight.toFloat()
    val refresh = ui { requireNotNull(view.display).refreshRate.toDouble() }
    check(refresh > 0 && w > 0 && h > 0)
    report("gestures size=${w.toInt()}x${h.toInt()} display_hz=$refresh start=fit_width_page1")

    // Local coordinates only: dispatch to the real gesture detectors, never to another window.
    val props = Array(2) { i -> MotionEvent.PointerProperties().apply {
        id = i
        toolType = MotionEvent.TOOL_TYPE_FINGER
    } }
    val coords = Array(2) { MotionEvent.PointerCoords().apply { pressure = 1f; size = .1f } }
    fun gesture(dx: Float = 0f, dy: Float = 0f, from: Float = 0f, to: Float = 0f, fast: Boolean = false): PdfGestureTrace {
        val pinch = from != 0f
        val steps = if (pinch) 20 else 12
        val down = SystemClock.uptimeMillis()
        fun send(action: Int, fraction: Float, count: Int) = ui {
            check(view.width == initial.viewWidth && view.height == initial.viewHeight)
            val radius = (from + fraction * (to - from)) * minOf(w, h)
            coords[0].x = w * (.5f + dx * (fraction - .5f)) - radius
            coords[0].y = h * (.5f + dy * (fraction - .5f))
            coords[1].x = w / 2 + radius
            coords[1].y = h / 2
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, count, props,
                coords, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
            try { check(view.dispatchTouchEvent(event)) } finally { event.recycle() }
            view.gestureTrace
        }
        val second = 1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT
        send(MotionEvent.ACTION_DOWN, 0f, 1)
        if (pinch) send(MotionEvent.ACTION_POINTER_DOWN or second, 0f, 2)
        for (i in 1..steps) {
            SystemClock.sleep(9)
            send(MotionEvent.ACTION_MOVE, i.toFloat() / steps, if (pinch) 2 else 1)
        }
        if (pinch) send(MotionEvent.ACTION_POINTER_UP or second, 1f, 2)
        else if (!fast) {
            // Stop the finger before lifting for the four boundary checks.
            SystemClock.sleep(65)
            send(MotionEvent.ACTION_MOVE, 1f, 1)
        }
        return checkNotNull(send(MotionEvent.ACTION_UP, 1f, 1))
    }

    fun edge(name: String, dx: Float, dy: Float, distance: () -> Float) {
        var attempts = 0
        while (ui(distance) > 1f && attempts < 55) {
            gesture(dx = dx, dy = dy)
            attempts++
        }
        val remaining = ui(distance)
        val pos = ui { requireNotNull(view.captureViewport()) }
        report("edge=$name swipes=$attempts page=${pos.page} zoom=${pos.zoom} x=${pos.x} y=${pos.y} outside_px=$remaining")
        // The bottom edge of page 1 can enter the viewport, not disappear above it.
        check(pos.page == 1 && pos.zoom == 8.0 && remaining <= 1f &&
            (name != "bottom" || remaining > -h))
    }

    val metricsThread = HandlerThread("A02-window").apply { start() }
    val frames = mutableListOf<WindowFrame>()
    val listener = Window.OnFrameMetricsAvailableListener { _, metrics, dropped ->
        frames += WindowFrame(metrics.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP),
            metrics.getMetric(FrameMetrics.TOTAL_DURATION), dropped)
    }
    val sections = mutableListOf<Triple<String, Long, Long>>()
    fun section(name: String, action: () -> Unit) {
        val start = System.nanoTime()
        action()
        sections += Triple(name, start, System.nanoTime())
    }

    var registered = false
    lateinit var lastSwipe: PdfGestureTrace
    var restoreNs: Long? = null
    try {
        ui { page.window.addOnFrameMetricsAvailableListener(listener, Handler(metricsThread.looper)) }
        registered = true
        section("pinch") {
            repeat(3) {
                gesture(from = .1f, to = .42f)
                gesture(from = .42f, to = .1f)
            }
            repeat(4) { gesture(from = .1f, to = .42f) }
        }
        check(ui { view.captureViewport()?.zoom } == 8.0) { "Maximum zoom not reached" }
        section("edges") {
            edge("left", .76f, 0f) { -requireNotNull(view.pageToScreen(1, 0f, 0f)).x }
            edge("right", -.76f, 0f) { requireNotNull(view.pageToScreen(1, 1f, 0f)).x - w }
            edge("top", 0f, .76f) { -requireNotNull(view.pageToScreen(1, 0f, 0f)).y }
            edge("bottom", 0f, -.76f) { requireNotNull(view.pageToScreen(1, 0f, 1f)).y - h }
        }
        for (attempt in 1..6) {
            gesture(from = .42f, to = .1f)
            val zoom = ui { requireNotNull(view.captureViewport()).zoom }
            report("pinch_in=$attempt zoom=$zoom")
            if (zoom == 1.0) break
        }
        check(ui { view.captureViewport()?.zoom } == 1.0) { "Pinching back to width failed" }
        var swipes = 0
        val pages = mutableSetOf<Int>()
        section("fast_scroll") {
            val until = SystemClock.uptimeMillis() + 30_000
            var dy = -.74f
            do {
                lastSwipe = gesture(dy = dy, fast = true)
                val current = ui { requireNotNull(view.captureViewport()).page }
                pages += current
                if (current >= 61) dy = .74f else if (current <= 4) dy = -.74f
                swipes++
            } while (SystemClock.uptimeMillis() < until)
        }
        report("scroll swipes=$swipes observed_pages=${pages.size} range=${pages.min()}..${pages.max()}")
        check(pages.size > 1)
        // The view seals this exact ACTION_UP on a matching commit, cancellation or hard timeout.
        while (ui { lastSwipe.sealNs == null }) SystemClock.sleep(25)
    } finally {
        inst.runOnMainSync {
            if (registered) page.window.removeOnFrameMetricsAvailableListener(listener)
            if (view.isAttachedToWindow) {
                restoreNs = System.nanoTime()
                view.restoreViewport(initial)
            }
        }
        metricsThread.quitSafely()
        metricsThread.join(3000)
        check(!metricsThread.isAlive)
    }

    with(lastSwipe) {
        report("run=$run hd_id=$id hd_status=${status.name.lowercase()} hd_up_ns=$upNs" +
            " hd_stable_ns=$stableNs hd_page=${this.page} hd_viewport=$viewport" +
            " hd_initial_missing=$initialMissing hd_missing=$missing hd_draw_ns=$drawNs" +
            " hd_commit_ns=$commitNs hd_seal_ns=$sealNs hd_restore_ns=$restoreNs" +
            " hd_draw_us=${drawNs?.let { (it - upNs) / 1000 }}" +
            " hd_us=${commitNs?.let { (it - upNs) / 1000 }}")
    }
    val pss = probe.samples().filter { it.first in sections.first().second until sections.last().third }
    for ((name, start, end) in sections) {
        val measured = frames.filter { it.vsync in start until end }
        val durations = measured.map { it.duration }.sorted()
        check(durations.isNotEmpty() && durations.first() >= 0) { "Missing frame metrics: $name" }
        val samples = pss.filter { it.first in start until end }.map { it.second }
        val seconds = (end - start) / 1e9
        val over = durations.count { it > 1e9 / refresh }
        report("phase=$name seconds=$seconds window_frames=${durations.size} observed_fps=${durations.size / seconds}" +
            " over_refresh_budget=$over over_percent=${over * 100.0 / durations.size} missed_reports=${measured.sumOf { it.missedReports }}" +
            " p95_ms=${durations[ceil(durations.size * .95).toInt() - 1] / 1e6} max_ms=${durations.last() / 1e6}" +
            " pss_count=${samples.size} sampled_peak_pss_kb=${samples.maxOrNull()}")
    }
    report("pss_period_ms=200 sampled_peak_pss_kb=${pss.maxOf { it.second }} pss_count=${pss.size}")
    check(pss.isNotEmpty() && pss.all { it.second > 0 })
    check(lastSwipe.status == PdfGestureTrace.Status.COMMITTED && lastSwipe.missing == 0 &&
        checkNotNull(lastSwipe.sealNs) <= checkNotNull(restoreNs)) { "Unverified HD frame: ${lastSwipe.status}" }
}
