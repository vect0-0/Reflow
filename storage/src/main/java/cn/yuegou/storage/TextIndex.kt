package cn.yuegou.storage

import java.io.Closeable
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
import java.security.MessageDigest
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

// Persist parser state at sparse byte checkpoints, not one object or string per source line.
private data class Checkpoint(
    val byte: Long, val page: Int = 1, val offset: Int = 0, val fence: Int = 0,
    val group: Int = 0, val kind: TextKind = TextKind.BODY, val heading: Boolean = false
)

private data class Structure(val points: List<Checkpoint>, val count: Int)

/** The cache key is the verified content digest, not the (renamable) staging file path. */
class TextIndex private constructor(
    private val source: RandomAccessFile,
    val encoding: String,
    private val structure: Structure,
    private val scanner: Scanner
) : Closeable {
    val size: Int get() = structure.count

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
    private var current = -1

    @Synchronized
    operator fun get(page: Int): TextBlock {
        require(page in 1..size) { "文本位置已失效" }
        val points = structure.points
        if (current < 0 || points[current].page > page || (current + 1 < points.size && page >= points[current + 1].page)) {
            val pos = points.binarySearchBy(page) { it.page }
            current = if (pos >= 0) pos else -pos - 2
        }
        val point = points[current]
        val offset = page - point.page
        hot[current]?.getOrNull(offset)?.let { return it }
        // Short lines can pack thousands of paragraphs into one checkpoint. Only
        // decode through the first viewport until another reader needs the rest.
        val limit = if (hot.isEmpty()) offset + 48 else Int.MAX_VALUE
        if (hot.size >= 3 && current !in hot) hot.remove(hot.keys.first())
        val result = ArrayList<TextBlock>()
        scanner.scan(source, point, result, limit)
        hot[current] = result
        return result[offset]
    }

    fun headingPages(): Sequence<Int> = sequence {
        for ((i, point) in structure.points.withIndex()) {
            if (point.heading) for (page in point.page until (structure.points.getOrNull(i+1)?.page ?: size+1)) {
                if (get(page).kind == TextKind.HEADING && get(page).lineOffset == 0) yield(page)
            }
        }
    }

    @Synchronized
    override fun close() {
        hot.clear()
        source.close()
    }

    companion object {
        private fun identity(name: String, key: String, markdown: Boolean, length: Long) =
            MessageDigest.getInstance("SHA-256").digest("$SCHEMA:$key:$name:$markdown:$length".toByteArray())

        private fun indexFile(cacheDir: File, digest: ByteArray) =
            File(File(cacheDir,"text-index"), digest.joinToString("") { "%02x".format(it) } + ".idx")

        // Only a fast path for the catalog count. Opening the reader still verifies the complete CRC.
        internal fun matchesCount(file: File, encoding: String, cacheDir: File, key: String,
                                  markdown: Boolean, pages: Int): Boolean {
            val digest = identity(encoding, key, markdown, file.length())
            return try {
                DataInputStream(indexFile(cacheDir, digest).inputStream()).use { input ->
                    val saved = ByteArray(digest.size)
                    input.readFully(saved)
                    digest.contentEquals(saved) && input.readInt() == pages
                }
            } catch (_: IOException) { false }
        }

        fun open(file: File, encoding: String?, cacheDir: File, key: String, markdown: Boolean): TextIndex {
            require(key.isNotBlank())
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
                    val cached = if (path.isFile) try {
                        readIndex(path, digest, length, skip)
                    } catch (_: IOException) { null }
                    catch (_: IllegalArgumentException) { null }
                    else null
                    if (cached != null) {
                        path.setLastModified(System.currentTimeMillis())
                        return TextIndex(source, name, cached, scanner)
                    }
                    val index = try { scanner.build(source, skip) }
                    catch (_: CharacterCodingException) { continue }
                    try { saveIndex(path, digest, index) }
                    catch (_: IOException) { /* The in-memory index remains valid when cache storage is full. */ }
                    return TextIndex(source, name, index, scanner)
                }
                throw IOException(INVALID_ENCODING)
            } catch (e: Throwable) {
                source.close()
                throw e
            }
        }
    }
}

private fun saveIndex(path: File, digest: ByteArray, index: Structure) {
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
            if (used > BUDGET) it.delete()
        }
    } finally { tmp.delete() }
}

private fun readIndex(path: File, digest: ByteArray, length: Long, skip: Int): Structure {
    val crc = CRC32()
    return DataInputStream(CheckedInputStream(path.inputStream().buffered(), crc)).use { input ->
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
        Structure(points, total)
    }
}

private class Scanner(name: String, private val length: Long, private val markdown: Boolean) {
    private val decoder = charset(name).newDecoder()
    private val stride = if (name.startsWith("UTF-16")) 2 else 1
    private val be = name == "UTF-16BE"
    private val utf8 = name == "UTF-8"
    private val bytes = ByteArray(WINDOW + 2 * FRAGMENT + 4)
    private val charset = charset(name)
    private val input = ByteBuffer.wrap(bytes)
    private val output = CharBuffer.allocate(FRAGMENT)

    private fun tableDivider(pos: Int, end: Int): Boolean {
        var start = pos
        if (newline(start,end) == 13) start += stride
        if (newline(start,end) == 10) start += stride
        var i = start
        while (i < end && i - start <= FRAGMENT && newline(i,end) == 0) i += stride
        if (i > end || i == start || i - start > FRAGMENT) return false
        val text = String(bytes,start,i-start,charset).trim()
        return '|' in text && text.trim('|').split('|').all {
            val dashes = it.trim().removePrefix(":").removeSuffix(":")
            dashes.isNotEmpty() && dashes.all { c -> c == '-' }
        }
    }

    fun build(source: RandomAccessFile, skip: Int): Structure {
        val points = ArrayList<Checkpoint>()
        var cursor = Checkpoint(skip.toLong())
        while (cursor.byte < length) {
            if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
            val next = scan(source, cursor, null)
            points.add(cursor.copy(heading = next.heading))
            cursor = next
        }
        return Structure(points, cursor.page - 1)
    }

    private fun newline(pos: Int, end: Int): Int {
        if (pos + stride > end) return 0
        if (stride == 2 && bytes[pos + if (be) 0 else 1] != 0.toByte()) return 0
        return when (bytes[pos + if (be) 1 else 0].toInt()) {
            10 -> 10
            13 -> 13
            else -> 0
        }
    }

    // Android ICU may consume a partial character on underflow. Restart the decoder only
    // at a complete character, so that checkpoints can be decoded independently on any API.
    private fun completePrefix(start: Int, end: Int): Int {
        if (utf8) {
            var cut = end
            while (cut > start && end - cut < 3 && (bytes[cut].toInt() and 0xc0) == 0x80) cut--
            return cut
        }
        if (stride == 2) {
            val high = bytes[end - if (be) 2 else 1].toInt() and 0xff
            return if (high in 0xd8..0xdb) end - 2 else end
        }
        // GB18030 lead and trail bytes overlap; walk forward from the previous known boundary.
        var cut = start
        while (cut < end) {
            val width = when {
                (bytes[cut].toInt() and 0xff) !in 0x81..0xfe -> 1
                bytes[cut + 1].toInt() in 0x30..0x39 -> 4
                else -> 2
            }
            if (cut + width > end) break
            cut += width
        }
        return cut
    }

    fun scan(source: RandomAccessFile, point: Checkpoint, destination: MutableList<TextBlock>?,
             limitBlocks: Int = Int.MAX_VALUE): Checkpoint {
        source.seek(point.byte)
        val count = minOf(bytes.size.toLong(), length - point.byte).toInt()
        source.readFully(bytes,0,count)
        var pos = 0
        var page = point.page
        var offset = point.offset
        var fence = point.fence
        var group = point.group
        var kind = point.kind
        var heading = false
        while (pos < WINDOW && pos < count && page - point.page < limitBlocks) {
            val start = pos
            val limit = minOf(count, pos + FRAGMENT)
            while (pos < limit && newline(pos, count) == 0) pos += stride
            if (pos > count) throw CharacterCodingException()
            val separator = newline(pos,count)
            val split = separator == 0 && point.byte + pos < length
            if (split) pos = completePrefix(start, pos)
            input.limit(pos)
            input.position(start)
            output.clear()
            val status = decoder.reset().decode(input,output,true)
            if (status.isError) status.throwException()
            if (status.isOverflow || input.hasRemaining()) throw CharacterCodingException()
            val flushed = decoder.flush(output)
            if (flushed.isError) flushed.throwException()
            if (flushed.isOverflow) throw CharacterCodingException()
            if (pos == start && separator == 0) throw CharacterCodingException()
            output.flip()
            for (i in 0 until output.limit()) if (output[i] == '\u0000') throw IOException("不是有效文本")
            val text = if (destination != null || markdown) output.toString() else ""
            if (markdown && offset == 0) {
                val t = text.trimStart()
                val marker = t.firstOrNull()
                val prev = kind
                kind = when {
                    fence == 1 -> {
                        if (t.trimEnd().endsWith("$$")) fence = 0
                        TextKind.MATH
                    }
                    fence != 0 -> {
                        val close = if (fence > 0) '`' else '~'
                        if (marker == close && t.trimEnd().let { it.length >= kotlin.math.abs(fence) && it.all { c -> c == close } }) {
                            fence = 0
                            TextKind.FENCE
                        } else TextKind.CODE
                    }
                    t.startsWith("```") || t.startsWith("~~~") -> {
                        fence = t.takeWhile { it == marker }.length * if (marker == '~') -1 else 1
                        group = page
                        TextKind.FENCE
                    }
                    t.startsWith("$$") -> {
                        if (!t.drop(2).trimEnd().endsWith("$$")) fence = 1
                        group = page
                        TextKind.MATH
                    }
                    marker == '#' && t.takeWhile { it == '#' }.length.let { it in 1..6 && (it == t.length || t[it].isWhitespace()) } -> {
                        heading = true
                        TextKind.HEADING
                    }
                    marker == '>' -> TextKind.QUOTE
                    t.indices.any { t[it] == '|' && (it == 0 || t[it-1] != '\\') } &&
                        (prev == TextKind.TABLE || separator != 0 && tableDivider(pos,count)) -> {
                        if (prev != TextKind.TABLE) group = page
                        TextKind.TABLE
                    }
                    else -> TextKind.BODY
                }
                if (kind == TextKind.BODY || kind == TextKind.HEADING || kind == TextKind.QUOTE) group = 0
            }
            destination?.add(TextBlock(text, point.byte + start, offset, split, kind, group))
            offset = if (split) offset + output.limit() else 0
            page++
            if (separator != 0) {
                pos += stride
                if (separator == 13 && newline(pos,count) == 10) pos += stride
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
