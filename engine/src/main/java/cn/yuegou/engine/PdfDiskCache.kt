package cn.yuegou.engine

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.zip.CRC32

/** Rebuildable only. The document, version and parser version scope every entry. */
class PdfDiskCache internal constructor(cacheDir: File, id: String, revision: Long, digest: String) {
    private val root = File(cacheDir, "pdf-pages")
    private val dir = File(root, "$id/2-$revision-$digest")

    companion object {
        private const val LIMIT = 64L * 1024 * 1024
        private const val ENTRY_LIMIT = 2 * 1024 * 1024
        private const val SEGMENT_PAGES = 32
        private val hash = Regex("[0-9a-f]{64}")
        private val writer = ThreadPoolExecutor(0, 1, 10, TimeUnit.SECONDS,
            ArrayBlockingQueue(2), ThreadPoolExecutor.DiscardOldestPolicy())
        private var written = LIMIT

        fun forReading(cacheDir: File, id: String, revision: Long, digest: String,
                       encrypted: Boolean, preview: Boolean): PdfDiskCache? {
            if (encrypted || preview || !hash.matches(id) || !hash.matches(digest) || revision < 0) return null
            return PdfDiskCache(cacheDir, id, revision, digest)
        }
    }

    private fun read(name: String): ByteArray? = try {
        val file = File(dir, name)
        if (file.length() !in 8L..ENTRY_LIMIT.toLong() + 8) null else {
            val bytes = DataInputStream(file.inputStream()).use { stream ->
                val checksum = stream.readLong()
                val payload = ByteArray(stream.available().coerceAtMost(ENTRY_LIMIT))
                stream.readFully(payload)
                require(CRC32().apply { update(payload) }.value == checksum)
                payload
            }
            file.setLastModified(System.currentTimeMillis())
            bytes
        }
    } catch (_: Exception) { null }

    private fun write(name: String, bytes: ByteArray) {
        if (bytes.size > ENTRY_LIMIT) return
        try {
            dir.mkdirs()
            val tmp = File.createTempFile("part", ".tmp", dir)
            try {
                DataOutputStream(tmp.outputStream()).use {
                    it.writeLong(CRC32().apply { update(bytes) }.value)
                    it.write(bytes)
                }
                Files.move(tmp.toPath(), File(dir, name).toPath(), StandardCopyOption.ATOMIC_MOVE)
            } finally { tmp.delete() }
            // Leave headroom to avoid walking thousands of search pages on each write.
            synchronized(Companion) {
                written += maxOf(4096, bytes.size + 8)
                if (written >= LIMIT / 4) {
                    val stale = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(1)
                    val files = root.walkTopDown().onEnter { !Files.isSymbolicLink(it.toPath()) }.filter { file ->
                        if (!file.isFile || Files.isSymbolicLink(file.toPath())) return@filter false
                        if (file.extension != "tmp") return@filter true
                        if (file.name.startsWith("part") && file.lastModified() in 1L..stale) file.delete()
                        false
                    }.toList()
                    var used = files.sumOf { maxOf(4096L, it.length()) }
                    if (used > LIMIT * 3 / 4) {
                        for (entry in files.sortedBy { it.lastModified() }) {
                            val cost = maxOf(4096L, entry.length())
                            if (entry.delete()) used -= cost
                            if (used <= LIMIT / 2) break
                        }
                    }
                    written = 0
                }
            }
        } catch (_: Exception) { /* A full or unmounted cache cannot block reading. */ }
    }

    internal fun ratios(count: Int, partial: Boolean = false): DoubleArray? {
        val bytes = read(if (partial) "spread" else "pages") ?: return null
        if (bytes.size.toLong() != count * 8L) return null
        val input = ByteBuffer.wrap(bytes)
        return DoubleArray(count) { input.double }.takeIf {
            it.all { n -> (n > 0 || partial && n == 0.0) && n.isFinite() }
        }
    }

    internal fun saveRatios(values: DoubleArray, partial: Boolean = false) {
        if (values.size > ENTRY_LIMIT / 8) return
        val output = ByteBuffer.allocate(values.size * 8)
        values.forEach { output.putDouble(it) }
        write(if (partial) "spread" else "pages", output.array())
    }

    internal fun segments() = TextSegments()
    internal fun text(page: Int) = segments().use { it[page] }
    internal fun saveText(page: Int, text: String) = segments().use { it.put(page,text) }

    /** A search keeps just one bounded block. Partial blocks are valid after cancellation. */
    internal inner class TextSegments : Closeable {
        private var segment = -1
        private var used = SEGMENT_PAGES * Int.SIZE_BYTES
        private var dirty = false
        private val entries = arrayOfNulls<ByteArray>(SEGMENT_PAGES)

        private fun select(page: Int): Int {
            require(page > 0)
            val index = (page - 1) / SEGMENT_PAGES
            if (segment != index) {
                flush()
                segment = index
                entries.fill(null)
                used = SEGMENT_PAGES * Int.SIZE_BYTES
                val raw = read("search-$index")
                if (raw != null) try {
                    val data = ByteBuffer.wrap(raw)
                    for (i in entries.indices) {
                        val size = data.int
                        require(size in -1..data.remaining())
                        if (size >= 0) entries[i] = ByteArray(size).also { data.get(it) }
                    }
                    require(!data.hasRemaining())
                    used = raw.size
                } catch (_: RuntimeException) {
                    entries.fill(null)
                }
            }
            return (page - 1) % SEGMENT_PAGES
        }

        operator fun get(page: Int): String? {
            val value = entries[select(page)]
            ReaderPerf.count(if (value == null) "search_miss" else "search_hit")
            return value?.decodeToString()
        }

        fun put(page: Int, text: String) {
            val slot = select(page)
            val space = ENTRY_LIMIT - used + (entries[slot]?.size ?: 0)
            if (text.length > space) return
            val encoded = text.encodeToByteArray()
            if (encoded.size > space) return
            used = ENTRY_LIMIT - space + encoded.size
            entries[slot] = encoded
            dirty = true
        }

        private fun flush() {
            if (!dirty) return
            val out = ByteBuffer.allocate(used)
            entries.forEach {
                out.putInt(it?.size ?: -1)
                if (it != null) out.put(it)
            }
            write("search-$segment", out.array())
            dirty = false
        }

        override fun close() = flush()
    }

    private fun previewKey(page: Int, crop: PdfRegion, width: Int, height: Int) =
        "p$page-$width-$height-${crop.left}-${crop.top}-${crop.right}-${crop.bottom}"

    internal fun preview(page: Int, crop: PdfRegion, width: Int, height: Int): Bitmap? {
        val bytes = read(previewKey(page, crop, width, height)) ?: return null
        return try {
            val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, size)
            if (size.outWidth != width || size.outHeight != height) null
            else BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        } catch (_: Exception) { null } catch (_: OutOfMemoryError) { null }
    }

    internal fun rememberPreview(page: Int, crop: PdfRegion, bitmap: Bitmap) {
        val name = previewKey(page, crop, bitmap.width, bitmap.height)
        writer.execute {
            try {
                val bytes = ByteArrayOutputStream()
                if (bitmap.compress(Bitmap.CompressFormat.PNG, 100, bytes)) write(name, bytes.toByteArray())
            } catch (_: Exception) { } catch (_: OutOfMemoryError) { }
        }
    }
}
