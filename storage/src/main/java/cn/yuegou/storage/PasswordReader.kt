package cn.yuegou.storage

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.io.RandomAccessBufferedFileInputStream
import com.tom_roush.pdfbox.io.RandomAccessOutputStream
import com.tom_roush.pdfbox.pdfparser.PDFParser
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException
import java.io.File
import java.io.IOException
import android.system.ErrnoException
import android.system.OsConstants

class PdfPasswordException(val wrongPassword: Boolean) : IOException(if (wrongPassword) "PDF 密码不正确" else "此 PDF 需要密码")
internal class PdfPolicyException(reason: String) : IOException(reason)

/** Internal rendering input only. Never send this descriptor to another app or export its bytes. */
internal object PasswordReader {
    private val io by lazy { Handler(HandlerThread("pdf-memory-reader").apply { start() }.looper) }

    fun open(context: Context, source: File, password: CharArray?): Pair<ParcelFileDescriptor, Boolean> {
        PDFBoxResourceLoader.init(context.applicationContext)
        return PrivatePdfBuffer(context.cacheDir).use { scratch ->
            RandomAccessBufferedFileInputStream(source).use { input ->
                val parser = PDFParser(input, password?.concatToString() ?: "", scratch)
                try { parser.parse() } catch (_: InvalidPasswordException) {
                    throw PdfPasswordException(password != null)
                }
                parser.pdDocument.use { doc ->
                    if (!doc.isEncrypted) return ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY) to false
                    if (doc.encryption?.filter != "Standard") throw PdfPolicyException("不支持此 PDF 的加密方式")
                    val output = PrivatePdfBuffer(context.cacheDir)
                    try {
                        val buffer = output.createBuffer()
                        doc.isAllSecurityToBeRemoved = true
                        doc.save(RandomAccessOutputStream(buffer))
                        val proxy = object : ProxyFileDescriptorCallback() {
                            override fun onGetSize() = buffer.length()
                            override fun onRead(offset: Long, size: Int, data: ByteArray): Int {
                                if (offset !in 0 until buffer.length()) return 0
                                try {
                                    buffer.seek(offset)
                                    return buffer.read(data, 0, minOf(size, data.size))
                                } catch (_: Exception) { throw ErrnoException("read", OsConstants.EIO) }
                            }

                            override fun onRelease() = output.close()
                        }
                        context.getSystemService(StorageManager::class.java).openProxyFileDescriptor(
                            ParcelFileDescriptor.MODE_READ_ONLY, proxy, io) to true
                    } catch (e: Throwable) {
                        output.close()
                        throw e
                    }
                }
            }
        }
    }
}
