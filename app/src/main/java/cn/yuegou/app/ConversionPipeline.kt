package cn.yuegou.app

import android.content.Context
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import cn.yuegou.engine.PdfConvert
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.multipdf.PDFMergerUtility
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPageTree
import com.tom_roush.pdfbox.text.PDFTextStripper
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.StringWriter

private fun scratch(dir: File) = MemoryUsageSetting.setupTempFileOnly().setTempDir(dir)

private fun checkSpace(dir: File, extra: Long = 0) {
    if (dir.usableSpace < extra + 8L * 1024 * 1024) throw IOException("本机暂存空间不足，未完成转换")
}

/** No external file is created until the entire private result has been verified. */
internal fun <T> stagedOutput(ctx: Context, check: () -> Unit, deliver: (File) -> T, build: (File) -> Unit): T {
    check()
    checkSpace(ctx.cacheDir)
    val tmp = File.createTempFile("conversion-", ".part", ctx.cacheDir)
    try {
        build(tmp)
        check()
        require(tmp.length() > 0) { "没有可转换的正文" }
        return deliver(tmp)
    } finally { tmp.delete() }
}

internal fun verifyPdf(file: File, expected: Int, check: () -> Unit) {
    check()
    PdfConvert.withRenderer(file) { pdf ->
        require(pdf.pageCount == expected && expected > 0) { "生成的 PDF 页数不符" }
        for (i in setOf(0,expected - 1)) {
            check()
            pdf.openPage(i).use { require(it.width > 0 && it.height > 0) { "生成的 PDF 页面不可读" } }
        }
    }
}

internal fun verifyUtf8(file: File, check: () -> Unit) {
    val chars = CharArray(16384)
    InputStreamReader(file.inputStream(),Charsets.UTF_8.newDecoder()).use { reader ->
        do { check() } while (reader.read(chars) >= 0)
    }
}

internal data class PageVisits(var passes: Int = 0, var visited: Int = 0, var extracted: Int = 0)

internal fun extractPdfText(ctx: Context, source: File, range: String, check: () -> Unit,
                            visits: PageVisits = PageVisits(), emit: (Int,String) -> Unit) {
    PDFBoxResourceLoader.init(ctx.applicationContext)
    PDDocument.load(source,scratch(ctx.cacheDir)).use { pdf ->
        require(!pdf.isEncrypted && pdf.currentAccessPermission.canExtractContent()) { "禁止提取文字" }
        val total = pdf.numberOfPages
        val selected = if (range.isBlank()) null else parseOutputPages(range,total).toHashSet()
        val buffer = StringWriter()
        object : PDFTextStripper() {
            // processPage normally uses the private counter set by PDFBox's full-tree loop.
            init { startPage = 0 }
            override fun processPages(pages: PDPageTree) {
                visits.passes++
                for (page in pages) {
                    check()
                    val number = ++visits.visited
                    if (selected != null && number !in selected) continue
                    if (page.hasContents()) processPage(page)
                    val text = cleanUrls(buffer.toString())
                    buffer.buffer.setLength(0)
                    require(text.isNotBlank()) { "第 $number 页没有可提取的文字层，请调整页码范围" }
                    emit(number,text)
                    visits.extracted++
                }
            }
        }.writeText(pdf,buffer)
        require(visits.visited == total && visits.extracted == (selected?.size ?: total)) { "PDF 页数不符" }
    }
}

/** One native batch + a single input at a time. PDFBox copies streams into its own scratch file. */
internal class Typesetter(ctx: Context, private val check: () -> Unit) : AutoCloseable {
    private val dir = ctx.cacheDir
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 12f }
    private var page: PdfDocument.Page? = null
    private var number = 0
    private var baseline = 0f
    private var native: PdfDocument? = null
    private var stagedBytes = 0L
    private val result: PDDocument
    internal var batches = 0
        private set

    init {
        PDFBoxResourceLoader.init(ctx.applicationContext)
        result = PDDocument(scratch(dir))
    }

    private fun endPage() {
        page?.let { requireNotNull(native).finishPage(it) }
        page = null
    }

    private fun flushBatch() {
        val batch = native ?: return
        check()
        checkSpace(dir,stagedBytes)
        // Streams are on disk; the page tree, font dictionaries and writer tables are not.
        // Keep a conservative per-page allowance within half of this process's heap.
        if (number * 16L * 1024 > Runtime.getRuntime().maxMemory() / 2) {
            throw IOException("本机 PDF 合并内存预算不足，已排版 $number 页，未生成文件")
        }
        val tmp = File.createTempFile("pages-", ".pdf",dir)
        try {
            native = null
            try { tmp.outputStream().use { batch.writeTo(it) } } finally { batch.close() }
            check()
            stagedBytes += tmp.length()
            checkSpace(dir,stagedBytes + tmp.length())
            PDDocument.load(tmp,scratch(dir)).use { input ->
                require(input.numberOfPages in 1..32) { "排版批次页数异常" }
                PDFMergerUtility().appendDocument(result,input)
            }
            require(result.numberOfPages == number) { "合并后页数不符" }
            batches++
            check()
        } finally { tmp.delete() }
    }

    fun add(value: String) {
        value.reader().buffered().forEachLine { line ->
            var offset = 0
            do {
                check()
                if (page == null || baseline > 800) {
                    endPage()
                    if (number % 32 == 0) flushBatch()
                    val doc = native ?: PdfDocument().also { native = it }
                    page = doc.startPage(PdfDocument.PageInfo.Builder(595,842,++number).create())
                    baseline = 50f
                }
                if (line.isNotEmpty()) {
                    // Bound Android's shaping work even for an unbroken line.
                    var end = minOf(offset + 512, line.length)
                    if (end < line.length && line[end - 1].isHighSurrogate()) end--
                    var count = paint.breakText(line,offset,end,true,515f,null).coerceAtLeast(1)
                    if (offset + count < line.length && line[offset+count-1].isHighSurrogate())
                        count += if (count==1) 1 else -1
                    page!!.canvas.drawText(line,offset,offset+count,40f,baseline,paint)
                    offset += count
                }
                baseline += 18
            } while (offset < line.length)
        }
    }

    fun finish(output: OutputStream): Int {
        require(number > 0) { "没有可转换的正文" }
        endPage()
        flushBatch()
        checkSpace(dir,stagedBytes)
        // PDFBox emits many tiny writes; check cancellation before each bounded transfer.
        val sink = object : OutputStream() {
            override fun write(b: Int) { check(); output.write(b) }
            override fun write(bytes: ByteArray, off: Int, len: Int) {
                var offset = off
                while (offset < off + len) {
                    check()
                    val n = minOf(off + len - offset,65536)
                    output.write(bytes,offset,n)
                    offset += n
                }
            }
        }.buffered(65536)
        result.save(sink)
        sink.flush()
        check()
        return number
    }

    override fun close() {
        try { endPage(); native?.close() } finally { result.close() }
    }
}
