package cn.yuegou.engine

import android.content.Context
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.Closeable
import java.io.File
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class ProtectedContent(val canExtract: () -> Boolean, val open: () -> ParcelFileDescriptor) {
    internal fun policy() = ContentPermissions(canExtract(), false)
}

/** Lazy, document-scoped parser. No document or password is written to disk. close never blocks UI. */
class PdfContentSession(context: Context, private val file: File, password: String = "",
                        private val cache: PdfDiskCache? = null, private val protected: ProtectedContent? = null) : Closeable {
    private val app = context.applicationContext
    private val worker = Executors.newSingleThreadExecutor()
    @Volatile private var closed = false
    private var secret = password
    private var parser: PdfBoxContent? = null // worker only

    private suspend fun <T> read(action: (PdfBoxContent, () -> Unit) -> T): T = suspendCancellableCoroutine { c ->
        val checkActive = {
            if (closed || !c.isActive) throw CancellationException("解析已取消")
            protected?.canExtract?.invoke()
            Unit
        }
        synchronized(this) {
            if (closed) c.cancel() else worker.execute {
                try {
                    checkActive()
                    val doc = parser ?: (if (protected == null) PdfBoxContent.open(app, file, secret)
                        else PdfBoxContent.open(app, protected, protected.policy())).also { parser = it; secret = "" }
                    checkActive()
                    val result = action(doc, checkActive)
                    checkActive(); c.resume(result)
                } catch (e: Exception) { c.resumeWithException(e) }
            }
        }
    }
    suspend fun permissions(): ContentPermissions {
        if (closed) throw CancellationException("解析已取消")
        return protected?.policy() ?: read { d, _ -> d.permissions }
    }
    suspend fun protectedMarks(): List<NativeMark> =
        if (protected?.canExtract?.invoke() == true) read { d, check -> d.protectedMarks(check) } else emptyList()
    suspend fun labels() = read { d, _ -> d.labels() }
    suspend fun outline() = read { d, _ -> d.outline() }
    suspend fun page(number: Int) = read { d, _ -> d.page(number) }
    suspend fun search(query: String, progress: ((BookSearchResult, Int) -> Unit)? = null) =
        read { d, check -> d.indexedSearch(query, check, cache, progress) }

    @Synchronized override fun close() {
        if (closed) return
        closed = true
        worker.execute { try { parser?.close() } finally { parser = null; secret = "" } }
        worker.shutdown()
    }
}
