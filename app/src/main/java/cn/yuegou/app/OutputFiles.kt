package cn.yuegou.app

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import androidx.compose.runtime.*
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*

/** A new document in a picked directory, never a write grant to an existing file. */
internal class NewOutputDirectory(private val resolver: ContentResolver, tree: Uri) {
    private val parentId = DocumentsContract.getTreeDocumentId(tree)
    private val parent = DocumentsContract.buildDocumentUriUsingTree(tree, parentId)
    private val ids = mutableSetOf(parentId)
    private val names = mutableSetOf<String>()
    init {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId)
        val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME)
        (resolver.query(children, columns, null, null, null) ?: throw IOException("无法查看所选目录")).use { c ->
            if (c.extras.getBoolean(DocumentsContract.EXTRA_LOADING)) throw IOException("目录正在加载，请重试")
            while (c.moveToNext()) { ids += c.getString(0); names += c.getString(1).orEmpty().lowercase() }
        }
    }
    fun write(requested: String, mime: String, data: (OutputStream) -> Unit): String {
        val ext = requested.substringAfterLast('.', "")
        val base = requested.removeSuffix(".$ext")
        var name = requested
        var serial = 2
        while (name.lowercase() in names) name = "$base (${serial++}).$ext"
        val uri = DocumentsContract.createDocument(resolver, parent, mime, name) ?: throw IOException("无法在所选目录新建 $name")
        val id = DocumentsContract.getDocumentId(uri)
        if (!ids.add(id)) throw IOException("提供方返回了现有文件，已停止写入")
        try {
            val fd = resolver.openFileDescriptor(uri, "w") ?: throw IOException("无法写入 $name")
            ParcelFileDescriptor.AutoCloseOutputStream(fd).use { output ->
                data(output)
                output.flush()
                fd.checkError()
            }
        } catch (e: Exception) {
            val deleted = runCatching { DocumentsContract.deleteDocument(resolver, uri) }.getOrDefault(false)
            if (!deleted) throw IOException("${e.localizedMessage ?: "写入中断"}；目录中可能留有不完整文件 $name", e)
            throw e
        }
        // Some providers normalize the requested name. The write has completed even if metadata is unavailable.
        val actual = runCatching { resolver.query(uri, arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        } }.getOrNull() ?: name
        names += actual.lowercase(); names += name.lowercase()
        return actual
    }
}

internal fun safeOutputStem(name: String): String = name.substringAfterLast('/').substringAfterLast('\\')
    .replace(Regex("(?i)\\.pdf$"), "").replace(Regex("[\\p{Cntrl}<>:\"/\\\\|?*]"), "_")
    .trim().trim('.').take(65).ifBlank { "文档" }

internal fun shareSnapshot(ctx: Context, source: File, check: () -> Unit): File {
    val dir = File(ctx.cacheDir, "finished-outputs")
    if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) throw IOException("无法创建分享目录")
    val expiry = System.currentTimeMillis() - 7L * 24 * 60 * 60 * 1000
    dir.listFiles()?.filter { it.isFile && it.lastModified() < expiry }?.forEach { it.delete() }
    val tmp = File.createTempFile("share-", ".part", ctx.cacheDir)
    try {
        source.inputStream().use { input -> tmp.outputStream().use { copyOriginal(input, it, check) } }
        check()
        val result = File(dir, "${UUID.randomUUID()}.pdf")
        if (!tmp.renameTo(result)) throw IOException("无法完成分享副本")
        return result
    } finally { tmp.delete() }
}

/** A user cancel is cooperative so the final UI can still report completed files and cleanup failures. */
internal class OutputWork(private val scope: CoroutineScope) {
    var busy by mutableStateOf(false); private set
    var message by mutableStateOf("")
    private val stopped = AtomicBoolean()
    fun cancel() { stopped.set(true); message = "正在取消…" }
    fun start(block: suspend (check: () -> Unit) -> String) {
        if (busy) return
        busy = true; stopped.set(false); message = "正在处理…"
        scope.launch {
            val task = currentCoroutineContext()
            try {
                message = block {
                    task.ensureActive()
                    if (stopped.get()) throw InterruptedIOException("已取消")
                }
            } catch (e: CancellationException) { throw e }
            catch (e: InterruptedIOException) { message = e.localizedMessage ?: "已取消" }
            catch (e: Exception) { message = "未完成：${e.localizedMessage ?: "文件不可用"}" }
            finally { busy = false }
        }
    }
}

@Composable internal fun rememberOutputWork(): OutputWork {
    val scope = rememberCoroutineScope()
    return remember(scope) { OutputWork(scope) }
}

internal fun parseOutputPages(text: String, count: Int): Set<Int> {
    require(count >= 1) { "无法确定文档页数" }
    require(text.isNotBlank()) { "请输入页码或范围" }
    val result = sortedSetOf<Int>()
    val pattern = Regex("(\\d+)(?:\\s*[-–－]\\s*(\\d+))?")
    for (token in text.split(',', '，', '、')) {
        val match = pattern.matchEntire(token.trim()) ?: throw IllegalArgumentException("页码格式错误，可输入 1,3-5")
        fun page(s: String) = s.toIntOrNull()?.takeIf { it in 1..count } ?: throw IllegalArgumentException("页码须在 1 到 $count 之间")
        val start = page(match.groupValues[1]); val end = match.groupValues[2].takeIf { it.isNotEmpty() }?.let(::page) ?: start
        require(start <= end) { "页码范围应从小到大" }
        result.addAll(start..end)
    }
    return result
}
