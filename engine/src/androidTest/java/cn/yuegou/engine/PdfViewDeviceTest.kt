package cn.yuegou.engine

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.InputDevice
import android.view.MotionEvent
import kotlin.math.abs
import android.graphics.pdf.PdfDocument
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class PdfViewDeviceTest {
    @Test fun offCenterPinchAnchorsMarkerIncreasesSpacingAndFitRestoresPage() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        val file = File.createTempFile("pinch", ".pdf", ctx.cacheDir)
        val current = AtomicInteger()
        val focusX = 290
        val focusY = 95
        // 系统缩放识别器的最小指距按物理尺寸设置（AOSP 默认 27 mm），不是固定像素。
        // 同比扩大视口和触点，使手势跨过识别阈值后仍有足够的移动量用于验证缩放。
        val res = ctx.resources
        val spanId = res.getIdentifier("config_minScalingSpan", "dimen", "android")
        val minSpanPx = if (android.os.Build.VERSION.SDK_INT >= 29) {
            android.view.ViewConfiguration.get(ctx).scaledMinimumScalingSpan.toFloat()
        } else if (spanId != 0) res.getDimension(spanId) else res.displayMetrics.xdpi * 27f / 25.4f
        val units = kotlin.math.ceil(maxOf(minSpanPx, 4f * android.view.ViewConfiguration.get(ctx).scaledTouchSlop) / 90f).toInt().coerceAtLeast(1)
        lateinit var view: PdfView
        // 找出穿过焦点的水平截线上两个色块的中心，同时检查焦点本身仍落在红色标记上。
        fun awaitMarkers(check: (Int, Int) -> Boolean) {
            val end = SystemClock.uptimeMillis() + 8000
            var red = -1; var blue = -1; var anchored = false
            do {
                inst.runOnMainSync {
                    val image = Bitmap.createBitmap(400, 320, Bitmap.Config.ARGB_8888)
                    view.draw(Canvas(image).apply { scale(1f / units, 1f / units) })
                    val line = IntArray(400)
                    image.getPixels(line, 0, 400, 0, focusY, 400, 1)
                    val column = IntArray(320)
                    image.getPixels(column, 0, 1, focusX, 0, 1, 320)
                    image.recycle()
                    fun center(color: Int): Int {
                        val start = line.indexOfFirst { it == color }
                        return if (start == -1) -1 else (start + line.indexOfLast { it == color }) / 2
                    }
                    red = center(Color.RED); blue = center(Color.BLUE)
                    val cy = (column.indexOfFirst { it == Color.RED } + column.indexOfLast { it == Color.RED }) / 2
                    anchored = line[focusX] == Color.RED && abs(cy - focusY) <= 2
                }
                if (anchored && red >= 0 && blue >= 0 && check(red, blue)) return
                SystemClock.sleep(25)
            } while (SystemClock.uptimeMillis() < end)
            throw AssertionError("色块位置不符：red=$red blue=$blue anchored=$anchored")
        }
        try {
            val doc = PdfDocument()
            try {
                doc.finishPage(doc.startPage(PdfDocument.PageInfo.Builder(400, 320, 1).create()))
                val page = doc.startPage(PdfDocument.PageInfo.Builder(400, 320, 2).create())
                page.canvas.drawColor(Color.WHITE)
                val p = Paint().apply { color = Color.RED }
                page.canvas.drawRect(286f, 91f, 294f, 99f, p)
                p.color = Color.BLUE
                page.canvas.drawRect(300f, 91f, 308f, 99f, p)
                doc.finishPage(page); file.outputStream().use { doc.writeTo(it) }
            } finally { doc.close() }
            inst.runOnMainSync {
                view = PdfView(ctx); view.layout(0, 0, 400 * units, 320 * units); view.open(file, 2, current::set)
            }
            var initialGap = 0
            awaitMarkers { r, b -> initialGap = b - r; abs(r - focusX) <= 1 && abs(initialGap - 14) <= 1 }
            inst.runOnMainSync {
                val start = SystemClock.uptimeMillis(); var tick = start
                fun send(action: Int, radius: Int, pointers: Int) {
                    val props = Array(pointers) { i -> MotionEvent.PointerProperties().apply { id = i; toolType = MotionEvent.TOOL_TYPE_FINGER } }
                    val coords = Array(pointers) { i -> MotionEvent.PointerCoords().apply {
                        x = (focusX + if (i == 0) -radius else radius) * units.toFloat(); y = focusY * units.toFloat(); pressure = 1f; size = 1f
                    } }
                    val event = MotionEvent.obtain(start, tick, action, pointers, props, coords, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
                    try { view.dispatchTouchEvent(event) } finally { event.recycle() }; tick += 16
                }
                val second = 1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT
                send(MotionEvent.ACTION_DOWN, 12, 1)
                send(MotionEvent.ACTION_POINTER_DOWN or second, 12, 2)
                for (radius in 16..108 step 4) send(MotionEvent.ACTION_MOVE, radius, 2)
                send(MotionEvent.ACTION_POINTER_UP or second, 108, 2)
                send(MotionEvent.ACTION_UP, 108, 1)
            }
            awaitMarkers { r, b -> abs(r - focusX) <= 2 && b - r >= initialGap * 1.5 }
            assertEquals(2, current.get())
            inst.runOnMainSync { view.fit() }
            awaitMarkers { r, b -> abs(r - focusX) <= 1 && abs((b - r) - initialGap) <= 1 }
            assertEquals(2, current.get())
        } finally {
            inst.runOnMainSync { view.dispose() }; file.delete()
        }
    }

    @Test fun coldPagePreviewAndRapidScrollPinchSettleOnCorrectDocument() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        val first = File.createTempFile("rapid", ".pdf", ctx.cacheDir)
        val second = File.createTempFile("replacement", ".pdf", ctx.cacheDir)
        val colors = listOf(Color.RED, Color.BLUE, Color.GREEN, Color.MAGENTA, Color.CYAN, Color.YELLOW)
        val current = AtomicInteger()
        val previousReports = AtomicInteger()
        val res = ctx.resources
        val spanId = res.getIdentifier("config_minScalingSpan", "dimen", "android")
        val minSpan = if (android.os.Build.VERSION.SDK_INT >= 29) {
            android.view.ViewConfiguration.get(ctx).scaledMinimumScalingSpan.toFloat()
        } else if (spanId != 0) res.getDimension(spanId) else res.displayMetrics.xdpi * 27f / 25.4f
        val units = kotlin.math.ceil(maxOf(minSpan, 4f * android.view.ViewConfiguration.get(ctx).scaledTouchSlop) / 90f).toInt().coerceAtLeast(1)
        var view: PdfView? = null
        fun makePdf(file: File, pageColors: List<Int>) {
            val doc = PdfDocument()
            try {
                pageColors.forEachIndexed { i, color ->
                    val page = doc.startPage(PdfDocument.PageInfo.Builder(400, 900, i + 1).create())
                    page.canvas.drawColor(color)
                    doc.finishPage(page)
                }
                file.outputStream().use { doc.writeTo(it) }
            } finally { doc.close() }
        }
        // 用整个视口的多个采样点检测首个有效画面是否仍有白色空块，而非只等单块瓦片。
        fun samples(): List<Int> {
            val image = Bitmap.createBitmap(400, 320, Bitmap.Config.ARGB_8888)
            return try {
                view!!.draw(Canvas(image).apply { scale(1f / units, 1f / units) })
                listOf(40, 200, 360).flatMap { x -> listOf(40, 160, 280).map { y -> image.getPixel(x, y) } }
            } finally { image.recycle() }
        }
        fun awaitPage(color: Int, page: Int, checkFirstContent: Boolean = false) {
            val end = SystemClock.uptimeMillis() + 10000
            var frame = emptyList<Int>()
            var count = 0
            do {
                inst.runOnMainSync { frame = samples(); count = view!!.pageCount }
                if (count > 0 && current.get() == page) {
                    // 即使最终能修复，目标页显示期间也不能短暂绘制旧页面的内容。
                    if (color == Color.BLACK) {
                        assertTrue("新文档出现旧页颜色：$frame", frame.none { it in colors })
                    }
                    if (checkFirstContent && frame.any { it == color }) {
                        assertTrue("冷页首个有效画面应覆盖全部采样点：$frame", frame.all { it == color })
                    }
                    if (frame.all { it == color }) return
                }
                SystemClock.sleep(16)
            } while (SystemClock.uptimeMillis() < end)
            throw AssertionError("目标页未完整显示：page=$page current=${current.get()} pixels=$frame")
        }
        var gestureClock = 0L
        fun gesture(pinch: Boolean, reverse: Boolean = false) {
            // 连续合成手势必须保持事件时间单调递增，避免识别器收到时间倒退的事件。
            val start = maxOf(SystemClock.uptimeMillis(), gestureClock + 32)
            var tick = start
            fun send(action: Int, points: List<Pair<Int, Int>>) {
                val props = Array(points.size) { i -> MotionEvent.PointerProperties().apply { id = i; toolType = MotionEvent.TOOL_TYPE_FINGER } }
                val coords = Array(points.size) { i -> MotionEvent.PointerCoords().apply {
                    x = points[i].first * units.toFloat(); y = points[i].second * units.toFloat(); pressure = 1f; size = 1f
                } }
                val event = MotionEvent.obtain(start, tick, action, points.size, props, coords, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
                try { view!!.dispatchTouchEvent(event) } finally { event.recycle() }
                tick += 16
                gestureClock = tick
                samples() // 每次移动均触发绘制，制造进行中与待处理的渲染请求。
            }
            if (pinch) {
                val radii = if (reverse) (120 downTo 12 step 4) else (12..120 step 4)
                fun points(r: Int) = listOf(200 - r to 150, 200 + r to 150)
                val flag = 1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT
                send(MotionEvent.ACTION_DOWN, points(radii.first).take(1))
                send(MotionEvent.ACTION_POINTER_DOWN or flag, points(radii.first))
                for (r in radii) send(MotionEvent.ACTION_MOVE, points(r))
                send(MotionEvent.ACTION_POINTER_UP or flag, points(radii.last))
                send(MotionEvent.ACTION_UP, points(radii.last).take(1))
            } else {
                send(MotionEvent.ACTION_DOWN, listOf(200 to 300))
                for (y in 260 downTo 20 step 40) send(MotionEvent.ACTION_MOVE, listOf(200 to y))
                send(MotionEvent.ACTION_UP, listOf(200 to 20))
            }
        }
        try {
            makePdf(first, colors)
            makePdf(second, listOf(Color.BLACK, Color.GREEN))
            inst.runOnMainSync {
                view = PdfView(ctx).apply {
                    layout(0, 0, 400 * units, 320 * units)
                    open(first, 1) { current.set(it); previousReports.incrementAndGet() }
                }
            }
            awaitPage(colors[0], 1, checkFirstContent = true)
            inst.runOnMainSync {
                val initial = checkNotNull(view!!.captureViewport())
                val run = ReaderPerf.begin()
                try {
                    gesture(false)
                    val swipe = checkNotNull(view!!.gestureTrace)
                    view!!.restoreViewport(initial)
                    samples()
                    assertEquals(PdfGestureTrace.Status.CANCELLED, swipe.status)
                    assertTrue(swipe.commitNs == null && view!!.gestureTrace == null)
                } finally {
                    ReaderPerf.finish(run)
                }
                repeat(12) { gesture(false) }
                assertTrue("连续快速滑动应跨越多页", current.get() >= 3)
                view!!.jump(6)
            }
            awaitPage(colors[5], 6, checkFirstContent = true)
            inst.runOnMainSync {
                gesture(true)
                assertTrue("暖缓存放大后应有完整底图", samples().all { it == colors[5] })
                gesture(true, reverse = true)
                assertTrue("反向缩小后应有完整底图", samples().all { it == colors[5] })
            }
            awaitPage(colors[5], 6)
            inst.runOnMainSync { view!!.fit(); view!!.jump(6) }
            var oldReportCount = 0
            inst.runOnMainSync {
                // 同一主线程任务中切换文档，保证旧任务的回传不能在 open 前被处理。
                view!!.jump(3); samples(); gesture(true)
                oldReportCount = previousReports.get()
                current.set(0)
                view!!.open(second, 1, current::set)
            }
            awaitPage(Color.BLACK, 1, checkFirstContent = true)
            inst.runOnMainSync { assertEquals(2, view!!.pageCount); view!!.jump(2) }
            awaitPage(Color.GREEN, 2)
            assertEquals(oldReportCount, previousReports.get())
            inst.runOnMainSync { view!!.jump(1); samples(); view!!.dispose() }
            inst.waitForIdleSync()
            inst.runOnMainSync { assertEquals(0, view!!.pageCount); assertTrue(samples().all { it == Color.LTGRAY }) }
        } finally {
            inst.runOnMainSync { view?.dispose() }
            first.delete(); second.delete()
        }
    }

    @Test fun mixedSizePdfOpensAtRequestedPageAndRendersLastPageAfterResize() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        val file = File.createTempFile("reader", ".pdf", ctx.cacheDir)
        val colors = listOf(Color.BLUE, Color.RED, Color.GREEN)
        val current = AtomicInteger()
        lateinit var view: PdfView
        fun renders(expected: Int): Boolean {
            val deadline = SystemClock.uptimeMillis() + 8000
            while (SystemClock.uptimeMillis() < deadline) {
                var pixel = 0
                inst.runOnMainSync {
                    val image = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                    view.draw(Canvas(image)); pixel = image.getPixel(40, 40); image.recycle()
                }
                if (pixel == expected) return true
                SystemClock.sleep(25)
            }
            return false
        }
        try {
            val doc = PdfDocument()
            try {
                colors.forEachIndexed { i, color ->
                    val page = doc.startPage(PdfDocument.PageInfo.Builder(130, 65 + 65 * i, i + 1).create())
                    page.canvas.drawColor(color); doc.finishPage(page)
                }
                file.outputStream().use { doc.writeTo(it) }
            } finally { doc.close() }
            inst.runOnMainSync {
                view = PdfView(ctx); view.layout(0, 0, 400, 320); view.open(file, 2, current::set)
            }
            assertTrue("Requested page is painted", renders(Color.RED))
            assertEquals(2, current.get())
            inst.runOnMainSync { view.jump(3); view.layout(0, 0, 320, 480); view.fit() }
            assertTrue("Last page survives resize and fit", renders(Color.GREEN))
            assertEquals(3, current.get())
        } finally {
            inst.runOnMainSync { view.dispose() }; file.delete()
        }
    }
}
