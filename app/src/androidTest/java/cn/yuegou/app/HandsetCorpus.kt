package cn.yuegou.app

import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import cn.yuegou.engine.TextDocument
import cn.yuegou.storage.Book
import cn.yuegou.storage.BookFormat
import cn.yuegou.storage.Library
import cn.yuegou.storage.PdfPosition
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.security.MessageDigest
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking

/** Only the named A00 fixtures staged and hash checked by the host runner. */
internal class HandsetCorpus(
    private val cache: File, private val library: Library, private val args: Bundle,
    private val log: (String) -> Unit
) {
    val sample = requireNotNull(args.getString("sample"))
    val title = "A00-$sample"
    private val directory = File(cache,"v21-measure")
    private val pages = mapOf("paper.pdf" to 68,"pages.pdf" to 10000,"large.pdf" to 254,
        "mixed.pdf" to 48,"protected.pdf" to 65,"scan.pdf" to 1)
    val text = when (sample) {
        "readme.md" -> "val t = 21"
        "record.txt" -> "延迟 21ms"
        "long.txt" -> "跨界定位"
        "article.html" -> "比较不同配置"
        else -> null
    }
    val image = sample in setOf("large.pdf","protected.pdf","scan.pdf")
    // The two A00 headings start with "# "; source offset 2 is the first visible glyph.
    val firstVisibleOffset = if (sample == "article.html" || sample == "readme.md") 2 else 0
    val mode = args.getString("mode")
    private val digest = requireNotNull(args.getString("fixtureHash"))
    private val file = File(directory,title)

    fun prepare(): Book {
        require(sample in pages || text != null)
        require(digest.matches(Regex("[0-9a-f]{64}")))
        require(file.isFile && file.length() == args.getString("fixtureBytes")?.toLong())
        val existing = library.list().filter { it.name == title || it.id == digest }
        var book = if (existing.isNotEmpty()) existing.single() else {
            check(mode == "warm" || mode == "conversion") { "Import the verified sample in the warm group first" }
            val start = SystemClock.elapsedRealtime()
            val saved = if (sample == "article.html") publishArticle() else runBlocking {
                val key = if (sample == "protected.pdf") "test21".toCharArray() else null
                try { library.collect(Uri.fromFile(file),key) } finally { key?.fill('\u0000') }
            }
            log("import_ms=" + (SystemClock.elapsedRealtime()-start))
            saved
        }
        check(book.name == title)
        if (sample == "long.txt") {
            check(digest == "8231a124e56aabb5586068d826eba60da56b1a082eff0a7c31017dce8eb57522")
            check(book.id == digest && book.digest == digest && book.format == BookFormat.TXT)
            if (mode == "warm" && book.revision == 0L && (book.encoding != "UTF-8" || book.pages != 2443)) {
                val before = book
                val start = SystemClock.elapsedRealtime()
                book = runBlocking { library.collect(Uri.fromFile(file), encoding = "UTF-8") }
                log("reselect_ms=" + (SystemClock.elapsedRealtime() - start))
                check(book.itemId == before.itemId && book.lastOpened == before.lastOpened && book.revision == 1L)
            }
            check(book.revision in 0L..1L && book.encoding == "UTF-8" && book.pages == 2443)
        } else check(book.revision == 0L)
        if (sample == "article.html") {
            check(book.format == BookFormat.WEB && book.url?.matches(Regex("http://127[.]0[.]0[.]1:[0-9]+/A00-$digest")) == true)
            check(book.missing.isEmpty())
            val assets = File(library.file(book).parentFile,"assets")
            repeat(8) { n ->
                val src = File(directory,"A00-$n.png")
                check(src.length() > 0 && File(assets,"$n.img").length() == src.length())
            }
        } else check(book.id == digest && book.digest == digest)
        if (mode == "conversion") {
            log("verified_sample=$sample fixture_sha256=$digest mode=$mode")
            return book
        }
        if (sample in pages) {
            check(book.pages == pages.getValue(sample) && book.encrypted == (sample == "protected.pdf"))
            if (book.page != 1 || library.pdfPosition(book)?.let { it.zoom != 1f || it.left != 0f } == true)
                library.progress(book,PdfPosition(1,1f,.5f,0f,0f,0f,1f,1f,"width"))
        } else {
            if (mode == "warm" && sample in setOf("record.txt", "article.html") &&
                (book.page != 1 || book.offset != 0)) {
                log("fixture_start_page=${book.page} fixture_start_offset=${book.offset}")
                library.progress(book, 1, 0)
                book = library.list().single { it.id == book.id }
            }
            check(book.page == 1 && (book.offset == 0 || book.offset == firstVisibleOffset))
            if (mode == "warm") library.textIndex(book).use { index ->
                check(index.size == book.pages)
                if (firstVisibleOffset != 0) {
                    val heading = index[1].text
                    check(heading.startsWith("# "))
                    val line = TextDocument.markdown(heading, index[1].continues)
                    check(line.source(0) == firstVisibleOffset && line.display(firstVisibleOffset) == 0)
                }
                if (sample == "long.txt") {
                    check(index[index.size].text.length == 9)
                    val actual = MessageDigest.getInstance("SHA-256")
                    for (page in 1..index.size) actual.update(index[page].text.toByteArray())
                    check(actual.digest().joinToString("") { "%02x".format(it) } == digest)
                    log("reassembled_sha256=$digest")
                }
                log("indexed_blocks=" + index.size + " last_block_chars=" + index[index.size].text.length)
            }
        }
        log("verified_sample=$sample fixture_sha256=$digest mode=$mode")
        return book
    }

    // Scope invalidation to this verified synthetic book. Never clear application caches.
    fun invalidate(book: Book) {
        check(mode == "miss" && book.name == title && !book.encrypted)
        val path = if (book.format == BookFormat.PDF) {
            File(cache,"pdf-pages/${book.id}/2-${book.revision}-${book.digest}")
        } else {
            val identity = "3:${book.digest}:${book.encoding}:${book.format != BookFormat.TXT}:${library.file(book).length()}"
            val hash = MessageDigest.getInstance("SHA-256").digest(identity.toByteArray())
            File(cache,"text-index/" + hash.joinToString("") { "%02x".format(it) } + ".idx")
        }
        check(path.exists() && path.deleteRecursively() && !path.exists()) { "No synthetic cache invalidated" }
    }

    private fun publishArticle(): Book {
        val server = ServerSocket(0,8,InetAddress.getByName("127.0.0.1"))
        val worker = thread(isDaemon=true) {
            while (!server.isClosed) {
                val connection = try { server.accept() } catch (e: java.net.SocketException) {
                    if (server.isClosed) break else throw e
                }
                connection.use { socket ->
                    socket.soTimeout = 5000
                    val reader = socket.getInputStream().bufferedReader()
                    val uri = reader.readLine()?.split(' ')?.getOrNull(1) ?: return@use
                    while (!reader.readLine().isNullOrEmpty()) Unit
                    val source = when {
                        uri == "/A00-$digest" -> file
                        uri.matches(Regex("/[0-7][.]png")) -> File(directory,"A00-" + uri.drop(1))
                        else -> return@use
                    }
                    val type = if (source == file) "text/html; charset=UTF-8" else "image/png"
                    val out = socket.getOutputStream()
                    out.write(("HTTP/1.1 200 OK\r\nContent-Type: $type\r\nContent-Length: " +
                        source.length() + "\r\nConnection: close\r\n\r\n").toByteArray())
                    source.inputStream().use { it.copyTo(out) }
                }
            }
        }
        try {
            val link = library.addLink("http://127.0.0.1:${server.localPort}/A00-$digest",title)
            return runBlocking { saveOffline(library,link,cache,null) {} }
        } finally {
            server.close()
            worker.join(5000)
        }
    }
}
