package cn.yuegou.storage

import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.io.RandomAccess
import com.tom_roush.pdfbox.io.ScratchFile
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

private const val BLOCK = 16 * 1024
private const val TAG = 16
private const val RECORD = BLOCK + TAG

internal class PdfBufferStats {
    var singleReads = 0L
    var singleWrites = 0L
    var evictions = 0L
    var loads = 0L
    var writeNanos = 0L
    var readNanos = 0L

    fun report(probe: OpenProbe, prefix: String) {
        probe.total("${prefix}_single_read_count", singleReads)
        probe.total("${prefix}_single_write_count", singleWrites)
        probe.total("${prefix}_evict_count", evictions)
        probe.total("${prefix}_load_count", loads)
        probe.total("${prefix}_spill_write_us", writeNanos)
        probe.total("${prefix}_spill_read_us", readNanos)
    }
}

/**
 * PDFBox 解析流和 PdfRenderer 输出各用独立的会话。固定明文窗口，超出时只将认证
 * 密文写入已取消目录链接的临时文件。密钥和每个块的最新 nonce 只存在于内存。
 */
internal class PrivatePdfBuffer(private val cacheDir: File, private var stats: PdfBufferStats? = null,
                               private var checkAccess: (() -> Unit)? = null) :
    ScratchFile(MemoryUsageSetting.setupMainMemoryOnly(BLOCK.toLong())) {
    private class Page {
        var slot = -1L
        var nonce = 0L
    }

    private val key = ByteArray(32).also(SecureRandom()::nextBytes)
    private val hot = LinkedHashMap<Page, ByteArray>(128, .75f, true)
    private var cipher: Cipher? = Cipher.getInstance("AES/GCM/NoPadding")
    private val iv = ByteBuffer.allocate(12)
    private val encrypted = ByteArray(4 * RECORD)
    private var batchOffset = 0L
    private var batchLength = 0
    private var nextSlot = 0L
    private var serial = 0L
    private var spill: RandomAccessFile? = null
    private var closed = false
    // PDFBox's RC4 writer calls write(int) for every byte. One shared run is
    // valid only until the next block lookup (which may recycle its array).
    private var writer: Buffer? = null
    private var writeEnd = 0L
    private var writeWindow: ByteArray? = null

    private fun endRun() {
        writer = null
        writeWindow = null
    }

    private fun initCipher(mode: Int, nonce: Long): Cipher {
        iv.putLong(0, nonce)
        return checkNotNull(cipher).also {
            it.init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv.array()))
        }
    }

    private fun storage(): RandomAccessFile {
        spill?.let { return it }
        val file = File.createTempFile("session-", ".tmp", cacheDir)
        val fd = RandomAccessFile(file, "rw")
        if (!file.delete()) {
            fd.close()
            throw IOException("无法创建私密阅读会话")
        }
        spill = fd
        return fd
    }

    private fun flushBatch() {
        if (batchLength == 0) return
        val file = storage()
        file.seek(batchOffset)
        file.write(encrypted, 0, batchLength)
        batchLength = 0
    }

    // 相邻块合并写盘，但每块仍单独认证。回读前先提交所有待写密文。
    private fun evict(page: Page, bytes: ByteArray) {
        val start = if (stats != null) System.nanoTime() else 0L
        if (page.slot < 0) {
            page.slot = nextSlot
            nextSlot += RECORD
        }
        if (batchOffset + batchLength != page.slot || batchLength == encrypted.size) flushBatch()
        if (batchLength == 0) batchOffset = page.slot
        val nonce = ++serial
        val cipher = initCipher(Cipher.ENCRYPT_MODE, nonce)
        check(cipher.doFinal(bytes, 0, BLOCK, encrypted, batchLength) == RECORD)
        batchLength += RECORD
        page.nonce = nonce
        stats?.let {
            it.evictions++
            it.writeNanos += System.nanoTime() - start
        }
    }

    private fun block(page: Page, writing: Boolean): ByteArray {
        endRun()
        if (closed) throw IOException("会话已结束")
        checkInterrupted()
        checkAccess?.invoke()
        hot[page]?.let {
            if (writing) page.nonce = 0L
            return it
        }
        val bytes = if (hot.size == 128) {
            val (old, recycled) = hot.entries.first()
            if (old.nonce == 0L) evict(old, recycled)
            hot.remove(old)
            recycled.apply { fill(0) }
        } else ByteArray(BLOCK)
        if (page.slot >= 0) {
            val start = if (stats != null) System.nanoTime() else 0L
            flushBatch()
            val file = storage()
            file.seek(page.slot)
            file.readFully(encrypted, 0, RECORD)
            try {
                val cipher = initCipher(Cipher.DECRYPT_MODE, page.nonce)
                check(cipher.doFinal(encrypted, 0, RECORD, bytes, 0) == BLOCK)
            } catch (failure: Exception) {
                bytes.fill(0)
                throw IOException("私密阅读缓冲校验失败", failure)
            }
            stats?.let {
                it.loads++
                it.readNanos += System.nanoTime() - start
            }
        }
        hot[page] = bytes
        if (writing) page.nonce = 0L
        return bytes
    }

    // Hand over to the proxy only after parse/save. Do not retain the caller's job.
    @Synchronized fun finishWriting() {
        endRun()
        checkAccess?.invoke()
        val start = if (stats != null) System.nanoTime() else 0L
        flushBatch()
        stats?.let { it.writeNanos += System.nanoTime() - start }
        checkAccess = null
    }

    @Synchronized fun stopMetrics() { stats = null }

    override fun createBuffer(): RandomAccess = Buffer()
    override fun createBuffer(input: InputStream): RandomAccess = Buffer().apply {
        val bytes = ByteArray(BLOCK)
        try {
            while (true) {
                val count = input.read(bytes)
                if (count < 0) break
                write(bytes, 0, count)
            }
        } finally {
            bytes.fill(0)
        }
        seek(0)
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        endRun()
        key.fill(0)
        cipher = null
        encrypted.fill(0)
        iv.array().fill(0)
        checkAccess = null
        hot.values.forEach { it.fill(0) }
        hot.clear()
        try { spill?.close() } finally { super.close() }
    }

    private inner class Buffer : RandomAccess {
        private val pages = arrayListOf<Page>()
        private var size = 0L
        private var cursor = 0L
        private var done = false

        override fun isClosed() = done || closed
        override fun clear() = synchronized(this@PrivatePdfBuffer) {
            endRun()
            pages.forEach { hot.remove(it)?.fill(0) }
            pages.clear()
            cursor = 0
            size = 0
        }
        override fun close() = synchronized(this@PrivatePdfBuffer) { clear(); done = true }
        override fun length() = size
        override fun getPosition() = cursor
        override fun available() = (size - cursor).coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
        override fun isEOF() = cursor >= size
        override fun rewind(bytes: Int) = seek(cursor - bytes)
        override fun seek(position: Long) = synchronized(this@PrivatePdfBuffer) {
            if (isClosed || position !in 0..size) throw IOException("无效的阅读位置")
            endRun()
            cursor = position
        }
        override fun peek(): Int {
            val value = read()
            if (value >= 0) rewind(1)
            return value
        }
        override fun read(): Int = synchronized(this@PrivatePdfBuffer) {
            if (isClosed) throw IOException("会话已结束")
            if (isEOF) return -1
            stats?.let { it.singleReads++ }
            val bytes = block(pages[(cursor / BLOCK).toInt()], false)
            bytes[(cursor++ % BLOCK).toInt()].toInt() and 255
        }
        override fun readFully(length: Int) = ByteArray(length).also {
            if (read(it) != length) throw EOFException()
        }
        override fun read(bytes: ByteArray) = read(bytes, 0, bytes.size)
        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
            if (length > 0 && isEOF) return -1
            val count = minOf(length, available())
            transfer(bytes, offset, count, false)
            return count
        }
        override fun write(b: Int) = synchronized(this@PrivatePdfBuffer) {
            if (isClosed) throw IOException("会话已结束")
            if (writer !== this || cursor >= writeEnd) {
                val index = (cursor / BLOCK).toInt()
                if (index == pages.size) pages.add(Page())
                writeWindow = block(pages[index], true)
                writeEnd = minOf(cursor + 4096, (index + 1L) * BLOCK)
                writer = this
            }
            stats?.let { it.singleWrites++ }
            writeWindow!![(cursor++ % BLOCK).toInt()] = b.toByte()
            size = maxOf(size, cursor)
        }
        override fun write(bytes: ByteArray) = write(bytes, 0, bytes.size)
        override fun write(bytes: ByteArray, offset: Int, length: Int) = transfer(bytes, offset, length, true)

        private fun transfer(bytes: ByteArray, offset: Int, length: Int, writing: Boolean) =
            synchronized(this@PrivatePdfBuffer) {
                if (isClosed) throw IOException("会话已结束")
                var copied = 0
                while (copied < length) {
                    val index = (cursor / BLOCK).toInt()
                    if (index == pages.size) pages.add(Page())
                    val local = (cursor % BLOCK).toInt()
                    val count = minOf(BLOCK - local, length - copied)
                    val buffer = block(pages[index], writing)
                    val at = offset + copied
                    if (writing) bytes.copyInto(buffer, local, at, at + count)
                    else buffer.copyInto(bytes, at, local, local + count)
                    copied += count
                    cursor += count
                }
                size = maxOf(size, cursor)
            }
    }
}
