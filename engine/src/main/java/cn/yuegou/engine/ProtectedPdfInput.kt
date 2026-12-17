package cn.yuegou.engine

import android.os.ParcelFileDescriptor
import com.tom_roush.pdfbox.io.RandomAccessRead
import java.io.EOFException
import java.io.IOException
import java.nio.ByteBuffer

/** Read the revocable display proxy directly. PDFBox's InputStream adapter uses a plaintext file. */
internal class ProtectedPdfInput(descriptor: ParcelFileDescriptor) : RandomAccessRead {
    private val input = ParcelFileDescriptor.AutoCloseInputStream(descriptor)
    private val length = try { input.channel.size() } catch (failure: Throwable) {
        input.close()
        throw failure
    }
    private val bytes = ByteArray(16 * 1024)
    private val window = ByteBuffer.wrap(bytes)
    private var at = -1L
    private var count = 0
    private var position = 0L
    override fun isClosed() = !input.channel.isOpen
    override fun length() = length
    override fun getPosition() = position
    override fun available() = (length - position).coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
    override fun isEOF() = position >= length
    override fun rewind(n: Int) = seek(position - n)
    override fun seek(offset: Long) {
        if (isClosed || offset < 0) throw IOException("私密阅读位置无效")
        position = offset
    }

    private fun fill() {
        if (isClosed) throw IOException("私密阅读会话已结束")
        if (position >= at && position < at + count) return
        window.clear()
        count = input.channel.read(window, position)
        if (count <= 0) throw EOFException()
        at = position
    }

    override fun read(): Int {
        if (isEOF) return -1
        fill()
        return bytes[(position++ - at).toInt()].toInt() and 255
    }
    override fun peek(): Int = read().also { if (it >= 0) position-- }
    override fun read(b: ByteArray) = read(b, 0, b.size)
    override fun read(b: ByteArray, offset: Int, len: Int): Int {
        if (len == 0) return 0
        if (isEOF) return -1
        fill()
        val from = (position - at).toInt()
        val n = minOf(count - from, len)
        bytes.copyInto(b, offset, from, from + n)
        position += n
        return n
    }
    override fun readFully(n: Int): ByteArray {
        if (n !in 0..available()) throw EOFException()
        val result = ByteArray(n)
        var done = 0
        while (done < n) done += read(result, done, n - done)
        return result
    }
    override fun close() {
        bytes.fill(0)
        input.close()
    }
}
