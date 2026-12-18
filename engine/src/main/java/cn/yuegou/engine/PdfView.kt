package cn.yuegou.engine

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfRenderer
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.LruCache
import android.util.TypedValue
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewTreeObserver
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.OverScroller
import android.widget.Toast
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** 以页宽为单位累加各页高度；页间距使用屏幕像素，不随缩放变化。 */
internal class PdfLayout(ratios: DoubleArray, private val gap: Double) {
    private val prefix = DoubleArray(ratios.size + 1).also { p ->
        for (i in ratios.indices) p[i + 1] = p[i] + ratios[i]
    }
    val count get() = prefix.size - 1
    fun top(i: Int, w: Double) = prefix[i] * w + i * gap
    fun height(i: Int, w: Double) = (prefix[i + 1] - prefix[i]) * w
    /** 换算缩放后焦点在文档中的位置；若焦点落在页间距内，则保留它到页底的像素距离。 */
    fun rescalePoint(y: Double, from: Double, to: Double): Double {
        val i = pageAt(y, from)
        val offset = y - top(i, from)
        val h = height(i, from)
        return top(i, to) + min(offset, h) * (to / from) + max(0.0, offset - h)
    }
    fun pageAt(y: Double, w: Double): Int {
        var lo = 0
        var hi = count
        while (hi - lo > 1) {
            val mid = lo + (hi - lo) / 2
            if (top(mid, w) <= y) lo = mid else hi = mid
        }
        return lo
    }
}

/** Only a budgeted viewport is stored. Absolute tile rows can exceed Int even for a tiny window. */
internal data class PdfTileRange(val level: Int, val cols: IntRange, val rows: LongRange) {
    private val stride = cols.last - cols.first + 1
    val size get() = ((rows.last - rows.first + 1) * stride).toInt()

    fun slot(col: Int, row: Long): Int =
        if (col in cols && row in rows) (row - rows.first).toInt() * stride + (col - cols.first) else -1

    fun covers(other: PdfTileRange) = level == other.level &&
        other.cols.first in cols && other.cols.last in cols && other.rows.first in rows && other.rows.last in rows
}

/** 仅屏幕合成使用，不进入渲染缓存、批注或交付文件。 */
data class PdfDisplayStyle(
    val desk: Int = 0xffcccccc.toInt(), val loadingText: Int = 0xff444444.toInt(),
    val selectionHandle: Int = 0xff4954b8.toInt(), val pageOverlay: Int = 0,
    val pageTones: PdfPageTones? = null,
)

/** Change luminance between paper and ink while retaining chroma differences for charts. */
data class PdfPageTones(val paper: Int, val ink: Int) {
    internal fun matrix(): FloatArray {
        val luma = floatArrayOf(.299f, .587f, .114f)
        val chroma = .65f
        val result = FloatArray(20)
        for (channel in 0..2) {
            val shift = 16 - 8 * channel
            val black = (ink ushr shift) and 255
            val white = (paper ushr shift) and 255
            // out = black + (white - black) * Y/255 + chroma * (input - Y)
            val slope = (white - black) / 255f - chroma
            for (source in 0..2) result[5 * channel + source] = slope * luma[source]
            result[5 * channel + channel] += chroma
            result[5 * channel + 4] = black.toFloat()
        }
        result[18] = 1f // retain alpha
        return result
    }
}

/** 所有公开方法均在主线程调用。宿主永久离开阅读器时须调用 dispose() 释放资源。 */
class PdfView @JvmOverloads constructor(context: Context, budget: PdfRenderBudget = PdfRenderBudget.single()) : FrameLayout(context) {
    var pageCount = 0
        private set
    private val density = resources.displayMetrics.density
    private val ui = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    // 仅渲染线程访问 PdfRenderer；主线程一次只派发一个位图任务，不积压已过期的视口请求。
    private var renderer: PdfRenderer? = null
    private var rendererReady = false
    private var gestureSerial = 0L
    /** Read on ACTION_UP; retain this instance to inspect that gesture even after cancellation. */
    var gestureTrace: PdfGestureTrace? = null
        private set
    private val beforeHdFrame: ViewTreeObserver.OnPreDrawListener = ViewTreeObserver.OnPreDrawListener {
        val trace = gestureTrace
        if (Build.VERSION.SDK_INT >= 29 && trace != null && isHardwareAccelerated && isShown) {
            // computeScroll can finish in draw, *after* pre-draw. Bind the callback to this exact frame.
            val frame = trace.beginFrame()
            val id = generation
            viewTreeObserver.registerFrameCommitCallback {
                if (id == generation && gestureTrace === trace && !detached && isShown) {
                    trace.commit(viewportVersion, frame, System.nanoTime())
                    if (trace.sealNs != null) resetGesture()
                }
            }
        }
        true
    }

    private val expireGesture: Runnable = object : Runnable {
        override fun run() {
            val trace = gestureTrace ?: return
            if (trace.expire(System.nanoTime())) resetGesture() else ui.postDelayed(this, 1)
        }
    }

    private fun resetGesture() {
        val trace = gestureTrace ?: return
        trace.cancel(System.nanoTime())
        if (trace.canCommit && viewTreeObserver.isAlive) viewTreeObserver.removeOnPreDrawListener(beforeHdFrame)
        ui.removeCallbacks(expireGesture)
        gestureTrace = null
    }
    @Volatile private var generation = 0L
    private var disposed = false
    private var detached = false
    private var pdfLayout: PdfLayout? = null
    private var failed = mutableSetOf<Int>()
    private val failedPrefetch = mutableSetOf<Int>()
    private val failedDetail = mutableMapOf<Int, MutableSet<Int>>()
    private var openingPage: Int? = null
    private var requested = 1
    private var lastReported = 0
    private var report: ((Int) -> Unit)? = null
    private var originalRatios: DoubleArray? = null
    private var crop = PdfRegion.FULL
    private var ink = emptyMap<Int, List<NativeMark>>()
    private val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND; style = Paint.Style.STROKE }
    private var inkInput = emptyList<NativeMark>()
    private var markInput = emptyList<PdfMark>()
    fun setInk(strokes: List<NativeMark>) {
        if (strokes === inkInput) return
        inkInput = strokes
        ink = strokes.groupBy { it.page }
        invalidate()
    }
    private var marks = emptyMap<Int, List<PdfMark>>()
    private var wholePage = false
    private var fitWidth = true
    private var diskCache: PdfDiskCache? = null
    private var constrained = context.getSystemService(android.app.ActivityManager::class.java).isLowRamDevice
    var onViewportChanged: ((ReaderViewport, PdfRegion) -> Unit)? = null
    /** 返回实际页码与未裁边原页归一化坐标；页间距不回调。 */
    var onShowTools: (() -> Unit)? = null
    var onFirstPaint: (() -> Unit)? = null
    var onPageTap: ((Int, Float, Float) -> Unit)? = null
    var onPageLongPress: ((Int, Float, Float) -> Unit)? = null
    var onReaderMotion: (() -> Unit)? = null
    var onSelectionChanged: ((ContentSelection?) -> Unit)? = null
    private var parsed: ContentPage? = null
    private var selection: ContentSelection? = null
    private var fixedGlyph: Glyph? = null
    private var dragOffsetX = 0f
    private var dragOffsetY = 0f
    private var pendingAnchor: ReaderViewport? = null
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var zoom = 1.0
    private var x = 0.0
    private var y = 0.0
    private val paperWidth get() = max(1.0, (width * zoom).roundToInt().toDouble())
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 16 * density; color = Color.DKGRAY }
    private val paper = Paint().apply { color = Color.WHITE }
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val markPaint = Paint()
    private val pageOverlay = Paint()
    private var displayStyle = PdfDisplayStyle()
    fun setDisplayStyle(style: PdfDisplayStyle) {
        if (displayStyle == style) return
        displayStyle = style
        pageOverlay.color = style.pageOverlay
        paper.color = style.pageTones?.paper ?: Color.WHITE
        text.color = style.pageTones?.ink ?: Color.DKGRAY
        bitmapPaint.colorFilter = style.pageTones?.let { android.graphics.ColorMatrixColorFilter(it.matrix()) }
        loading.setTextColor(style.loadingText)
        invalidate()
    }
    private val dest = RectF()
    private val loading = LoadingOverlay(context)

    private data class RasterSize(val width: Int, val height: Int) {
        val bytes: Int get() = width * height * 4
    }
    private data class Cell(val col: Int, val row: Long)
    private data class VisiblePage(val index: Int, val top: Double, val height: Double)
    private data class DetailTarget(val range: PdfTileRange, val rasterHeight: Long)
    private class DetailGroup(val range: PdfTileRange) {
        val level get() = range.level
        private val cells = arrayOfNulls<Bitmap>(range.size)
        var bytes = 0
        operator fun get(col: Int, row: Long) = cells.getOrNull(range.slot(col, row))
        fun add(col: Int, row: Long, bmp: Bitmap) {
            val slot = range.slot(col, row)
            cells[slot]?.let { bytes -= it.allocationByteCount }
            cells[slot] = bmp
            bytes += bmp.allocationByteCount
        }
    }
    private val previewBudget = budget.previews
    // 两份独立上限：已发布的高清组，以及当前正在拼装的一组；新组按格覆盖旧组。
    private val groupBudget = budget.group
    private val previews = object : LruCache<Int, Bitmap>(previewBudget) {
        override fun sizeOf(key: Int, value: Bitmap) = value.allocationByteCount
    }
    private val detail = object : LruCache<Int, DetailGroup>(groupBudget) {
        override fun sizeOf(key: Int, value: DetailGroup) = value.bytes
    }
    private var staging: Pair<Int, DetailGroup>? = null

    private class Viewport(
        val version: Long,
        val pages: List<VisiblePage>,
        val visiblePreviews: Map<Int, RasterSize>,
        val adjacent: Map<Int, RasterSize>,
    ) {
        var detailTargets: Map<Int, DetailTarget>? = null
    }
    @Volatile private var viewportVersion = 0L
    private var viewport: Viewport? = null
    private var direction = 1
    private var touching = false
    private var multiTouch = false
    private val scroller = OverScroller(context)
    private var flinging = false
    private var flingX = 0.0
    private var flingY = 0.0
    private val moving get() = touching || flinging

    private data class RenderTask(
        val document: Long,
        val viewport: Long,
        val page: Int,
        val size: RasterSize,
        val level: Int = 0,
        val cell: Cell? = null,
        val prefetch: Boolean = false,
        val region: PdfRegion,
    )
    private var inFlight: RenderTask? = null
    private var pendingMeasurement: (() -> Unit)? = null
    private var wakeScheduled = false
    private val wakePrefetch = Runnable {
        wakeScheduled = false
        if (!disposed && !detached) viewportChanged()
    }
    private var trimRegistration: java.io.Closeable? = null

    private fun trim() {
        val visible = currentViewport()?.pages?.mapTo(hashSetOf()) { it.index }.orEmpty()
        for (page in previews.snapshot().keys) if (page !in visible) previews.remove(page)
        for (page in detail.snapshot().keys) if (page !in visible) detail.remove(page)
        if (staging?.first !in visible) staging = null
        viewportChanged()
    }

    init {
        setWillNotDraw(false)
        addView(loading, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    fun open(file: File, page: Int, onPage: (Int) -> Unit) = open(file, page, null, onPage)

    /** 后台调用 fdOpener；每次须返回新的可随机访问描述符，所有权转交给阅读器。 */
    fun open(file: File, page: Int, fdOpener: (() -> ParcelFileDescriptor)?, onPage: (Int) -> Unit) =
        open(file, page, fdOpener, null, 0, onPage)

    fun open(file: File, page: Int, fdOpener: (() -> ParcelFileDescriptor)?, cache: PdfDiskCache?,
             pages: Int, onPage: (Int) -> Unit) {
        check(!disposed)
        val id = ++generation
        rendererReady = false
        pendingMeasurement = null
        resetGesture()
        diskCache = cache
        pendingAnchor = null; setSelection(null,null)
        stopFling()
        touching = false
        requested = page
        pdfLayout = null
        originalRatios = null
        lastReported = 0
        pageCount = 0
        report = onPage
        openingPage = null
        loading.show("正在打开 PDF", animate = true)
        clearRasterState()
        fitWidth = !wholePage
        zoom = 1.0; x = 0.0; y = 0.0; direction = 1
        viewportChanged()
        val region = crop
        // Decode speculatively. Publication waits for the final version check in fdOpener.
        val warm = if (page in 1..pages && cache != null) java.util.concurrent.CompletableFuture.supplyAsync {
            val ratios = ReaderPerf.stage("index") { cache.ratios(pages) ?: cache.ratios(pages, partial = true) }
            ReaderPerf.count(if (ratios == null) "index_miss" else "index_hit")
            if (ratios == null || ratios[page-1] == 0.0) {
                ReaderPerf.count("preview_miss")
                return@supplyAsync ratios?.let { it to null }
            }
            val size = previewSize(ratios[page - 1] * region.height / region.width)
            val bitmap = ReaderPerf.stage("preview") { cache.preview(page - 1, region, size.width, size.height) }
            ReaderPerf.count(if (bitmap == null) "preview_miss" else "preview_hit")
            ratios to bitmap
        } else null
        worker.execute {
            closeRenderer()
            if (id != generation) return@execute
            try {
                val fd = ReaderPerf.stage("descriptor") {
                    fdOpener?.invoke() ?: ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                }
                warm?.thenAccept { hit ->
                    val bitmap = hit?.second ?: return@thenAccept
                    // Snapshot partial indices before the worker fills in unknown pages.
                    val snapshot = hit.first
                    val provisional = DoubleArray(snapshot.size) { snapshot[it].takeIf { r -> r > 0 } ?: snapshot[page-1] }
                    ui.post {
                        if (generation != id || rendererReady || region != crop || requested != page) return@post
                        previews.put(page - 1, bitmap)
                        installLayout(provisional)
                    }
                }
                val doc = try { ReaderPerf.stage("parse") { PdfRenderer(fd) } } catch (e: Throwable) { fd.close(); throw e }
                renderer = doc
                if (warm != null) check(pages == doc.pageCount)
                val cached = warm?.get()?.takeIf { it.first.size == doc.pageCount }
                val ratios = cached?.first?.copyOf() ?: DoubleArray(doc.pageCount)
                require(ratios.isNotEmpty())
                val errors = mutableSetOf<Int>()
                // Publish the opening spread first; exact dimensions of distant pages can
                // be read between raster jobs. The working array stays on the render thread.
                val target = (page - 1).coerceIn(ratios.indices)
                val initial = maxOf(0, target - 2)..minOf(ratios.lastIndex, target + 2)
                var measured = false
                if (warm == null) ReaderPerf.count("index_bypass")
                ReaderPerf.stage("index") {
                    for (i in initial) {
                        if (generation != id) return@execute
                        if (ratios[i] > 0) continue
                        ratios[i] = measurePage(doc, i, errors)
                        measured = true
                    }
                }
                // An early exit must not discard exact dimensions for the opening spread.
                // Zero slots remain unknown and are never used to position the viewport.
                val unfinished = ratios.any { it == 0.0 }
                val provisional = DoubleArray(ratios.size) { i -> ratios[i].takeIf { it > 0 } ?: ratios[target] }
                ui.post { if (id == generation) {
                    rendererReady = true
                    if (region == crop) cached?.second?.let { previews.put(target, it) }
                    failed = errors.toMutableSet()
                    if (pdfLayout == null || measured) installLayout(provisional) else viewportChanged()
                    if (unfinished) pendingMeasurement = { measureRemaining(id, ratios, errors, 0, cache) }
                } }
                if (measured && errors.isEmpty()) cache?.saveRatios(ratios, partial = unfinished)
            } catch (e: Exception) {
                closeRenderer()
                ui.post { if (generation == id) {
                    ++generation
                    rendererReady = false
                    clearRasterState()
                    pdfLayout = null; originalRatios = null; pageCount = 0
                    viewportChanged()
                    ReaderPerf.count("open_failed")
                    loading.show(if (e is SecurityException) "此 PDF 需要密码，当前版本暂不支持打开" else "无法打开此 PDF")
                } }
            }
        }
    }

    private fun installLayout(ratios: DoubleArray) {
        val saved = pendingAnchor ?: captureViewport()
        originalRatios = ratios
        pdfLayout = croppedLayout(ratios)
        pageCount = ratios.size
        if (requested !in 1..pageCount) { invalidPage(); requested = 1 }
        openingPage = requested - 1
        pendingAnchor = null
        if (saved != null && saved.page in 1..pageCount) restoreViewport(saved) else jump(requested)
    }

    private fun measurePage(doc: PdfRenderer, index: Int, errors: MutableSet<Int>): Double = try {
        doc.openPage(index).use { p ->
            require(p.width > 0 && p.height > 0)
            p.height.toDouble() / p.width
        }
    } catch (_: Exception) { errors.add(index); 1.0 }

    private fun measureRemaining(id: Long, ratios: DoubleArray, errors: MutableSet<Int>, offset: Int,
                                 cache: PdfDiskCache?) {
        val planned = viewportVersion
        val front = visiblePageNumbers().first - 1
        worker.execute {
            val doc = renderer ?: return@execute
            // A jump during memory pressure can land on an as-yet provisional page.
            if (front in ratios.indices && ratios[front] == 0.0 && generation == id &&
                planned == viewportVersion && ReaderMemory.prefetchAllowed) {
                val ratio = measurePage(doc,front,errors)
                ratios[front] = ratio
                val failedPage = front in errors
                ui.post {
                    if (generation != id) return@post
                    val previous = originalRatios ?: return@post
                    val anchor = captureViewport()
                    if (failedPage) failed.add(front)
                    if (previous[front] != ratio) {
                        previous[front] = ratio
                        detail.remove(front)
                        if (staging?.first == front) staging = null
                        pdfLayout = croppedLayout(previous)
                        if (anchor != null) restoreViewport(anchor,refitPage = anchor.page == front + 1)
                    }
                    pendingMeasurement = { measureRemaining(id, ratios, errors, offset, cache) }
                    viewportChanged()
                }
                return@execute
            }
            val end = minOf(offset + 16, ratios.size)
            for (i in offset until end) {
                if (generation != id) return@execute
                if (planned != viewportVersion || !ReaderMemory.prefetchAllowed) {
                    ui.post {
                        if (generation == id) {
                            pendingMeasurement = { measureRemaining(id, ratios, errors, i, cache) }
                            postInvalidateOnAnimation()
                        }
                    }
                    return@execute
                }
                if (ratios[i] == 0.0) ratios[i] = measurePage(doc, i, errors)
            }
            if (end == ratios.size && generation == id && errors.isEmpty()) cache?.saveRatios(ratios)
            ui.post {
                if (generation != id) return@post
                if (end < ratios.size) {
                    pendingMeasurement = { measureRemaining(id, ratios, errors, end, cache) }
                    currentViewport()?.let(::pump)
                } else if (originalRatios?.contentEquals(ratios) != true || errors.isNotEmpty()) {
                    val anchor = captureViewport()
                    val previousRatios = originalRatios
                    for (i in ratios.indices) if (previousRatios?.get(i) != ratios[i]) {
                        detail.remove(i)
                        if (staging?.first == i) staging = null
                    }
                    originalRatios = ratios
                    pdfLayout = croppedLayout(ratios)
                    failed.addAll(errors)
                    if (anchor != null) {
                        val changed = previousRatios?.get(anchor.page - 1) != ratios[anchor.page - 1]
                        restoreViewport(anchor, refitPage = changed)
                    } else jump(requested)
                }
            }
        }
    }

    private fun closeRenderer() { renderer?.close(); renderer = null }
    private fun invalidPage() { Toast.makeText(context, "请输入 1 至 $pageCount 之间的页码", Toast.LENGTH_SHORT).show() }

    fun jump(page: Int) {
        val m = pdfLayout ?: run { requested = page; return }
        if (page !in 1..pageCount) { invalidPage(); return }
        stopFling()
        requested = page
        if (openingPage != null) openingPage = page - 1
        if (wholePage && width > 0 && height > 0) {
            zoom = fittedWidth(width, height, m.height(page - 1, 1.0)) / width
        }
        val nextY = m.top(page - 1, paperWidth)
        if (nextY != y) direction = if (nextY > y) 1 else -1
        y = nextY
        update()
    }

    private fun croppedLayout(ratios: DoubleArray) = PdfLayout(
        DoubleArray(ratios.size) { ratios[it] * crop.height / crop.width }, 8.0 * density)

    /** 文档所有页共用裁边框。只改变显示；可在 open 之前配置。 */
    fun setCrop(region: PdfRegion) {
        require(region.width >= .01f && region.height >= .01f) { "裁边至少保留原页宽高的 1%" }
        if (region == crop) return
        val saved = captureViewport()
        crop = region
        val ratios = originalRatios ?: return
        pdfLayout = croppedLayout(ratios)
        // 在途任务仍由同一工作线程顺序完成，但不再拥有发布权。
        val brokenPages = failed.toMutableSet()
        val active = inFlight
        clearRasterState(); failed = brokenPages; inFlight = active
        if (saved != null) restoreViewport(saved) else jump(requested)
    }

    /** Local View pixels to uncropped, rotated page. Margins and page gaps are not hits. */
    fun screenToPage(sx: Float, sy: Float): PagePoint? {
        val m = pdfLayout ?: return null
        if (sx !in 0f..width.toFloat() || sy !in 0f..height.toFloat()) return null
        val i = m.pageAt(y + sy, paperWidth)
        val u = ((x + sx) / paperWidth).toFloat()
        val v = ((y + sy - m.top(i, paperWidth)) / m.height(i, paperWidth)).toFloat()
        return if (u in 0f..1f && v in 0f..1f) PagePoint(i + 1, crop.originalX(u), crop.originalY(v)) else null
    }

    val projectionVersion: Long get() = viewportVersion

    /** Only pages whose paper intersects the visible area, excluding the gaps. */
    fun visiblePageNumbers(): IntRange {
        val m = pdfLayout ?: return IntRange.EMPTY
        if (height <= 0 || width <= 0) return IntRange.EMPTY
        val w = paperWidth
        var first = m.pageAt(y, w)
        if (m.top(first,w) + m.height(first,w) <= y) first++
        var last = m.pageAt(y + height, w)
        if (m.top(last,w) >= y + height) last--
        return (first+1)..(last+1)
    }

    /** Pan to the target at the current scale. Keep the first line near the upper third. */
    fun reveal(page: Int, target: ContentRect?) {
        val m = pdfLayout ?: return
        if (page !in 1..m.count) return
        if (target == null) { jump(page); return }
        stopFling()
        val w = paperWidth
        val left = crop.localX(target.left) * w
        val right = crop.localX(target.right) * w
        x = if (right-left > width) left else (left+right-width)/2
        y = m.top(page-1,w) + max(0.0, crop.localY((target.top+target.bottom)/2) * m.height(page-1,w) - height * .35)
        update()
    }

    /** Does not clamp; offscreen original points stay offscreen. */
    fun pageToScreen(page: Int, u: Float, v: Float): android.graphics.PointF? {
        val m = pdfLayout ?: return null
        if (page !in 1..m.count) return null
        return android.graphics.PointF((crop.localX(u) * paperWidth - x).toFloat(),
            (m.top(page-1, paperWidth) - y + crop.localY(v) * m.height(page-1, paperWidth)).toFloat())
    }

    private fun anchor(w: Double, viewWidth: Int, viewHeight: Int = height): ReaderViewport? {
        val m = pdfLayout ?: return null
        val i = m.pageAt(y, w)
        return ReaderViewport(i + 1, crop.originalX(((x + viewWidth / 2.0) / w).toFloat().coerceIn(0f,1f)),
            crop.originalY(((y - m.top(i,w)) / m.height(i,w)).toFloat().coerceIn(0f,1f)), zoom, wholePage,
            max(0.0, y - m.top(i,w) - m.height(i,w)), viewWidth, viewHeight, fitWidth)
    }
    fun captureViewport(): ReaderViewport? = anchor(paperWidth, width)
    fun restoreViewport(value: ReaderViewport) = restoreViewport(value, refitPage = false)
    private fun restoreViewport(value: ReaderViewport, refitPage: Boolean) {
        val m = pdfLayout
        if (m == null || width == 0 || height == 0) { pendingAnchor = value; return }
        if (value.page !in 1..m.count) return
        stopFling()
        val i = value.page - 1
        wholePage = value.fitWholePage
        fitWidth = value.fitWidth && !wholePage
        val resized = value.viewWidth != width || value.viewHeight != height
        zoom = when {
            wholePage && (resized || refitPage) -> fittedWidth(width,height,m.height(i,1.0))/width
            wholePage -> value.zoom
            fitWidth -> 1.0
            else -> value.zoom.coerceAtMost(8.0)
        }
        x = crop.localX(value.x) * paperWidth - width / 2.0
        y = m.top(i,paperWidth) + crop.localY(value.y).coerceIn(0f,1f) * m.height(i,paperWidth) + value.gapAfterPagePx
        update()
    }

    /** Initial long-press hit in normalized original-page coordinates; allow up to 8 screen dp. */
    fun selectAtTouch(content: ContentPage, x: Float, y: Float): ContentSelection? {
        val layout = pdfLayout ?: return null
        if (content.page !in 1..layout.count || width <= 0 || height <= 0) return null
        return content.touchSelection(x, y, (paperWidth / crop.width).toFloat(),
            (layout.height(content.page - 1, paperWidth) / crop.height).toFloat(), 8f * density, crop)
    }

    /** Programmatic changes do not re-emit onSelectionChanged. Pass null/null to clear. */
    fun setSelection(page: ContentPage?, selection: ContentSelection?) {
        require(selection == null || selection.page == page?.page)
        if (parsed === page && this.selection == selection) return
        parsed = page; this.selection = selection
        fixedGlyph = null
        invalidate()
    }

    /** Visible selection bounds in View pixels, excluding handles. */
    fun selectionBounds(): RectF? {
        val s = selection ?: return null
        val bounds = RectF()
        for (r in s.rects) {
            val a = pageToScreen(s.page,max(r.left,crop.left),max(r.top,crop.top)) ?: return null
            val b = pageToScreen(s.page,min(r.right,crop.right),min(r.bottom,crop.bottom)) ?: return null
            val box = RectF(a.x,a.y,b.x,b.y)
            if (box.intersect(0f,0f,width.toFloat(),height.toFloat())) bounds.union(box)
        }
        return bounds.takeUnless { it.isEmpty }
    }

    fun setMarks(value: List<PdfMark>) {
        if (value === markInput) return
        markInput = value
        marks = value.groupBy { it.page }
        invalidate()
    }
    fun fitPage() { wholePage = true; fitWidth = false; jump(lastReported.takeIf { it > 0 } ?: requested) }

    fun fit() {
        wholePage = false; fitWidth = true
        val m = pdfLayout ?: return
        stopFling()
        val w = paperWidth
        val i = m.pageAt(y, w)
        val offset = (y - m.top(i, w)) / w
        zoom = 1.0; x = 0.0; y = m.top(i, paperWidth) + min(offset * paperWidth, m.height(i, paperWidth))
        update()
    }

    private fun maxY(m: PdfLayout, w: Double): Double {
        // 末页即使不足一屏，也要允许其页首滚动到视口顶部，以便准确跳页。
        val last = m.count - 1
        return m.top(last, w) + max(0.0, m.height(last, w) - height)
    }

    private fun update() {
        val m = pdfLayout ?: return
        val w = paperWidth
        x = if (w < width) (w - width) / 2 else x.coerceIn(0.0, w - width)
        y = y.coerceIn(0.0, maxY(m, w))
        val page = m.pageAt(y, w) + 1
        viewportChanged()
        if (lastReported != page) { lastReported = page; report?.invoke(page) }
        if (width > 0 && height > 0 && page - 1 !in failed) captureViewport()?.let { onViewportChanged?.invoke(it, crop) }
    }

    private fun viewportChanged() {
        viewportVersion++
        viewport = null
        gestureTrace?.let { trace ->
            if (!moving) {
                val first = visiblePageNumbers().firstOrNull()
                if (first != null) trace.settle(viewportVersion, first, System.nanoTime())
                if (first == null || trace.sealNs != null) resetGesture()
            }
        }
        postInvalidateOnAnimation()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (pdfLayout == null || w <= 0 || h <= 0) return
        stopFling()
        pendingAnchor?.let { pendingAnchor = null; restoreViewport(it); return }
        if (oldw <= 0 || oldh <= 0) { jump(requested); return }
        val before = max(1.0, (oldw * zoom).roundToInt().toDouble())
        anchor(before, oldw, oldh)?.let(::restoreViewport)
    }

    private var fx = 0f
    private var fy = 0f
    private val pinch = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(d: ScaleGestureDetector): Boolean { onReaderMotion?.invoke(); fx = d.focusX; fy = d.focusY; return true }
        override fun onScale(d: ScaleGestureDetector): Boolean {
            val m = pdfLayout ?: return false
            val before = paperWidth
            wholePage = false; fitWidth = false
            zoom = (zoom * d.scaleFactor).coerceIn(min(1.0, zoom), 8.0)
            val ratio = paperWidth / before
            x = (x + fx) * ratio - d.focusX
            y = m.rescalePoint(y + fy, before, paperWidth) - d.focusY
            fx = d.focusX; fy = d.focusY
            update(); return true
        }
    }).apply { isQuickScaleEnabled = false }
    private val drag = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (!pinch.isInProgress && e2.pointerCount == 1) {
                if (dy != 0f) direction = if (dy > 0f) 1 else -1
                onReaderMotion?.invoke()
                x += dx; y += dy; update()
            }
            return true
        }
        override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
            val m = pdfLayout ?: return false
            if (multiTouch || pinch.isInProgress) return false
            val w = paperWidth
            val maxX = max(0.0, w - width)
            val bottom = maxY(m, w)
            val vx = if ((velocityX > 0 && x > 0) || (velocityX < 0 && x < maxX)) -velocityX.roundToInt() else 0
            // 横移主导时不把抬手噪声放大成纵向惯性跨页。
            val vy = if (abs(velocityY) < abs(velocityX) * 0.5f) 0
                else if ((velocityY > 0 && y > 0) || (velocityY < 0 && y < bottom)) -velocityY.roundToInt() else 0
            if (vx == 0 && vy == 0) return false
            if (vy != 0) direction = if (vy > 0) 1 else -1
            // 用相对像素坐标做惯性，整份超长文档的绝对位置仍保留 Double 精度。
            flingX = x; flingY = y
            scroller.fling(0, 0, vx, vy, flingBound(-x), flingBound(maxX - x), flingBound(-y), flingBound(bottom - y))
            flinging = true
            postInvalidateOnAnimation()
            return true
        }
        override fun onLongPress(e: MotionEvent) {
            val callback = onPageLongPress ?: return
            if (!multiTouch) screenToPage(e.x,e.y)?.let {
                performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                callback(it.page,it.x,it.y)
            }
        }
        override fun onSingleTapUp(e: MotionEvent): Boolean {
            if (multiTouch) return true
            screenToPage(e.x,e.y)?.let { onPageTap?.invoke(it.page,it.x,it.y) }
            superClick()
            return true
        }
    })
    private fun flingBound(delta: Double) = delta.coerceIn(-1e9, 1e9).roundToInt()
    private fun stopFling() {
        // Explicit navigation/restoration is never the end of the measured fling.
        resetGesture()
        scroller.forceFinished(true)
        flinging = false
    }

    override fun computeScroll() {
        if (!flinging) return
        if (scroller.computeScrollOffset()) {
            x = flingX + scroller.currX; y = flingY + scroller.currY
        }
        if (scroller.isFinished) flinging = false
        update()
    }

    private data class Handle(val start: Boolean, val tip: android.graphics.PointF, val cx: Float, val cy: Float)
    private fun handles(): List<Handle> {
        val s = selection ?: return emptyList()
        return listOf(true,false).mapNotNull { start ->
            val r = (if (start) s.rects.firstOrNull() else s.rects.lastOrNull()) ?: return@mapNotNull null
            val u = if (start) r.left else r.right
            if (u !in crop.left..crop.right || r.bottom !in crop.top..crop.bottom) return@mapNotNull null
            val tip = pageToScreen(s.page,u,r.bottom) ?: return@mapNotNull null
            if (tip.x !in 0f..width.toFloat() || tip.y !in 0f..height.toFloat()) return@mapNotNull null
            Handle(start,tip,(tip.x + (if (start) -8 else 8)*density).coerceIn(0f,width.toFloat()),
                (tip.y + 9*density).coerceIn(0f,height.toFloat()))
        }
    }
    private fun startHandleDrag(e: MotionEvent): Boolean {
        val s = selection ?: return false
        val h = handles().filter { abs(it.cx-e.x)<=24*density && abs(it.cy-e.y)<=24*density }
            .minByOrNull { Math.hypot((it.cx-e.x).toDouble(),(it.cy-e.y).toDouble()) } ?: return false
        val glyphs = parsed?.glyphs ?: return false
        fixedGlyph = (if (h.start) glyphs.lastOrNull { it.start < s.end && it.end > s.start }
            else glyphs.firstOrNull { it.end > s.start && it.start < s.end }) ?: return false
        val rect = if (h.start) s.rects.first() else s.rects.last()
        val center = pageToScreen(s.page,(rect.left+rect.right)/2,(rect.top+rect.bottom)/2) ?: return false
        dragOffsetX = center.x-e.x; dragOffsetY = center.y-e.y
        parent?.requestDisallowInterceptTouchEvent(true)
        return true
    }
    private var fingerX = 0f
    private var fingerY = 0f
    // Keep extending a single-page range even when its far endpoint is outside the viewport.
    private val extendAtEdge = object : Runnable {
        override fun run() {
            val fixed = fixedGlyph ?: return
            val m = pdfLayout ?: return
            val i = (parsed?.page ?: return) - 1
            val margin = 32f*density
            fun step(p: Float, extent: Int): Double = when {
                p < margin -> -((margin-p)/margin).coerceAtMost(1f)*12.0*density
                p > extent-margin -> ((p-extent+margin)/margin).coerceAtMost(1f)*12.0*density
                else -> 0.0
            }
            val oldX = x; val oldY = y
            val minY = min(y,m.top(i,paperWidth)); val maxY = max(y,m.top(i,paperWidth)+m.height(i,paperWidth)-height)
            x += step(fingerX,width); y = (y + step(fingerY,height)).coerceIn(minY,maxY)
            update()
            if (x != oldX || y != oldY) { moveHandle(fingerX,fingerY,fixed); postOnAnimation(this) }
        }
    }
    private fun moveHandle(sx: Float, sy: Float, fixed: Glyph) {
        val page = parsed ?: return
        val m = pdfLayout ?: return
        val i = page.page - 1; val h = m.height(i,paperWidth)
        val u = crop.originalX(((x + sx + dragOffsetX) / paperWidth).toFloat())
        val v = crop.originalY(((y + sy + dragOffsetY - m.top(i,paperWidth)) / h).toFloat())
        val next = page.dragSelection(fixed,u,v,(h/paperWidth*crop.width/crop.height).toFloat(),crop) ?: return
        if (selection?.start != next.start || selection?.end != next.end) {
            selection = next; invalidate(); onSelectionChanged?.invoke(next)
        }
    }

    private fun superClick() { super.performClick() }
    override fun performClick(): Boolean {
        superClick()
        onShowTools?.invoke()
        return true
    }
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (disposed) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_CANCEL -> resetGesture()
            MotionEvent.ACTION_UP -> if (ReaderPerf.active) {
                resetGesture()
                val canCommit = Build.VERSION.SDK_INT >= 29 && isHardwareAccelerated
                gestureTrace = PdfGestureTrace(++gestureSerial, System.nanoTime(), canCommit)
                if (canCommit) viewTreeObserver.addOnPreDrawListener(beforeHdFrame)
                ui.postDelayed(expireGesture, PdfGestureTrace.TIMEOUT_MS)
            }
        }
        fixedGlyph?.let { fixed ->
            when (event.actionMasked) {
                MotionEvent.ACTION_MOVE -> if (event.pointerCount == 1) {
                    fingerX = event.x; fingerY = event.y; moveHandle(fingerX,fingerY,fixed)
                    removeCallbacks(extendAtEdge); postOnAnimation(extendAtEdge)
                }
                MotionEvent.ACTION_POINTER_DOWN -> removeCallbacks(extendAtEdge)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    fixedGlyph = null; touching = false; viewportChanged(); parent?.requestDisallowInterceptTouchEvent(false)
                }
            }
            return true
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                stopFling(); touching = true; multiTouch = false
                viewportChanged()
                if (startHandleDrag(event)) return true
            }
            MotionEvent.ACTION_POINTER_DOWN -> multiTouch = true
        }
        pinch.onTouchEvent(event); drag.onTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            touching = false
            viewportChanged()
        }
        return true
    }

    private fun previewSize(value: Double): RasterSize {
        val ratio = value.coerceAtLeast(1e-9)
        val w = minOf(PREVIEW_EDGE.toDouble(), PREVIEW_EDGE / ratio, sqrt(PREVIEW_PIXELS / ratio))
        return RasterSize(floor(w).toInt().coerceAtLeast(1), floor(w * ratio).toInt().coerceAtLeast(1))
    }

    private fun currentViewport(): Viewport? {
        viewport?.let { return it }
        val m = pdfLayout ?: return null
        if (width <= 0 || height <= 0) return null
        val w = paperWidth
        val first = m.pageAt(y, w)
        val pages = mutableListOf<VisiblePage>()
        for (i in first until m.count) {
            val top = m.top(i, w) - y
            if (top >= height) break
            val ph = m.height(i, w)
            if (top + ph > 0) pages.add(VisiblePage(i, top, ph))
        }
        // 打开时若用户已滚离原目标，改为等待实际在看的页，不让提示留在画面上。
        val front = pages.firstOrNull()?.index
        val waiting = openingPage
        if (waiting != null && front != null && (pages.none { it.index == waiting } ||
                (waiting in failed && front != waiting))) openingPage = front
        var remaining = previewBudget
        val visible = mutableMapOf<Int, RasterSize>()
        val adjacent = mutableMapOf<Int, RasterSize>()
        fun include(out: MutableMap<Int, RasterSize>, index: Int) {
            if (index !in 0 until m.count || index in failed || (out === adjacent && index in failedPrefetch)) return
            val size = previewSize(m.height(index, 1.0))
            if (size.bytes > remaining) return
            out[index] = size
            remaining -= size.bytes
        }
        openingPage?.takeIf { index -> pages.any { it.index == index } }?.let { include(visible, it) }
        // 所有可见底图优先于预取；留出其预算，防止预取反复淘汰可见底图。
        for (page in pages) if (page.index !in visible) include(visible, page.index)
        val before = (front ?: first) - 1
        val after = (pages.lastOrNull()?.index ?: first) + 1
        val ahead = if (direction >= 0) after else before
        val behind = if (direction >= 0) before else after
        if (ReaderMemory.prefetchAllowed) include(adjacent, ahead)
        if (!constrained && ReaderMemory.prefetchAllowed) {
            if (moving) include(adjacent, ahead + direction)
            include(adjacent, behind)
        }
        return Viewport(viewportVersion, pages, visible, adjacent).also { viewport = it }
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(displayStyle.desk)
        val v = currentViewport() ?: return
        ReaderPerf.mark("layout")
        val w = paperWidth
        for (p in v.pages) {
            val bottom = p.top + p.height
            canvas.drawRect((-x).toFloat(), p.top.toFloat(), (w - x).toFloat(), bottom.toFloat(), paper)
            if (p.index in failed) {
                canvas.drawText("第 ${p.index + 1} 页渲染失败", 12 * density,
                    min(bottom - 1, max(0.0, p.top) + 24 * density).toFloat(), text)
                if (openingPage == p.index) loading.show("")
                continue
            }
            previews.get(p.index)?.let { bmp ->
                dest.set((-x).toFloat(), p.top.toFloat(), (w - x).toFloat(), bottom.toFloat())
                canvas.drawBitmap(bmp, null, dest, bitmapPaint)
                if (rendererReady && p.index == openingPage) onFirstPaint?.let { ready ->
                    val id = generation
                    onFirstPaint = null
                    post { if (generation == id && !disposed) ready() }
                }
                if (rendererReady) finishOpening(p.index) else loading.show("")
            }
            fun drawGroup(group: DetailGroup, previous: DetailGroup? = null) {
                val scale = w / group.level
                val save = canvas.save()
                canvas.clipRect(0f, max(0.0, p.top).toFloat(), width.toFloat(), min(height.toDouble(), bottom).toFloat())
                val shown = tileRange(p, group.level, w)
                val cols = max(shown.cols.first, group.range.cols.first)..min(shown.cols.last, group.range.cols.last)
                val rows = max(shown.rows.first, group.range.rows.first)..min(shown.rows.last, group.range.rows.last)
                for (row in rows) for (col in cols) {
                    val bmp = group[col, row] ?: continue
                    // A projected tile was already drawn from the published group.
                    if (previous?.level == group.level && previous[col, row] === bmp) continue
                    val left = col * TILE * scale - x
                    val top = p.top + row * TILE * scale
                    dest.set(left.toFloat(), top.toFloat(), (left + bmp.width * scale).toFloat(), (top + bmp.height * scale).toFloat())
                    canvas.drawBitmap(bmp, null, dest, bitmapPaint)
                }
                canvas.restoreToCount(save)
            }
            val published = detail.get(p.index)
            if (published != null) drawGroup(published)
            staging?.takeIf { it.first == p.index }?.second?.let { drawGroup(it, published) }
            marks[p.index + 1]?.let { overlays ->
                val save = canvas.save()
                canvas.clipRect((-x).toFloat(), p.top.toFloat(), (w - x).toFloat(), bottom.toFloat())
                for (mark in overlays) {
                    val b = mark.bounds
                    markPaint.color = mark.argb
                    val top = (p.top + crop.localY(b.top) * p.height).toFloat()
                    val bottomEdge = (p.top + crop.localY(b.bottom) * p.height).toFloat()
                    val strokeTop = if (mark.underline) bottomEdge - ((bottomEdge-top)*.075f).coerceAtLeast(density) else top
                    canvas.drawRect((crop.localX(b.left)*w-x).toFloat(), strokeTop,
                        (crop.localX(b.right)*w-x).toFloat(), bottomEdge, markPaint)
                }
                canvas.restoreToCount(save)
            }
            ink[p.index + 1]?.let { strokes ->
                val save = canvas.save()
                canvas.clipRect((-x).toFloat(),p.top.toFloat(),(w-x).toFloat(),bottom.toFloat())
                pen.strokeWidth = (w * .003 / crop.width).toFloat().coerceAtLeast(1f)
                fun sx(u: Float) = (crop.localX(u) * w - x).toFloat()
                fun sy(v: Float) = (p.top + crop.localY(v) * p.height).toFloat()
                for(mark in strokes) {
                    pen.color = mark.color
                    for(line in mark.lines) {
                        var prev = line.firstOrNull() ?: continue
                        canvas.drawPoint(sx(prev.first),sy(prev.second),pen)
                        for(i in 1 until line.size) {
                            val next=line[i]; canvas.drawLine(sx(prev.first),sy(prev.second),sx(next.first),sy(next.second),pen); prev=next
                        }
                    }
                }
                canvas.restoreToCount(save)
            }
            if (displayStyle.pageOverlay != 0) {
                canvas.drawRect((-x).toFloat(), p.top.toFloat(), (w - x).toFloat(), bottom.toFloat(), pageOverlay)
            }
            selection?.takeIf { it.page == p.index+1 }?.let { s ->
                val save = canvas.save()
                canvas.clipRect((-x).toFloat(),p.top.toFloat(),(w-x).toFloat(),bottom.toFloat())
                handlePaint.color = (displayStyle.selectionHandle and 0x00ffffff) or 0x66000000
                for (r in s.rects) canvas.drawRect((crop.localX(r.left)*w-x).toFloat(), (p.top+crop.localY(r.top)*p.height).toFloat(),
                    (crop.localX(r.right)*w-x).toFloat(), (p.top+crop.localY(r.bottom)*p.height).toFloat(),handlePaint)
                canvas.restoreToCount(save)
            }
        }
        handlePaint.color = displayStyle.selectionHandle; handlePaint.strokeWidth = 2*density
        for (h in handles()) {
            canvas.drawLine(h.tip.x,h.tip.y,h.cx,h.cy,handlePaint)
            canvas.drawCircle(h.cx,h.cy,8*density,handlePaint)
        }
        gestureTrace?.let { trace ->
            if (!moving && isShown && trace.viewport == v.version && (!trace.canCommit || canvas.isHardwareAccelerated)) {
                trace.draw(v.version, missingDetail(v), System.nanoTime())
                if (trace.sealNs != null) resetGesture()
            }
        }
        pump(v)
    }

    private fun missingDetail(v: Viewport): Int? {
        if (!rendererReady || v.pages.isEmpty()) return null
        val targets = detailTargets(v)
        var missing = 0
        for (p in v.pages) {
            val range = targets[p.index]?.range ?: return null
            val group = detail.get(p.index)?.takeIf { it.level == range.level }
            val pending = staging?.takeIf { it.first == p.index }?.second
            if (pending != null && pending.level != range.level) return null
            for (row in range.rows) for (col in range.cols) {
                if (group?.get(col, row) == null && pending?.get(col, row) == null) missing++
            }
        }
        return missing
    }

    private fun finishOpening(page: Int) {
        if (openingPage != page) return
        openingPage = null
        loading.show("")
    }

    private fun tileRange(page: VisiblePage, level: Int, w: Double): PdfTileRange {
        val scale = level / w
        val c0 = floor(max(0.0, x) * scale / TILE).toInt()
        val c1 = ceil(min(level.toDouble(), (x + width) * scale) / TILE).toInt()
        val r0 = floor(max(0.0, -page.top) * scale / TILE).toLong()
        val rasterHeight = pdfLayout?.height(page.index, level.toDouble()) ?: 0.0
        val r1 = ceil(min(rasterHeight, (height - page.top) * scale) / TILE).toLong()
        return PdfTileRange(level, c0 until c1, r0 until r1)
    }

    private fun detailTargets(v: Viewport): Map<Int, DetailTarget> {
        v.detailTargets?.let { return it }
        val m = pdfLayout ?: return emptyMap()
        val w = paperWidth
        // 仅后台采样宽度分档；显示几何和焦点始终采用手势直接计算的页宽。
        var level = LEVELS.indexOfFirst { it >= w }.let { if (it == -1) LEVELS.lastIndex else it }
        while (true) {
            val accepted = mutableMapOf<Int, DetailTarget>()
            var remaining = groupBudget
            var tooLarge = false
            for (p in v.pages) {
                val rasterWidth = LEVELS[level]
                if (p.index in failed) continue
                if (failedDetail[p.index]?.contains(rasterWidth) == true) { tooLarge = true; continue }
                val range = tileRange(p, rasterWidth, w)
                if (range.cols.isEmpty() || range.rows.isEmpty()) continue
                val rh = ceil(m.height(p.index, rasterWidth.toDouble())).toLong().coerceAtLeast(1L)
                val tileW = min(rasterWidth, (range.cols.last + 1) * TILE) - range.cols.first * TILE
                val tileH = min(rh, (range.rows.last + 1) * TILE) - range.rows.first * TILE
                val bytes = tileW.toLong() * tileH * 4
                if (bytes > remaining) { tooLarge = true; continue }
                accepted[p.index] = DetailTarget(range, rh)
                remaining -= bytes.toInt()
            }
            // 很大的窗口按预算退到较低档；极端视口下未覆盖的页仍保留底图。
            if (!tooLarge || level == 0) return accepted.also { v.detailTargets = it }
            level--
        }
    }

    private fun pump(v: Viewport) {
        if (disposed || detached || !rendererReady || inFlight != null) return
        fun enqueuePreview(candidates: Map<Int, RasterSize>, prefetch: Boolean = false): Boolean {
            // 先接触所有可见缓存项，预取插入时优先淘汰离屏项。
            var next: Map.Entry<Int, RasterSize>? = null
            for (entry in candidates.entries) {
                if (entry.key !in failed && previews.get(entry.key) == null && next == null) next = entry
            }
            next?.let { render(RenderTask(generation, v.version, it.key, it.value, prefetch = prefetch, region = crop)); return true }
            return false
        }
        if (enqueuePreview(v.visiblePreviews)) return
        run {
            val targets = detailTargets(v)
            for ((page, target) in targets) {
                val range = target.range
                val published = detail.get(page)?.takeIf { it.level == range.level }
                val pending = staging?.takeIf { it.first == page && it.second.level == range.level }?.second
                // Only complete rectangular groups are published. Staging may still have holes.
                if (published != null && published.range.covers(range)) continue
                // 同一范围直接继续填充；视口改变时才投影旧组，且只保留仍可见的格子。
                val group = pending?.takeIf { it.range == range } ?: DetailGroup(range).also { fresh ->
                    for (row in range.rows) for (col in range.cols) {
                        val bmp = pending?.get(col, row) ?: published?.get(col, row)
                        if (bmp != null) fresh.add(col, row, bmp)
                    }
                }
                var next: Cell? = null
                val order = if (direction < 0) range.rows.reversed() else range.rows
                scan@ for (row in order) for (col in range.cols) {
                    if (group[col, row] == null) { next = Cell(col, row); break@scan }
                }
                val cell = next
                if (cell == null) {
                    detail.put(page, group)
                    staging = null
                    postInvalidateOnAnimation()
                } else {
                    staging = page to group
                    val size = RasterSize(min(TILE, range.level - cell.col * TILE),
                        min(TILE.toLong(), target.rasterHeight - cell.row * TILE).toInt())
                    render(RenderTask(generation, v.version, page, size, range.level, cell, region = crop))
                    return
                }
            }
            staging = null
        }
        if (!ReaderMemory.prefetchAllowed) {
            if (!wakeScheduled) {
                wakeScheduled = true
                ui.postDelayed(wakePrefetch, 1000)
            }
            return
        }
        if (enqueuePreview(v.adjacent, prefetch = true) || moving) return
        val measure = pendingMeasurement ?: return
        pendingMeasurement = null
        measure()
    }

    private fun render(task: RenderTask) {
        inFlight = task
        val cache = diskCache
        val queued = if (ReaderPerf.active) System.nanoTime() else 0L
        worker.execute {
            if (task.document != generation) return@execute
            if (queued != 0L) ReaderPerf.add("render_queue", System.nanoTime() - queued)
            if ((task.prefetch || task.cell != null) && task.viewport != viewportVersion ||
                task.prefetch && !ReaderMemory.prefetchAllowed) {
                ReaderPerf.count("stale_render")
                ui.post {
                    if (inFlight === task) {
                        inFlight = null
                        currentViewport()?.let(::pump)
                    }
                }
                return@execute
            }
            if (task.cell == null && cache != null) {
                val cached = cache.preview(task.page, task.region, task.size.width, task.size.height)
                if (cached != null) {
                    ui.post { complete(task, cached, fromDisk = true) }
                    return@execute
                }
            }
            var allocated: Bitmap? = null
            val bmp = try {
                checkNotNull(renderer).openPage(task.page).use { p ->
                    Bitmap.createBitmap(task.size.width, task.size.height, Bitmap.Config.ARGB_8888).also { b ->
                        allocated = b
                        b.eraseColor(Color.WHITE)
                        val cell = task.cell
                        val matrix = Matrix().apply {
                            if (cell == null) {
                                // 按实际整数位图尺寸铺满，极端长页即使仅一像素宽也覆盖整页。
                                setScale(b.width / (p.width * task.region.width), b.height / (p.height * task.region.height))
                            } else {
                                val scale = task.level / (p.width * task.region.width)
                                setScale(scale, scale)
                                postTranslate(-(cell.col * TILE).toFloat(), -(cell.row * TILE).toFloat())
                            }
                            preTranslate(-task.region.left * p.width, -task.region.top * p.height)
                        }
                        ReaderPerf.stage(if (cell == null) "render_base" else "render_tile") {
                            p.render(b, null, matrix, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        }
                    }
                }
            } catch (_: Exception) { null } catch (_: OutOfMemoryError) { null }
            if (bmp == null) allocated?.recycle()
            ui.post { complete(task, bmp) }
        }
    }

    private fun complete(task: RenderTask, bmp: Bitmap?, fromDisk: Boolean = false) {
        if (task.document != generation || inFlight !== task) {
            bmp?.recycle()
            return
        }
        inFlight = null
        val v = currentViewport()
        if (v == null || detached) { bmp?.recycle(); return }
        if (task.region != crop) { bmp?.recycle(); pump(v); return }
        val cell = task.cell
        if (cell == null) {
            val visible = v.visiblePreviews[task.page]
            val candidate = visible ?: v.adjacent[task.page]
            // 旧视口的结果只有在新计划仍需要完全相同的内容时才能复用；过期失败也不写回。
            if (task.viewport != v.version && candidate != task.size) {
                bmp?.recycle()
            } else if (bmp != null) {
                // 滚动至新视口后，插入邻页底图前先保护当前可见缓存。
                for (page in v.visiblePreviews.keys) previews.get(page)
                previews.put(task.page, bmp)
                if (!fromDisk && !task.prefetch) diskCache?.rememberPreview(task.page, crop, bmp)
                if (visible != null) postInvalidateOnAnimation()
            } else {
                // 预取失败不把页面标为损坏；真正进入视口时还可以重试一次。
                if (visible != null && !task.prefetch) failed.add(task.page) else failedPrefetch.add(task.page)
                viewportChanged()
            }
        } else {
            val target = detailTargets(v)[task.page]
            val pending = staging?.takeIf { it.first == task.page && it.second.level == task.level }?.second
            if (target == null || target.range.level != task.level || target.range.slot(cell.col, cell.row) < 0 ||
                pending == null || pending.range.slot(cell.col, cell.row) < 0) {
                bmp?.recycle()
            } else if (bmp != null) {
                pending.add(cell.col, cell.row, bmp)
                postInvalidateOnAnimation()
            } else {
                // 高清失败时不抹掉可读底图；同一档不立即无限重试。
                failedDetail.getOrPut(task.page) { mutableSetOf() }.add(task.level)
                staging = null
                v.detailTargets = null
            }
        }
        currentViewport()?.let(::pump)
    }

    private fun clearRasterState() {
        inFlight = null
        staging = null
        previews.evictAll()
        detail.evictAll()
        failed.clear()
        failedPrefetch.clear()
        failedDetail.clear()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        detached = false
        if (!disposed && trimRegistration == null) trimRegistration = ReaderMemory.register(::trim)
        viewportChanged()
    }

    override fun onDetachedFromWindow() {
        detached = true
        ui.removeCallbacks(wakePrefetch)
        wakeScheduled = false
        resetGesture()
        trimRegistration?.close(); trimRegistration = null
        stopFling()
        touching = false; fixedGlyph = null
        staging = null
        super.onDetachedFromWindow()
    }

    fun dispose() {
        if (disposed) return
        disposed = true; ++generation
        ui.removeCallbacks(wakePrefetch)
        resetGesture()
        trimRegistration?.close(); trimRegistration = null
        pendingMeasurement = null
        markInput = emptyList(); inkInput = emptyList(); ink = emptyMap()
        stopFling()
        openingPage = null
        pdfLayout = null; originalRatios = null; marks = emptyMap(); onPageTap = null; report = null; pageCount = 0
        parsed = null; selection = null; fixedGlyph = null; pendingAnchor = null
        onShowTools = null; onFirstPaint = null; onViewportChanged = null
        onPageLongPress = null; onReaderMotion = null; onSelectionChanged = null
        loading.show("")
        clearRasterState()
        viewportChanged()
        worker.execute { closeRenderer() }; worker.shutdown()
    }

    /** 只更新子 View 的绘制记录，不为点动画重算 PDF 视口或重新提交位图绘制。 */
    private class LoadingOverlay(context: Context) : View(context) {
        private var message = ""
        private var animate = false
        private var points = 0
        private var animator: ValueAnimator? = null
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.DKGRAY
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        private val metrics = Paint.FontMetrics()
        init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

        fun setTextColor(color: Int) { paint.color = color; invalidate() }

        fun show(text: String, animate: Boolean = false) {
            if (text == message && this.animate == animate) return
            stop()
            message = text
            this.animate = animate
            startIfEnabled()
            invalidate()
        }
        private fun startIfEnabled() {
            if (!animate || !isAttachedToWindow || windowVisibility != VISIBLE) return
            points = 3
            if (!ValueAnimator.areAnimatorsEnabled()) return
            animator = ValueAnimator.ofInt(0, 4).apply {
                duration = 720
                repeatCount = ValueAnimator.INFINITE
                interpolator = LinearInterpolator()
                addUpdateListener { a ->
                    val next = (a.animatedValue as Int).coerceAtMost(3)
                    if (next != points) { points = next; invalidate() }
                }
                start()
            }
        }
        private fun stop() { animator?.cancel(); animator = null }
        override fun onAttachedToWindow() { super.onAttachedToWindow(); startIfEnabled() }
        override fun onDetachedFromWindow() { stop(); super.onDetachedFromWindow() }
        override fun onWindowVisibilityChanged(visibility: Int) {
            super.onWindowVisibilityChanged(visibility)
            if (visibility == VISIBLE) { if (animator == null) startIfEnabled() } else stop()
        }
        override fun onDraw(canvas: Canvas) {
            if (message.isEmpty()) return
            paint.textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 20f, resources.displayMetrics)
            paint.getFontMetrics(metrics)
            val baseline = (height - metrics.ascent - metrics.descent) / 2f
            val textWidth = paint.measureText(message)
            val dotWidth = paint.measureText(".")
            val left = (width - textWidth - if (animate) 3 * dotWidth else 0f) / 2f
            canvas.drawText(message, left, baseline, paint)
            if (animate) for (i in 0 until points) canvas.drawText(".", left + textWidth + i * dotWidth, baseline, paint)
        }
    }

    private companion object {
        const val TILE = 512
        const val PREVIEW_EDGE = 1024
        const val PREVIEW_PIXELS = 512.0 * 512.0
        val LEVELS = intArrayOf(128, 192, 256, 384, 512, 768, 1024, 1536, 2048, 3072, 4096, 6144, 8192, 12288, 16384, 24576, 32768)
    }
}
