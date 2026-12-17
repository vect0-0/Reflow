package cn.yuegou.app

import android.os.Bundle
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import cn.yuegou.storage.Book
import cn.yuegou.storage.BookFormat
import cn.yuegou.storage.Library
import cn.yuegou.engine.TextDocument
import java.security.MessageDigest

/** Explicit A00-only probe. No imports, library enumeration, cache clearing or recency changes. */
internal class HandsetTextCheck {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val library by lazy { Library(inst.targetContext) }
    private data class Fixture(val name: String, val format: BookFormat, val bytes: Long, val sha: String)
    private val markdown = Fixture("A00-readme.md", BookFormat.MARKDOWN, 100_000_000L,
        "dbf42e84ed9330337ceb898625d2bd152fa878d5021f9513f370d19ecc38db22")
    private val record = Fixture("A00-record.txt", BookFormat.TXT, 500_000_000L,
        "3eeb939dd21b8dc78cdfd411e690d92cad403baf4a165c608fa809a6f9dc87de")
    private val longLine = Fixture("A00-long.txt", BookFormat.TXT, 10_000_000L,
        "8231a124e56aabb5586068d826eba60da56b1a082eff0a7c31017dce8eb57522")

    private fun log(line: String) = inst.sendStatus(1, Bundle().apply { putString("a00",line) })
    private fun MessageDigest.hex() = digest().joinToString("") { "%02x".format(it) }

    private fun verified(sample: Fixture): Book {
        val book = checkNotNull(library.find(sample.sha))
        check(book.id == sample.sha && book.digest == sample.sha && book.name == sample.name)
        check(book.format == sample.format && !book.encrypted && book.encoding == "UTF-8")
        check(book.revision == 0L || sample.name == "A00-long.txt" && book.revision == 1L)
        val file = library.file(book)
        check(file.isFile && file.length() == sample.bytes)
        val actual = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(128 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                actual.update(buffer,0,count)
            }
        }
        check(actual.hex() == sample.sha && library.find(sample.sha) == book)
        return book
    }

    fun prepareMarkdown(expected: String?) {
        val before = verified(markdown)
        log("fixture_sha256=${markdown.sha} original_page=${before.page} original_offset=${before.offset}")
        if (expected == null || before.page == 1 && before.offset in listOf(0,2)) return
        check(expected == "${before.page}:${before.offset}")
        library.progress(before,1,0)
        check(library.find(before.id) == before.copy(page=1,offset=0))
        log("prepared_page=1 prepared_offset=0")
    }

    fun fullText() {
        for (sample in listOf(markdown,longLine,record)) {
            val start = SystemClock.elapsedRealtime()
            val book = verified(sample)
            val actual = MessageDigest.getInstance("SHA-256")
            val separator = if (sample == record) byteArrayOf(13,10) else byteArrayOf(10)
            library.textIndex(book).use { index ->
                check(index.size == book.pages && index.size >= 3)
                val anchors = listOf(1,1 + index.size / 2,index.size)
                index.cursor().use { cursor ->
                    for (page in anchors) {
                        val block = index[page]
                        check(block == cursor[page])
                        val row = block.project(book.format)
                        val offset = row.text.length / 2
                        check(row.display(row.source(offset)) == offset)
                        log("anchor_page=$page source_offset=${row.source(offset)} byte=${block.byteOffset}")
                    }
                    val doc = TextDocument(cursor.size) { p -> cursor[p].project(book.format) }
                    val from = doc[1].text.takeLast(6)
                    val to = doc[2].text.take(5)
                    val query = from + (if (doc[1].continues) "" else "\n") + to
                    val hit = doc.matches(query).first { it.page == 1 && it.endPage == 2 }
                    check(doc.selection(hit) == query)
                    log("kmp_page=${hit.page} kmp_start=${hit.start} kmp_end_page=${hit.endPage} kmp_end=${hit.end}")
                }
                var bytes = 0L
                for (page in 1..index.size) {
                    val block = index[page]
                    check(bytes == block.byteOffset)
                    val data = block.text.toByteArray()
                    actual.update(data)
                    bytes += data.size
                    if (!block.continues && page != index.size) {
                        actual.update(separator)
                        bytes += separator.size
                    }
                }
                check(bytes == sample.bytes && actual.hex() == sample.sha)
                check(library.find(book.id) == book)
                log("reassembled_sha256=${sample.sha} bytes=$bytes blocks=${index.size} elapsed_ms=${SystemClock.elapsedRealtime()-start}")
            }
        }
    }
}
