package cn.yuegou.storage

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.encryption.AccessPermission
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException
import java.io.File
import java.io.IOException
import java.io.OutputStream

class PdfPasswordException(val wrongPassword: Boolean) : IOException(if (wrongPassword) "PDF 密码不正确" else "此 PDF 需要密码")
internal class PdfPolicyException(reason: String) : IOException(reason)

/** Internal rendering input only. Never send this descriptor to another app or export its bytes. */
internal object PasswordReader {
    private const val LIMIT = 16 * 1024 * 1024
    private const val BLOCK = 64 * 1024
    private val io by lazy { Handler(HandlerThread("pdf-memory-reader").apply { start() }.looper) }

    fun open(context: Context, source: File, password: CharArray?): Pair<ParcelFileDescriptor, Boolean> {
        PDFBoxResourceLoader.init(context.applicationContext)
        val doc = try {
            PDDocument.load(source, password?.concatToString() ?: "", MemoryUsageSetting.setupMainMemoryOnly(LIMIT.toLong()))
        } catch (_: InvalidPasswordException) { throw PdfPasswordException(password != null) }
        return doc.use {
            if (!it.isEncrypted) return@use ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY) to false
            // The encryption dictionary, not just the supplied credential, must permit all operations.
            val encryption = it.encryption
            if (encryption?.filter != "Standard" || !AccessPermission(encryption.permissions).isOwnerPermission || !it.currentAccessPermission.isOwnerPermission) {
                throw PdfPolicyException("此 PDF 的权限受限，不支持在此阅读器中打开")
            }
            if (source.length() > LIMIT) throw PdfPolicyException("加密文档超过内存阅读上限（16 MiB）")
            val memory = PageBytes()
            try {
                it.isAllSecurityToBeRemoved = true
                it.save(memory)
                val fd = context.getSystemService(StorageManager::class.java).openProxyFileDescriptor(
                    ParcelFileDescriptor.MODE_READ_ONLY, memory.callback(), io)
                fd to true
            } catch (e: Throwable) { memory.erase(); throw e }
        }
    }

    private class PageBytes : OutputStream() {
        private val blocks = ArrayList<ByteArray>()
        private var length = 0
        override fun write(b: Int) {
            if (length == LIMIT) throw PdfPolicyException("解密后的文档超过内存阅读上限（16 MiB）")
            if (length % BLOCK == 0) blocks.add(ByteArray(BLOCK))
            blocks.last()[length++ % BLOCK] = b.toByte()
        }
        override fun write(b: ByteArray, off: Int, len: Int) {
            if (len > LIMIT - length) throw PdfPolicyException("解密后的文档超过内存阅读上限（16 MiB）")
            var copied = 0
            while (copied < len) {
                val pos = length % BLOCK
                if (pos == 0) blocks.add(ByteArray(BLOCK))
                val n = minOf(len - copied, BLOCK - pos)
                b.copyInto(blocks.last(), pos, off + copied, off + copied + n)
                length += n; copied += n
            }
        }
        fun erase() { blocks.forEach { it.fill(0) }; blocks.clear(); length = 0 }
        fun callback() = object : ProxyFileDescriptorCallback() {
            override fun onGetSize() = length.toLong()
            override fun onRead(offset: Long, size: Int, data: ByteArray): Int {
                if (offset !in 0L until length.toLong()) return 0
                val total = minOf(size, data.size, length - offset.toInt())
                var copied = 0
                while (copied < total) {
                    val pos = offset.toInt() + copied
                    val n = minOf(total - copied, BLOCK - pos % BLOCK)
                    blocks[pos / BLOCK].copyInto(data, copied, pos % BLOCK, pos % BLOCK + n)
                    copied += n
                }
                return total
            }
            override fun onRelease() = erase()
        }
    }
}
