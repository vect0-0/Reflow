package cn.yuegou.app

import android.content.Context
import android.os.Debug
import android.os.SystemClock
import cn.yuegou.engine.PdfConvert
import cn.yuegou.storage.Book
import cn.yuegou.storage.Library
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import java.io.File
import java.io.InterruptedIOException
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** Opt-in A08 stress run. No writes to a provider and no access to non-fixture books. */
internal fun runHandsetConversion(ctx: Context, library: Library, book: Book, sample: String,
                                  log: (String) -> Unit) {
    require(sample in setOf("pages.pdf","long.txt","record.txt","readme.md"))
    val source = library.file(book)
    val dir = ctx.cacheDir
    fun verifySource() {
        val hash = MessageDigest.getInstance("SHA-256")
        source.inputStream().use { input ->
            val buf = ByteArray(65536)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                hash.update(buf,0,n)
            }
        }
        check(hash.digest().joinToString("") { "%02x".format(it) } == book.digest)
    }
    fun run(label: String, task: (File) -> String) {
        val output = File.createTempFile("perf-convert-", ".part", dir)
        val free = dir.usableSpace
        val executor = Executors.newSingleThreadScheduledExecutor()
        val samples = mutableListOf<Pair<Long,Long>>()
        val start = SystemClock.elapsedRealtime()
        var result = "outcome=failed"
        try {
            executor.scheduleAtFixedRate({ samples.add(Debug.getPss() to (free-dir.usableSpace)) },
                0,200,TimeUnit.MILLISECONDS)
            val stats = task(output)
            result = "outcome=ok $stats"
        } catch (e: Exception) {
            val reason = when {
                e.message.orEmpty().contains("合并内存预算") -> "merge_heap_budget"
                e.message.orEmpty().contains("暂存空间") -> "disk_budget"
                else -> e.javaClass.simpleName
            }
            result = "outcome=failed reason=$reason"
            throw e
        } finally {
            val elapsed = SystemClock.elapsedRealtime() - start
            executor.shutdown()
            val done = executor.awaitTermination(5,TimeUnit.SECONDS)
            val bytes = output.length()
            val removed = output.delete()
            check(done && removed && samples.isNotEmpty() && samples.all { it.first > 0 })
            log("conversion=$label $result elapsed_ms=$elapsed output_bytes=$bytes pss_count=${samples.size}" +
                " sampled_peak_pss_kb=${samples.maxOf { it.first }} sampled_data_delta_bytes=${samples.maxOf { it.second }}")
        }
    }
    verifySource()
    try {
        if (sample == "pages.pdf") {
            PDFBoxResourceLoader.init(ctx.applicationContext)
            val memory = MemoryUsageSetting.setupTempFileOnly().setTempDir(dir)
            for (count in listOf(100,1000,10000)) {
                val input = if (count == 10000) source else File.createTempFile("prefix-", ".pdf",dir)
                try {
                    if (input != source) PDDocument.load(source,memory).use { all ->
                        PDDocument(memory).use { prefix ->
                            val pages = all.pages.iterator()
                            repeat(count) { prefix.addPage(pages.next()) }
                            prefix.save(input)
                        }
                    }
                    run("pdf_$count") { output ->
                        val visits = PageVisits()
                        output.bufferedWriter().use { writer ->
                            extractPdfText(ctx,input,"",{},visits) { n,text ->
                                check(text.contains("$n/10000"))
                                writer.appendLine(text)
                            }
                        }
                        verifyUtf8(output) {}
                        check(visits == PageVisits(1,count,count))
                        "passes=${visits.passes} visited=${visits.visited} pages=${visits.extracted}"
                    }
                } finally { if (input != source) input.delete() }
            }
        } else {
            run("cancel") { output ->
                val stop = AtomicLong()
                val timer = Executors.newSingleThreadScheduledExecutor()
                try {
                    timer.schedule({ stop.set(System.nanoTime()) },200,TimeUnit.MILLISECONDS)
                    output.outputStream().use { stream ->
                        convertDocument(ctx,book,source,Target.PDF,"",stream) {
                            if (stop.get() != 0L) throw InterruptedIOException("cancel")
                        }
                    }
                    error("Conversion unexpectedly completed")
                } catch (e: InterruptedIOException) {
                    check(stop.get() != 0L && output.length() == 0L && e.message == "cancel")
                    "cancel_us=${(System.nanoTime()-stop.get())/1000}"
                } finally { timer.shutdownNow() }
            }
            run("text_pdf") { output ->
                output.outputStream().use { convertDocument(ctx,book,source,Target.PDF,"",it) {} }
                val pages = PdfConvert.withRenderer(output) { it.pageCount }
                check(pages > 0)
                "pages=$pages"
            }
        }
    } finally {
        verifySource()
        log("source_verified=true")
    }
}
