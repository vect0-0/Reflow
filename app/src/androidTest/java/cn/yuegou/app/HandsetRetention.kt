package cn.yuegou.app

import android.app.Instrumentation
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Debug
import android.os.SystemClock
import cn.yuegou.engine.ReaderMemory
import cn.yuegou.storage.BookFormat
import cn.yuegou.storage.Library
import java.io.Closeable
import java.util.WeakHashMap

/** 仅记录合成样本的数量、LRU 记账字节及进程内存，不持有会话或位图。 */
internal class HandsetRetention private constructor(
    private val inst: Instrumentation, private val log: (String) -> Unit
) : TextPages.Observer, Closeable {
    private val sessions = WeakHashMap<TextPages, Unit>()
    private val bitmaps = WeakHashMap<Bitmap, Unit>()
    @Synchronized override fun session(pages: TextPages) { sessions[pages] = Unit }
    @Synchronized override fun bitmap(bitmap: Bitmap) { bitmaps[bitmap] = Unit }

    private fun report(run: Int, state: String) {
        // LruCache.sizeOf also records bitmaps. Never take cache locks under the observer lock.
        val (live, images) = synchronized(this) {
            sessions.keys.toList() to bitmaps.keys.filterNot { it.isRecycled }
        }
        log(buildString {
            append("run=$run retention=$state owners=${ReaderMemory.registeredOwners}")
            append(" text_sessions=${live.size} bitmaps=${images.size}")
            append(" bitmap_bytes=${images.sumOf { it.allocationByteCount.toLong() }}")
            append(" model_cache_bytes=${live.sumOf { it.modelCacheBytes.toLong() }}")
            append(" image_cache_bytes=${live.sumOf { it.images.size().toLong() }}")
            append(" formula_cache_bytes=${live.sumOf { it.formulas.size().toLong() }}")
            append(" retention_native_bytes=${Debug.getNativeHeapAllocatedSize()}")
            append(" retention_pss_kb=${Debug.getPss()}")
        })
    }

    fun sample(run: Int) {
        if (run != 0 && run != 9 && run != 19 && run != 29) return
        inst.waitForIdleSync()
        report(run, "before")
        if (run != 29) return
        // Trim suppresses prefetch for 30 seconds. Do this only after the final timed round.
        inst.runOnMainSync { ReaderMemory.trim() }
        Runtime.getRuntime().gc()
        SystemClock.sleep(500)
        inst.waitForIdleSync()
        report(run, "trimmed")
    }

    override fun close() {
        if (TextPages.observer === this) TextPages.observer = null
    }

    companion object {
        private val fixtureIds = setOf(
            "bafac8268ef40c492be9dfbf1c4e8dc81920b5a1cc568eaa466ee04a77b4cf8b",
            "799d71d077c48371e6201f5c6b220e11cb6386651ab38d88feadd8c0973ca8e6",
            "82128524702c15580062feadebae712a0710fc92dfd22f8ed96d00dbf8661bc9",
            "9587a94f6674844bb4396a8244f6bf3bc28ecae1e026472a6043e29e0145bc18",
            "723e2001573429ce6dbc4a2fd38b1308e33fac9b768b4850984d6c90e1c8f0ed",
            "39eec890e03bd500095ddf1ac555314a8cb28d6202ed1bf6863e2a91ecc527b8",
            "dbf42e84ed9330337ceb898625d2bd152fa878d5021f9513f370d19ecc38db22",
            "8231a124e56aabb5586068d826eba60da56b1a082eff0a7c31017dce8eb57522",
            "3eeb939dd21b8dc78cdfd411e690d92cad403baf4a165c608fa809a6f9dc87de"
        )
        private val article = Regex("http://127[.]0[.]0[.]1:[0-9]+/A00-0ca757ef77c7a465b4af6da55865195f670deda9722a8ff0be630355d410ad4e")

        fun start(inst: Instrumentation, args: Bundle, library: Library, log: (String) -> Unit): HandsetRetention? {
            if (args.getString("mode") != "stability" || args.getString("isolated") != "yes" ||
                args.getString("sample") !in setOf("record.txt", "article.html", "readme.md")) return null
            val books = library.list()
            check(books.isNotEmpty() && books.all {
                it.name.startsWith("A00-") && if (it.format == BookFormat.WEB)
                    it.name == "A00-article.html" && it.url?.matches(article) == true
                else it.id in fixtureIds && it.digest == it.id
            }) { "Retention requires an isolated synthetic library" }
            check(TextPages.observer == null)
            return HandsetRetention(inst, log).also { TextPages.observer = it }
        }
    }
}
