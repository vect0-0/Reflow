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

/**
 * PDFBox 解析流和 PdfRenderer 输出各用独立的会话。固定明文窗口，超出时只将认证
 * 密文写入已取消目录链接的临时文件。密钥和每个块的最新 nonce 只存在于内存。
 */
internal class PrivatePdfBuffer(private val cacheDir: File) :
    ScratchFile(MemoryUsageSetting.setupMainMemoryOnly(BLOCK.toLong())) {
    private class Page {
        var slot = -1L
        var nonce = 0L
    }

    private val key = ByteArray(32).also(SecureRandom()::nextBytes)
    private val hot = LinkedHashMap<Page, ByteArray>(128, .75f, true)
    private val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    private var serial = 0L
    private var spill: RandomAccessFile? = null
    private var closed = false

    private fun initCipher(mode: Int, nonce: Long) {
        val iv = ByteBuffer.allocate(12).putLong(nonce).array()
        cipher.init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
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

    private fun block(page: Page, writing: Boolean): ByteArray {
        if (closed) throw IOException("会话已结束")
        hot[page]?.let {
            if (writing) page.nonce = 0L
            return it
        }
        if (hot.size == 128) {
            val (old, bytes) = hot.entries.first()
            if (old.nonce == 0L) {
                val file = storage()
                if (old.slot < 0) old.slot = file.length()
                val nonce = ++serial
                initCipher(Cipher.ENCRYPT_MODE, nonce)
                file.seek(old.slot)
                file.write(cipher.doFinal(bytes))
                old.nonce = nonce
            }
            hot.remove(old)
            bytes.fill(0)
        }
        val bytes = if (page.slot < 0) ByteArray(BLOCK) else {
            val file = storage()
            file.seek(page.slot)
            val encrypted = ByteArray(BLOCK + TAG)
            file.readFully(encrypted)
            initCipher(Cipher.DECRYPT_MODE, page.nonce)
            cipher.doFinal(encrypted)
        }
        hot[page] = bytes
        if (writing) page.nonce = 0L
        return bytes
    }

    override fun createBuffer(): RandomAccess = Buffer()
    override fun createBuffer(input: InputStream): RandomAccess = Buffer().apply {
        val bytes = ByteArray(BLOCK)
        while (true) {
            val count = input.read(bytes)
            if (count < 0) break
            write(bytes, 0, count)
        }
        bytes.fill(0)
        seek(0)
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        key.fill(0)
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
            pages.forEach { hot.remove(it)?.fill(0) }
            pages.clear()
            cursor = 0
            size = 0
        }
        override fun close() { clear(); done = true }
        override fun length() = size
        override fun getPosition() = cursor
        override fun available() = (size - cursor).coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
        override fun isEOF() = cursor >= size
        override fun rewind(bytes: Int) = seek(cursor - bytes)
        override fun seek(position: Long) {
            if (isClosed || position !in 0..size) throw IOException("无效的阅读位置")
            cursor = position
        }
        override fun peek(): Int {
            val value = read()
            if (value >= 0) rewind(1)
            return value
        }
        override fun read(): Int {
            if (isEOF) return -1
            val byte = ByteArray(1)
            read(byte)
            return byte[0].toInt() and 255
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
        override fun write(b: Int) = write(byteArrayOf(b.toByte()))
        override fun write(bytes: ByteArray) = write(bytes, 0, bytes.size)
        override fun write(bytes: ByteArray, offset: Int, length: Int) = transfer(bytes, offset, length, true)

        private fun transfer(bytes: ByteArray, offset: Int, length: Int, writing: Boolean) =
            synchronized(this@PrivatePdfBuffer) {
                if (isClosed) throw IOException("会话已结束")
                var copied = 0
                while (copied < length) {
                    checkInterrupted()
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
