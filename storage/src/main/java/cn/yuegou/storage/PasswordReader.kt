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
import com.tom_roush.pdfbox.pdmodel.encryption.AccessPermission
import java.io.File
import java.io.IOException
import android.system.ErrnoException
import android.system.OsConstants
import com.tom_roush.pdfbox.io.RandomAccess
import java.io.Closeable
import kotlinx.coroutines.CancellationException

class PdfPasswordException(val wrongPassword: Boolean) : IOException(if (wrongPassword) "PDF 密码不正确" else "此 PDF 需要密码")
internal class PdfPolicyException(reason: String) : IOException(reason)

/** One authorization, one encrypted spill. Proxy descriptors have independent OS offsets.
 * Only the shared handler touches the backing cursor once publication succeeds. */
class ProtectedPdfSession(authorized: () -> Boolean = { true }) : Closeable {
    private companion object {
        val io by lazy { Handler(HandlerThread("pdf-memory-reader").apply { start() }.looper) }
    }
    private class Content(val digest: String, val output: PrivatePdfBuffer, val buffer: RandomAccess,
                          val canExtract: Boolean)
    @Volatile private var content: Content? = null
    @Volatile private var closed = false
    @Volatile private var allowed: (() -> Boolean)? = authorized

    internal fun checkActive() {
        checkInterrupted()
        if (closed) throw IOException("私密阅读会话不可用")
        if (allowed?.invoke() == false) throw CancellationException("解锁已取消")
    }

    // 验证用临时会话不可被阅读器取得。版本、授权均通过后，才移交唯一缓冲。
    internal fun staging() = ProtectedPdfSession { checkActive(); true }

    @Synchronized internal fun accept(candidate: ProtectedPdfSession) {
        val value = candidate.content ?: throw IOException("私密阅读会话不可用")
        publish(value.digest, value.output, value.buffer, value.canExtract)
        allowed = null
        candidate.content = null
    }

    @Synchronized fun canExtract(digest: String): Boolean {
        checkActive()
        return content?.takeIf { it.digest == digest }?.canExtract ?: throw IOException("请重新解锁文档")
    }

    @Synchronized internal fun publish(digest: String, output: PrivatePdfBuffer, buffer: RandomAccess,
                                       canExtract: Boolean) {
        checkActive()
        if (content != null) throw IOException("私密阅读会话不可用")
        content = Content(digest, output, buffer, canExtract)
    }

    internal fun stopMetrics() { content?.output?.stopMetrics() }

    internal fun reader(context: Context, digest: String, releaseSession: Boolean = false): ParcelFileDescriptor {
        val value = content?.takeIf { it.digest == digest } ?: throw IOException("请重新解锁文档")
        val proxy = object : ProxyFileDescriptorCallback() {
            override fun onGetSize(): Long {
                try { checkActive() } catch (_: Exception) { throw ErrnoException("size", OsConstants.EIO) }
                if (content !== value) throw ErrnoException("size", OsConstants.EIO)
                return value.buffer.length()
            }
            override fun onRead(offset: Long, size: Int, data: ByteArray): Int {
                try {
                    checkActive()
                    if (content !== value) throw ErrnoException("read", OsConstants.EIO)
                    val buffer = value.buffer
                    if (offset !in 0 until buffer.length()) return 0
                    buffer.seek(offset)
                    val count = buffer.read(data, 0, minOf(size, data.size))
                    checkActive()
                    if (content !== value) throw ErrnoException("read", OsConstants.EIO)
                    return count
                } catch (_: Exception) {
                    data.fill(0)
                    throw ErrnoException("read", OsConstants.EIO)
                }
            }
            override fun onRelease() { if (releaseSession) close() }
        }
        return context.getSystemService(StorageManager::class.java).openProxyFileDescriptor(
            ParcelFileDescriptor.MODE_READ_ONLY, proxy, io)
    }

    @Synchronized override fun close() {
        closed = true
        allowed = null
        val old = content ?: return
        content = null
        io.post { try { old.output.close() } catch (_: IOException) { /* Already unlinked and revoked. */ } }
    }
}

internal class UnlockInput(file: File, private val session: ProtectedPdfSession?) :
    RandomAccessBufferedFileInputStream(file) {
    override fun read(): Int {
        if (position % 4096L == 0L) session?.checkActive()
        return super.read()
    }

    override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
        session?.checkActive()
        return super.read(bytes, offset, length)
    }
}

internal class UnlockMetrics(val probe: OpenProbe) {
    val scratch = PdfBufferStats()
    val output = PdfBufferStats()
    private fun gc(name: String) = android.os.Debug.getRuntimeStat("art.gc.$name")?.toLongOrNull()
    private val count = gc("gc-count")
    private val millis = gc("gc-time")

    fun report() {
        scratch.report(probe, "pdf_scratch")
        output.report(probe, "pdf_output")
        if (count != null) gc("gc-count")?.let { probe.total("pdf_gc_count", it - count) }
        if (millis != null) gc("gc-time")?.let { probe.total("pdf_gc_us", (it - millis) * 1_000_000L) }
    }
}

/** Internal rendering input only. Never send this descriptor to another app or export its bytes. */
internal object PasswordReader {
    private inline fun <T> timed(metrics: UnlockMetrics?, stage: String, block: () -> T): T {
        val probe = metrics?.probe ?: return block()
        val start = probe.start(stage)
        try { return block() } finally { probe.end(stage, start) }
    }

    fun open(context: Context, source: File, password: CharArray?,
             session: ProtectedPdfSession? = null, digest: String = "",
             pinned: UnlockInput? = null, metrics: UnlockMetrics? = null): Pair<ParcelFileDescriptor, Boolean> {
        PDFBoxResourceLoader.init(context.applicationContext)
        val checkAccess = session?.let { it::checkActive }
        return PrivatePdfBuffer(context.cacheDir, metrics?.scratch, checkAccess).use { scratch ->
            (pinned ?: UnlockInput(source, session)).use { input ->
                val parser = PDFParser(input, password?.concatToString() ?: "", scratch)
                try { timed(metrics, "pdf_parse") { parser.parse() } } catch (_: InvalidPasswordException) {
                    throw PdfPasswordException(password != null)
                }
                parser.pdDocument.use { doc ->
                    if (!doc.isEncrypted) return ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY) to false
                    if (doc.encryption?.filter != "Standard") throw PdfPolicyException("不支持此 PDF 的加密方式")
                    session?.checkActive()
                    val output = PrivatePdfBuffer(context.cacheDir, metrics?.output, checkAccess)
                    try {
                        val buffer = output.createBuffer()
                        // Owner and reader passwords can coincide. Never infer permissions from the rendering copy.
                        val canExtract = doc.currentAccessPermission.canExtractContent() &&
                            AccessPermission(requireNotNull(doc.encryption).permissions).canExtractContent()
                        doc.isAllSecurityToBeRemoved = true
                        timed(metrics, "pdf_save") {
                            doc.save(RandomAccessOutputStream(buffer))
                            output.finishWriting()
                        }
                        val owner = session ?: ProtectedPdfSession()
                        owner.publish(digest, output, buffer, canExtract)
                        try {
                            timed(metrics, "pdf_proxy") {
                                owner.reader(context, digest, releaseSession = session == null)
                            } to true
                        } catch (failure: Throwable) {
                            owner.close()
                            throw failure
                        }
                    } catch (e: Throwable) {
                        output.close()
                        throw e
                    }
                }
            }
        }
    }
}
