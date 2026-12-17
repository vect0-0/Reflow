package cn.yuegou.storage

import java.io.Closeable
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.util.TreeMap
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.zip.CRC32
import java.util.zip.CheckedInputStream
import java.util.zip.CheckedOutputStream

/** A page is one logical line or a bounded fragment of a long one. Offsets are UTF-16. */
data class TextBlock(
    val text: String,
    val byteOffset: Long,
    val lineOffset: Int,
    val continues: Boolean,
    val kind: TextKind,
    val group: Int
)

enum class TextKind { BODY, CODE, FENCE, MATH, TABLE, QUOTE, HEADING }

private const val SCHEMA = 3
private const val CHECKPOINT_BYTES = 26
private const val WINDOW = 16 * 1024
private const val FRAGMENT = 4096
private const val BUDGET = 48L * 1024 * 1024
private const val SEEK_BUDGET = BUDGET / 12
private const val SEEK_INTERVAL = 16

// Persist parser state at sparse byte checkpoints, not one object or string per source line.
private data class Checkpoint(
    val byte: Long, val page: Int = 1, val offset: Int = 0, val fence: Int = 0,
    val group: Int = 0, val kind: TextKind = TextKind.BODY, val heading: Boolean = false
)

private data class Structure(val points: List<Checkpoint>, val count: Int)

private data class TextStamp(val key: Any?, val size: Long, val modified: FileTime) {
    fun verify(file: File, source: RandomAccessFile) {
        if (source.length() != size || stamp(file) != this)
            throw IOException("资料版本已更改，请重新打开")
    }
}

private fun stamp(file: File): TextStamp {
    val attrs = Files.readAttributes(file.toPath(),BasicFileAttributes::class.java)
    return TextStamp(attrs.fileKey(),attrs.size(),attrs.lastModifiedTime())
}

// Reader, search cursor and background completion share a single traversal per version.
// Each step holds this job's lock for one bounded window, never the catalog lock.
private class Rebuild(skip: Int, sparse: Structure?) {
    class PastEnd : IOException("文本段数已更改，请返回书架重新打开")
    private class Window(val start: Checkpoint, var next: Checkpoint? = null)
    private val windows = TreeMap<Int, Window>()
    val result = CompletableFuture<Structure>()

    init {
        windows[1] = Window(Checkpoint(skip.toLong()))
        sparse?.points?.forEach { windows[it.page] = Window(it.copy(heading = false)) }
    }

    @Synchronized private fun advance(window: Window, source: RandomAccessFile, scanner: Scanner): Checkpoint {
        window.next?.let { return it }
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
        if (window.start.byte >= scanner.length) throw PastEnd()
        val next = scanner.scan(source,window.start,null)
        val start = next.copy(heading = false)
        if (windows.getOrPut(start.page) { Window(start) }.start != start)
            throw IOException("文本索引已失效，请重新打开")
        window.next = next
        return next
    }

    fun locate(page: Int, source: RandomAccessFile, scanner: Scanner, closed: () -> Boolean = { false }): Checkpoint {
        while (true) {
            if (closed()) throw InterruptedIOException()
            val window = synchronized(this) { requireNotNull(windows.floorEntry(page)).value }
            if (advance(window,source,scanner).page > page) return window.start
        }
    }

    fun build(source: RandomAccessFile, scanner: Scanner): Structure {
        val points = ArrayList<Checkpoint>()
        var window = synchronized(this) { windows.getValue(1) }
        while (window.start.byte < scanner.length) {
            val next = advance(window,source,scanner)
            points.add(window.start.copy(heading = next.heading))
            window = synchronized(this) { windows.getValue(next.page) }
        }
        return Structure(points,window.start.page - 1)
    }

    fun await(): Structure = try {
        result.get()
    } catch (failure: ExecutionException) {
        throw failure.cause ?: failure
    }

    fun fail(path: File, failure: Throwable) {
        active.remove(path,this)
        result.completeExceptionally(failure)
    }

    fun finish(path: File, seek: File, digest: ByteArray, skip: Int, file: File, original: TextStamp,
               input: RandomAccessFile, scanner: Scanner) {
        original.verify(file,input)
        // A previous owner may have published between our cache read and election.
        val full = loadIndex(path,digest,scanner.length,skip) ?: build(input,scanner).also { index ->
            original.verify(file,input)
            try {
                saveIndex(path,digest,index,BUDGET - SEEK_BUDGET)
                if (index.points.size > SEEK_INTERVAL) {
                    val subset = index.points.filterIndexed { i,_ -> i % SEEK_INTERVAL == 0 }
                    saveIndex(seek,digest,Structure(subset,index.count),SEEK_BUDGET)
                }
            } catch (_: IOException) { /* Keep the verified in-memory structure. */ }
        }
        active.remove(path,this)
        result.complete(full)
    }

    companion object {
        val active = ConcurrentHashMap<File,Rebuild>()
        val worker = Executors.newSingleThreadExecutor { r -> Thread(r,"text-index").apply { isDaemon = true } }
    }
}

/** Only reuse the decoded sparse table if the complete checked file still matches. */
private object Structures {
    private class Entry(val bytes: ByteArray, val index: Structure) {
        val cost = bytes.size + index.points.size * 64 + 256
    }
    private const val LIMIT = 4 * 1024 * 1024
    private val recent = LinkedHashMap<File,Entry>(4,.75f,true)
    private var bytes = 0

    @Synchronized fun clear() {
        recent.clear()
        bytes = 0
    }

    @Synchronized fun find(path: File, raw: ByteArray): Structure? =
        recent[path]?.takeIf { it.bytes.contentEquals(raw) }?.index

    @Synchronized fun remember(path: File, raw: ByteArray, index: Structure) {
        val entry = Entry(raw,index)
        if (entry.cost > LIMIT) return
        bytes -= recent.put(path,entry)?.cost ?: 0
        bytes += entry.cost
        while (bytes > LIMIT) bytes -= recent.remove(recent.keys.first())!!.cost
    }
}

/** The cache key is the verified content digest, not the (renamable) staging file path. */
class TextIndex private constructor(
    private val source: RandomAccessFile,
    val encoding: String,
    @Volatile private var structure: Structure,
    private val scanner: Scanner,
    private val file: File,
    private val original: TextStamp,
    val cacheHit: Boolean,
    private val sequential: Boolean = false,
    @Volatile private var rebuild: Rebuild? = null
) : Closeable {
    val size: Int get() = structure.count
    val complete: Boolean get() = rebuild == null

    /** Wait off the UI thread before allowing a provisional reader to write anchors. */
    fun awaitComplete() {
        val pending = rebuild ?: return
        val full = pending.await()
        if (full.count != size) throw IOException("文本段数已更改，请重新打开")
        structure = full
        rebuild = null
    }

    /** The search cursor shares only immutable checkpoints, never the reader's seek or LRU. */
    fun cursor(): TextIndex {
        val other = RandomAccessFile(file,"r")
        try {
            original.verify(file,other)
            val pending = rebuild
            return TextIndex(other,encoding,structure,Scanner(encoding,scanner.length,scanner.markdown),
                file,original,cacheHit,true,pending)
        } catch (e: Throwable) {
            other.close()
            throw e
        }
    }

    internal fun reliableThrough(recordedSize: Int): Int {
        if (recordedSize == size) return size
        // Beyond the first split line a different fragment count can shift every later page.
        for (page in 1..size) {
            if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
            if (get(page).continues) return page
        }
        return size
    }

    // A manual encoding correction changes character offsets, never the original bytes.
    internal fun mapFrom(before: TextIndex, page: Int, offset: Int): Pair<Int, Int>? {
        if (page !in 1..before.size) return null
        val from = before[page]
        if (offset !in 0..from.text.length || from.text.getOrNull(offset)?.isLowSurrogate() == true) return null
        if (before.encoding == encoding) return page to offset
        val byte = from.byteOffset + from.text.substring(0,offset).toByteArray(charset(before.encoding)).size
        var lo = 1
        var hi = size
        while (lo < hi) {
            val mid = lo + (hi - lo + 1) / 2
            if (get(mid).byteOffset <= byte) lo = mid else hi = mid - 1
        }
        val to = get(lo)
        val count = byte - to.byteOffset
        val encoded = to.text.toByteArray(charset(encoding))
        if (count !in 0L..encoded.size.toLong()) return null
        val prefix = String(encoded,0,count.toInt(),charset(encoding))
        if (!to.text.startsWith(prefix) || prefix.toByteArray(charset(encoding)).size.toLong() != count) return null
        return lo to prefix.length
    }

    internal fun selected(start: Pair<Int,Int>, end: Pair<Int,Int>): String? {
        if (end.first < start.first || start.first == end.first && end.second <= start.second) return null
        val result = StringBuilder()
        for (page in start.first..end.first) {
            val block = get(page)
            result.append(block.text, if (page == start.first) start.second else 0,
                if (page == end.first) end.second else block.text.length)
            if (page < end.first && !block.continues) result.append('\n')
            if (result.length > 128 * 1024) return null
        }
        return result.toString()
    }
    private val hot = LinkedHashMap<Int, List<TextBlock>>(4, .75f, true)
    private var current = 0
    @Volatile private var closed = false

    @Synchronized
    operator fun get(page: Int): TextBlock {
        require(page in 1..size) { "文本位置已失效" }
        hot[current]?.getOrNull(page - current)?.let { return it }
        val pending = rebuild
        if (pending?.result?.isDone == true) awaitComplete()
        val point = if (pending != null && !complete) pending.locate(page,source,scanner) { closed } else {
            val points = structure.points
            val pos = points.binarySearchBy(page) { it.page }
            points[if (pos >= 0) pos else -pos - 2]
        }
        current = point.page
        val offset = page - point.page
        hot[current]?.getOrNull(offset)?.let { return it }
        // Short lines can pack thousands of paragraphs into one checkpoint. Only
        // decode through the first viewport until another reader needs the rest.
        val limit = if (!sequential && hot.isEmpty()) offset + 48 else Int.MAX_VALUE
        if (hot.size >= (if (sequential) 1 else 3) && current !in hot) hot.remove(hot.keys.first())
        val result = ArrayList<TextBlock>()
        scanner.scan(source, point, result, limit)
        hot[current] = result
        return result[offset]
    }

    fun headingPages(): Sequence<Int> = sequence {
        awaitComplete()
        for ((i, point) in structure.points.withIndex()) {
            if (point.heading) for (page in point.page until (structure.points.getOrNull(i+1)?.page ?: size+1)) {
                if (get(page).kind == TextKind.HEADING && get(page).lineOffset == 0) yield(page)
            }
        }
    }

    override fun close() {
        closed = true
        synchronized(this) {
            hot.clear()
            source.close()
        }
    }

    companion object {
        fun trimStructures() = Structures.clear()

        private fun identity(name: String, key: String, markdown: Boolean, length: Long) =
            MessageDigest.getInstance("SHA-256").digest("$SCHEMA:$key:$name:$markdown:$length".toByteArray())

        private fun indexFile(cacheDir: File, digest: ByteArray) =
            File(File(cacheDir,"text-index"), digest.joinToString("") { "%02x".format(it) } + ".idx")

        // Only a fast path for the catalog count. Opening the reader still verifies the complete CRC.
        internal fun matchesCount(file: File, encoding: String, cacheDir: File, key: String,
                                  markdown: Boolean, pages: Int, allowMissing: Boolean = false): Boolean {
            val length = file.length()
            val digest = identity(encoding, key, markdown, length)
            val index = indexFile(cacheDir,digest)
            return try {
                DataInputStream(index.inputStream()).use { input ->
                    val saved = ByteArray(digest.size)
                    input.readFully(saved)
                    if (!digest.contentEquals(saved)) return allowMissing
                    if (input.readInt() == pages) return true
                    if (!allowMissing) return false
                    // A corrupt count must not force synchronous reconstruction before first paint.
                    val header = ByteArray(minOf(length,3L).toInt())
                    DataInputStream(file.inputStream()).use { it.readFully(header) }
                    val skip = encodings(header,encoding).firstOrNull()?.second ?: return false
                    loadIndex(index,digest,length,skip)?.count?.let { it == pages } ?: true
                }
            } catch (_: IOException) { allowMissing }
        }

        fun open(file: File, encoding: String?, cacheDir: File, key: String, markdown: Boolean): TextIndex =
            open(file,encoding,cacheDir,key,markdown,0,0)

        internal fun open(file: File, encoding: String?, cacheDir: File, key: String,
                          markdown: Boolean, pages: Int, first: Int): TextIndex {
            require(key.isNotBlank())
            val progressive = pages > 0
            if (progressive) require(encoding != null && first in 1..pages)
            val original = stamp(file)
            val source = RandomAccessFile(file, "r")
            try {
                val length = source.length()
                val header = ByteArray(minOf(3L, length).toInt())
                source.readFully(header)
                for ((name, skip) in encodings(header, encoding)) {
                    if (length <= skip) throw IOException("文件为空或不是有效文本")
                    val scanner = Scanner(name, length, markdown)
                    val digest = identity(name, key, markdown, length)
                    val path = indexFile(cacheDir, digest)
                    val cached = loadIndex(path,digest,length,skip)
                    if (cached != null) {
                        if (progressive && cached.count != pages) throw IOException("文本段数已更改，请重新打开")
                        path.setLastModified(System.currentTimeMillis())
                        return TextIndex(source, name, cached, scanner, file, original, true)
                    }
                    val seek = File(File(cacheDir,"text-seek"),path.name)
                    val sparse = if (progressive) loadIndex(seek,digest,length,skip)?.takeIf { it.count == pages } else null
                    val candidate = Rebuild(skip,sparse)
                    val job = Rebuild.active.putIfAbsent(path,candidate) ?: candidate
                    if (job === candidate) {
                        try {
                            if (progressive) {
                                original.verify(file,source)
                                try {
                                    job.locate(first,source,scanner)
                                } catch (stale: Rebuild.PastEnd) {
                                    // A stale resume point cannot be displayed. Publish the checked count so
                                    // the next catalog open can repair the mapping instead of failing forever.
                                    job.finish(path,seek,digest,skip,file,original,source,scanner)
                                    throw stale
                                }
                                Rebuild.worker.execute {
                                    try {
                                        RandomAccessFile(file,"r").use {
                                            job.finish(path,seek,digest,skip,file,original,it,Scanner(name,length,markdown))
                                        }
                                    } catch (failure: Throwable) { job.fail(path,failure) }
                                }
                            } else job.finish(path,seek,digest,skip,file,original,source,scanner)
                        } catch (failure: Throwable) {
                            job.fail(path,failure)
                            if (progressive) throw failure
                        }
                    }
                    if (progressive) {
                        if (job !== candidate) {
                            original.verify(file,source)
                            job.locate(first,source,scanner)
                        }
                        return TextIndex(source,name,Structure(emptyList(),pages),scanner,file,original,false,rebuild = job)
                    }
                    val index = try { job.await() } catch (_: CharacterCodingException) { continue }
                    return TextIndex(source,name,index,scanner,file,original,false)
                }
                throw IOException(INVALID_ENCODING)
            } catch (e: Throwable) {
                source.close()
                throw e
            }
        }
    }
}

private fun loadIndex(path: File, digest: ByteArray, length: Long, skip: Int): Structure? =
    if (path.isFile) try { readIndex(path,digest,length,skip) }
    catch (_: IOException) { null }
    catch (_: IllegalArgumentException) { null }
    else null

private fun saveIndex(path: File, digest: ByteArray, index: Structure, budget: Long) {
    val folder = requireNotNull(path.parentFile)
    folder.mkdirs()
    val tmp = File.createTempFile("build", ".tmp", folder)
    try {
        val crc = CRC32()
        DataOutputStream(CheckedOutputStream(tmp.outputStream().buffered(), crc)).use { out ->
            out.write(digest)
            out.writeInt(index.count)
            out.writeInt(index.points.size)
            for (p in index.points) {
                out.writeLong(p.byte)
                out.writeInt(p.page)
                out.writeInt(p.offset)
                out.writeInt(p.fence)
                out.writeInt(p.group)
                out.writeByte(p.kind.ordinal)
                out.writeBoolean(p.heading)
            }
            out.writeLong(crc.value)
        }
        Files.move(tmp.toPath(),path.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING)
        var used = 0L
        folder.listFiles()?.filter { it.extension == "idx" }?.sortedByDescending { it.lastModified() }?.forEach {
            used += it.length()
            if (used > budget) it.delete()
        }
    } finally { tmp.delete() }
}

private fun readIndex(path: File, digest: ByteArray, length: Long, skip: Int): Structure {
    val byteCount = path.length()
    val raw = if (byteCount in 48..1024L * 1024) ByteArray(byteCount.toInt()).also { bytes ->
        DataInputStream(path.inputStream()).use { stream ->
            stream.readFully(bytes)
            require(stream.read() == -1)
        }
        require(bytes.copyOf(digest.size).contentEquals(digest))
        // Exact equality includes the header and the verified trailing CRC; mtime is not sufficient.
        Structures.find(path,bytes)?.let { return it }
    } else null
    val crc = CRC32()
    val stream = raw?.let { ByteArrayInputStream(it) } ?: path.inputStream().buffered()
    return DataInputStream(CheckedInputStream(stream, crc)).use { input ->
        require(ByteArray(digest.size).also(input::readFully).contentEquals(digest))
        val total = input.readInt()
        val count = input.readInt()
        require(total > 0 && count in 1..(1 + length / WINDOW) && path.length() == 48L + count.toLong() * CHECKPOINT_BYTES)
        val points = ArrayList<Checkpoint>(count)
        // Feed CRC32 whole batches rather than issuing seven checked reads per record.
        val batch = ByteBuffer.allocate(minOf(count,512) * CHECKPOINT_BYTES)
        batch.limit(0)
        repeat(count) {
            if (!batch.hasRemaining()) {
                batch.clear()
                batch.limit(minOf(count-it,512) * CHECKPOINT_BYTES)
                input.readFully(batch.array(),0,batch.limit())
            }
            val p = Checkpoint(batch.long,batch.int,batch.int,batch.int,
                batch.int,TextKind.entries.getOrNull(batch.get().toInt()) ?: throw IOException(),batch.get().toInt() != 0)
            require(p.page in 1..total && p.byte in skip until length && p.offset >= 0)
            if (it == 0) require(p.page == 1 && p.byte == skip.toLong())
            else require(p.page > points.last().page && p.byte >= points.last().byte + WINDOW)
            points.add(p)
        }
        require(crc.value == input.readLong())
        Structure(points, total).also { if (raw != null) Structures.remember(path,raw,it) }
    }
}

private class Scanner(name: String, val length: Long, val markdown: Boolean) {
    private val decoder = charset(name).newDecoder()
    private val stride = if (name.startsWith("UTF-16")) 2 else 1
    private val utf8 = name == "UTF-8"
    private val bytes = ByteArray(WINDOW + 2 * FRAGMENT + 4)
    private val input = ByteBuffer.wrap(bytes)
    private val output = CharBuffer.allocate(bytes.size)
    private val chars = output.array()

    private fun tableDivider(pos: Int, end: Int): Boolean {
        var start = pos
        if (start < end && chars[start] == '\r') start++
        if (start < end && chars[start] == '\n') start++
        var i = start
        var pipe = false
        while (i < end && i - start <= FRAGMENT / stride && chars[i] != '\r' && chars[i] != '\n') {
            if (chars[i++] == '|') pipe = true
        }
        if (!pipe || i - start > FRAGMENT / stride) return false
        while (i > start && chars[i-1].isWhitespace()) i--
        while (start < i && chars[start].isWhitespace()) start++
        while (start < i && chars[start] == '|') start++
        while (i > start && chars[i-1] == '|') i--
        if (i == start) return false
        while (start < i) {
            while (start < i && chars[start].isWhitespace()) start++
            if (start < i && chars[start] == ':') start++
            val firstDash = start
            while (start < i && chars[start] == '-') start++
            if (start == firstDash) return false
            if (start < i && chars[start] == ':') start++
            while (start < i && chars[start].isWhitespace()) start++
            if (start < i && chars[start++] != '|') return false
        }
        return true
    }

    // Advance only at known code point boundaries. A GB18030 four-byte code can
    // represent either a BMP character or a surrogate pair.
    private fun width(pos: Int, c: Char): Int = when {
        stride == 2 -> if (c.isHighSurrogate()) 4 else 2
        c < '\u0080' -> 1
        utf8 -> if (c < '\u0800') 2 else if (c.isHighSurrogate()) 4 else 3
        (bytes[pos].toInt() and 0xff) !in 0x81..0xfe -> 1
        bytes[pos + 1].toInt() in 0x30..0x39 -> 4
        else -> 2
    }

    fun scan(source: RandomAccessFile, point: Checkpoint, destination: MutableList<TextBlock>?,
             limitBlocks: Int = Int.MAX_VALUE): Checkpoint {
        source.seek(point.byte)
        val count = minOf(bytes.size.toLong(), length - point.byte).toInt()
        source.readFully(bytes,0,count)
        // Decode the entire window once. A trailing partial character belongs
        // to the lookahead only and is read again from the next checkpoint.
        val eof = point.byte + count == length
        input.clear()
        input.limit(count)
        output.clear()
        val status = decoder.reset().decode(input,output,eof)
        if (status.isError) status.throwException()
        if (status.isOverflow || eof && input.hasRemaining()) throw CharacterCodingException()
        if (eof) {
            val flushed = decoder.flush(output)
            if (flushed.isError) flushed.throwException()
            if (flushed.isOverflow) throw CharacterCodingException()
        }
        val end = output.position()
        var charPos = 0
        var pos = 0
        var page = point.page
        var offset = point.offset
        var fence = point.fence
        var group = point.group
        var kind = point.kind
        var heading = false
        while (pos < WINDOW && pos < count && page - point.page < limitBlocks) {
            val start = pos
            val from = charPos
            var pipe = false
            while (charPos < end) {
                val c = chars[charPos]
                if (c == '\r' || c == '\n') break
                if (c == '\u0000') throw IOException("不是有效文本")
                val next = pos + width(pos,c)
                if (next > start + FRAGMENT) break
                if (markdown && c == '|' && (charPos == from || chars[charPos-1] != '\\')) pipe = true
                charPos += if (c.isHighSurrogate()) 2 else 1
                pos = next
            }
            if (charPos == end && pos != count || pos > count) throw CharacterCodingException()
            val separator = charPos < end && (chars[charPos] == '\n' || chars[charPos] == '\r')
            val split = !separator && point.byte + pos < length
            if (pos == start && !separator) throw CharacterCodingException()
            if (markdown && offset == 0) {
                var first = from
                while (first < charPos && chars[first].isWhitespace()) first++
                val marker = if (first < charPos) chars[first] else '\u0000'
                var run = first
                while (run < charPos && chars[run] == marker) run++
                val n = run - first
                var last = charPos
                while (last > first && chars[last-1].isWhitespace()) last--
                val prev = kind
                kind = when {
                    fence == 1 -> {
                        if (last - first >= 2 && chars[last-1] == '$' && chars[last-2] == '$') fence = 0
                        TextKind.MATH
                    }
                    fence != 0 -> {
                        val close = if (fence > 0) '`' else '~'
                        if (marker == close && n >= kotlin.math.abs(fence) && run == last) {
                            fence = 0
                            TextKind.FENCE
                        } else TextKind.CODE
                    }
                    (marker == '`' || marker == '~') && n >= 3 -> {
                        fence = if (marker == '~') -n else n
                        group = page
                        TextKind.FENCE
                    }
                    marker == '$' && n >= 2 -> {
                        if (last - first < 4 || chars[last-1] != '$' || chars[last-2] != '$') fence = 1
                        group = page
                        TextKind.MATH
                    }
                    marker == '#' && n in 1..6 && (run == charPos || chars[run].isWhitespace()) -> {
                        heading = true
                        TextKind.HEADING
                    }
                    marker == '>' -> TextKind.QUOTE
                    pipe && (prev == TextKind.TABLE || separator && tableDivider(charPos,end)) -> {
                        if (prev != TextKind.TABLE) group = page
                        TextKind.TABLE
                    }
                    else -> TextKind.BODY
                }
                if (kind == TextKind.BODY || kind == TextKind.HEADING || kind == TextKind.QUOTE) group = 0
            }
            destination?.add(TextBlock(String(chars,from,charPos-from), point.byte + start, offset, split, kind, group))
            offset = if (split) offset + (charPos - from) else 0
            page++
            if (separator) {
                pos += stride
                if (chars[charPos++] == '\r' && charPos < end && chars[charPos] == '\n') {
                    pos += stride
                    charPos++
                }
                if (point.byte + pos == length) {
                    destination?.add(TextBlock("", length, 0, false, TextKind.BODY, 0))
                    page++
                }
            }
            if (page < 0 || offset < 0) throw IOException("文本位置超出范围")
        }
        return Checkpoint(point.byte + pos, page, offset, fence, group, kind, heading)
    }
}
