package cn.yuegou.engine

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.Process
import java.io.File
import java.util.LinkedHashMap
import java.util.concurrent.Executors
import kotlin.math.roundToInt

internal const val MAX_THUMBNAIL_WINDOW = 24
private const val PREFETCH_PAGES = 2
private const val CACHE_ENTRIES = 32
private const val MAX_EDGE_PX = 512

/** Visible pages first, then nearby pages; never materializes a page-count-sized collection. */
internal fun thumbnailWindow(visiblePages: IntRange, pageCount: Int): List<Int> {
    if (visiblePages.isEmpty() || pageCount < 1) return emptyList()
    val first = maxOf(visiblePages.first, 1)
    val last = minOf(visiblePages.last, pageCount)
    if (first > last) return emptyList()
    return buildList {
        val end = minOf(last.toLong(), first.toLong() + MAX_THUMBNAIL_WINDOW - 1).toInt()
        addAll(first..end)
        for (distance in 1..PREFETCH_PAGES) {
            if (size == MAX_THUMBNAIL_WINDOW) break
            if (first > distance) add(first - distance)
            if (size == MAX_THUMBNAIL_WINDOW) break
            if (pageCount - last >= distance) add(last + distance)
        }
    }
}

internal data class ThumbnailSize(val width: Int, val height: Int)

internal fun thumbnailSize(width: Int, height: Int, maxEdgePx: Int): ThumbnailSize {
    require(width > 0 && height > 0 && maxEdgePx > 0)
    val scale = maxEdgePx.toDouble() / maxOf(width, height)
    return ThumbnailSize(
        (width * scale).roundToInt().coerceIn(1, maxEdgePx),
        (height * scale).roundToInt().coerceIn(1, maxEdgePx),
    )
}

/**
 * A single page-overview session. Call [updateWindow] and [close] only on the main thread.
 * Uses a renderer and a background-priority worker separate from the reading view, so the overview
 * never queues work on the reader's render executor. At most one thumbnail render is outstanding.
 */
class PdfThumbnailLoader(
    private val file: File,
    private val pageCount: Int,
    maxEdgePx: Int = 256,
    private val openFd: (File) -> ParcelFileDescriptor = { ParcelFileDescriptor.open(it, ParcelFileDescriptor.MODE_READ_ONLY) },
) : AutoCloseable {
    init { require(pageCount >= 0 && maxEdgePx in 1..MAX_EDGE_PX) }

    private val edge = maxEdgePx
    private val ui = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { task ->
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            task.run()
        }, "pdf-thumbnails")
    }

    // Worker confined. Opening is lazy; an inaccessible document is not reopened for every page.
    private var renderer: PdfRenderer? = null
    private var openAttempted = false

    // Main-thread state except closed, which the worker also checks before rendering.
    @Volatile private var closed = false
    private var window: Window? = null
    private var inFlight = false
    private val cache = LinkedHashMap<Int, Bitmap?>(CACHE_ENTRIES, 0.75f, true)
    private val pump = Runnable { drain() }

    private class Window(pages: List<Int>, val callback: (Int, Bitmap?) -> Unit) {
        val pending = LinkedHashSet(pages)
    }

    /**
     * Replaces the requested window and callback. Pages are one-based and clipped to the document.
     * Results (including cache hits) are posted asynchronously to the latest window's callback;
     * null means a page could not be rendered. Do not recycle or modify a delivered bitmap.
     * Pass an empty range when no pages are visible, or [close] when dismissing the overview.
     */
    fun updateWindow(visiblePages: IntRange, onThumbnail: (page: Int, bitmap: Bitmap?) -> Unit) {
        checkMainThread()
        if (closed) return
        window = Window(thumbnailWindow(visiblePages, pageCount), onThumbnail)
        ui.removeCallbacks(pump)
        ui.post(pump)
    }

    private fun drain() {
        val active = window ?: return
        while (window === active) {
            val page = active.pending.firstOrNull() ?: return
            if (cache.containsKey(page)) {
                active.pending.remove(page)
                active.callback(page, cache[page])
                continue
            }
            if (inFlight) return
            inFlight = true
            worker.execute {
                val bitmap = if (closed) null else render(page)
                ui.post { complete(page, bitmap) }
            }
            return
        }
    }

    private fun complete(page: Int, bitmap: Bitmap?) {
        inFlight = false
        val active = window
        if (active != null && active.pending.remove(page)) {
            cache[page] = bitmap
            if (cache.size > CACHE_ENTRIES) {
                // The UI may still be displaying evicted bitmaps; let GC reclaim them.
                val iterator = cache.entries.iterator()
                iterator.next()
                iterator.remove()
            }
            active.callback(page, bitmap)
        } else {
            bitmap?.recycle() // Was never delivered.
        }
        if (window === active) drain()
    }

    private fun render(page: Int): Bitmap? {
        var bitmap: Bitmap? = null
        try {
            if (!openAttempted) {
                openAttempted = true
                val fd = openFd(file)
                renderer = try {
                    PdfRenderer(fd)
                } catch (failure: Throwable) {
                    fd.close()
                    throw failure
                }
            }
            val doc = renderer ?: return null
            if (page > doc.pageCount) return null
            doc.openPage(page - 1).use { pdfPage ->
                val size = thumbnailSize(pdfPage.width, pdfPage.height, edge)
                val thumbnail = Bitmap.createBitmap(size.width, size.height, Bitmap.Config.ARGB_8888)
                bitmap = thumbnail
                thumbnail.eraseColor(Color.WHITE)
                val matrix = Matrix().apply {
                    setScale(size.width.toFloat() / pdfPage.width, size.height.toFloat() / pdfPage.height)
                }
                pdfPage.render(thumbnail, null, matrix, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            }
            return bitmap
        } catch (_: Exception) {
            bitmap?.recycle()
            return null
        } catch (_: OutOfMemoryError) {
            bitmap?.recycle()
            return null
        }
    }

    override fun close() {
        checkMainThread()
        if (closed) return
        closed = true
        window = null
        ui.removeCallbacks(pump)
        cache.clear()
        // Close on the owner thread after any render already in progress. Never block the UI.
        worker.execute {
            renderer?.close()
            renderer = null
        }
        worker.shutdown()
    }

    private fun checkMainThread() {
        check(Looper.myLooper() == Looper.getMainLooper()) { "Use PdfThumbnailLoader from the main thread" }
    }
}
