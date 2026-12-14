package cn.yuegou.app

import android.content.*
import android.graphics.*
import android.graphics.pdf.PdfRenderer
import android.os.*
import android.print.*
import android.print.pdf.PrintedPdfDocument
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.FileProvider
import cn.yuegou.engine.PdfConvert
import cn.yuegou.storage.Book
import cn.yuegou.storage.Library
import java.io.File
import java.io.IOException
import java.io.OutputStream
import kotlinx.coroutines.*

@Composable
fun FileTools(library: Library, book: Book, onDismiss: () -> Unit, edited: File = library.file(book.id), allowPrint: Boolean = true,
              preferSaved: Boolean = false, prepareSaved: (suspend () -> File)? = null) {
    val ctx = LocalContext.current
    val original = remember(library, book.id) { library.file(book.id) }
    var saved by rememberSaveable(book.id) { mutableStateOf(preferSaved) }
    var resolved by remember(book.id, edited) { mutableStateOf<File?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    if (saved && !book.encrypted && prepareSaved != null && resolved == null) {
        LaunchedEffect(book.id, edited) {
            try { resolved = prepareSaved() }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { error = "无法准备编辑副本，仍可交付原件。"; saved = false }
        }
        AlertDialog(onDismissRequest = { saved = false }, text = { Text("正在准备已保存副本") },
            confirmButton = { TextButton(onClick = { saved = false }) { Text("取消") } })
        return
    }
    val useSaved = saved && !book.encrypted
    val source = if (useSaved) resolved ?: edited else original
    val label = if (useSaved) "已保存编辑副本" else "原件"
    val name = safeOutputStem(book.name) + (if (useSaved) "-已保存" else "") + ".pdf"
    val work = rememberOutputWork()
    var imageOptions by rememberSaveable(book.id) { mutableStateOf(false) }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) work.message = "已取消，未导出文件"
        else work.start { check -> withContext(Dispatchers.IO) {
            source.inputStream().use { input ->
                check()
                val actual = NewOutputDirectory(ctx.contentResolver, uri).write(name, "application/pdf") { copyOriginal(input, it, check) }
                "已导出$label：$actual"
            }
        } }
    }
    if (imageOptions && !book.encrypted) {
        PdfToImages(source, name, label) { imageOptions = false }
        return
    }
    AlertDialog(onDismissRequest = { if (!work.busy) onDismiss() }, title = { Text("PDF 文件工具") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            Text(book.name)
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            Row {
                FilterChip(selected = !useSaved, onClick = { saved = false; work.message = "" }, enabled = !work.busy, label = { Text("原件") })
                FilterChip(selected = useSaved, onClick = { error = null; saved = true; work.message = "" }, enabled = !work.busy && !book.encrypted && !book.readOnlyOriginal,
                    label = { Text("已保存编辑副本") })
            }
            Text(when {
                book.encrypted -> "加密文档仅提供保留密文的原件分享和导出。"
                useSaved && source == original -> "尚无单独的已保存编辑版本，内容与原件一致。"
                useSaved -> "使用打开工具时已保存的版本，不包含草稿。"
                else -> "保留导入时的原始字节。"
            })
            TextButton(enabled = !work.busy, onClick = { work.start { check ->
                val file = withContext(Dispatchers.IO) { shareSnapshot(ctx, source, check) }
                val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.originals", file, name)
                val send = Intent(Intent.ACTION_SEND).setType("application/pdf").putExtra(Intent.EXTRA_STREAM, uri)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION).apply { clipData = ClipData.newRawUri("PDF", uri) }
                ctx.startActivity(Intent.createChooser(send, "分享 PDF $label"))
                "已打开系统分享面板"
            } }) { Text("分享$label") }
            TextButton(enabled = !work.busy, onClick = { export.launch(null) }) { Text("导出$label") }
            TextButton(enabled = !work.busy && allowPrint && !book.encrypted, onClick = { work.start { check ->
                // The print adapter outlives this dialog. It owns and deletes a private snapshot.
                val file = File.createTempFile("print-job-", ".pdf", ctx.cacheDir)
                try {
                    withContext(Dispatchers.IO) { source.inputStream().use { input -> file.outputStream().use { copyOriginal(input, it, check) } } }
                    check()
                    val manager = ctx.getSystemService(PrintManager::class.java) ?: throw IOException("无法使用系统打印")
                    manager.print(name, OriginalPrint(ctx, file, name), null)
                } catch (failure: Throwable) { file.delete(); throw failure }
                "已打开系统打印面板"
            } }) { Text("打印 PDF") }
            if (!allowPrint && !book.encrypted) Text("此文档不提供打印。")
            TextButton(enabled = !work.busy && !book.encrypted, onClick = { imageOptions = true }) { Text("PDF 页面导出图片") }
            if (work.message.isNotEmpty()) Text(work.message)
        }
    }, confirmButton = { TextButton(onClick = if (work.busy) work::cancel else onDismiss) { Text(if (work.busy) "取消处理" else "关闭") } })
}

internal fun copyOriginal(src: java.io.InputStream, dest: OutputStream, check: () -> Unit) {
    val buf = ByteArray(65536)
    while (true) { check(); val n = src.read(buf); if (n < 0) break; dest.write(buf, 0, n) }
}

private class OriginalPrint(private val ctx: Context, private val file: File, private val name: String) : PrintDocumentAdapter() {
    private lateinit var attributes: PrintAttributes
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    override fun onLayout(old: PrintAttributes?, new: PrintAttributes, cancel: CancellationSignal, cb: LayoutResultCallback, extras: Bundle?) {
        attributes = new
        scope.launch {
            try {
                cancel.throwIfCanceled()
                val count = withContext(Dispatchers.IO) { PdfConvert.withRenderer(file) { it.pageCount } }
                cancel.throwIfCanceled()
                cb.onLayoutFinished(PrintDocumentInfo.Builder(name).setPageCount(count).setContentType(PrintDocumentInfo.CONTENT_TYPE_DOCUMENT).build(), old != new)
            } catch (e: CancellationException) { cb.onLayoutCancelled(); throw e }
            catch (e: OperationCanceledException) { cb.onLayoutCancelled() }
            catch (e: Exception) { cb.onLayoutFailed(e.localizedMessage ?: "无法读取打印页数") }
        }
    }
    override fun onWrite(ranges: Array<PageRange>, destination: ParcelFileDescriptor, cancel: CancellationSignal, cb: WriteResultCallback) {
        val attrs = attributes
        scope.launch { try {
            val written = withContext(Dispatchers.IO) {
                val task = currentCoroutineContext()
                ParcelFileDescriptor.AutoCloseOutputStream(destination).use { out ->
                    writePrintPages(ctx, file, attrs, ranges, out) { task.ensureActive(); cancel.throwIfCanceled() }
                }
            }
            if (cancel.isCanceled) cb.onWriteCancelled() else cb.onWriteFinished(written)
        } catch (e: CancellationException) { cb.onWriteCancelled(); throw e }
        catch (e: OperationCanceledException) { cb.onWriteCancelled() }
        catch (e: Exception) { if (cancel.isCanceled) cb.onWriteCancelled() else cb.onWriteFailed(e.localizedMessage ?: "打印失败") } }
    }
    override fun onFinish() { scope.cancel(); file.delete(); super.onFinish() }
}

internal fun writePrintPages(ctx: Context, file: File, attrs: PrintAttributes, ranges: Array<PageRange>,
                             out: OutputStream, check: () -> Unit): Array<PageRange> {
    check()
    val selected: (Int) -> Boolean = { i -> ranges.any { i in it.start..it.end } }
    return PdfConvert.withRenderSource(ctx, file, true, selected, check, printing = true) { prepared -> PdfConvert.withRenderer(prepared) { src ->
        val pdf = PrintedPdfDocument(ctx, attrs)
        try {
            val written = mutableListOf<PageRange>()
            var start = -1; var end = -1
            for (i in 0 until src.pageCount) {
                check()
                if (!selected(i)) continue
                src.openPage(i).use { page ->
                    val area = pdf.pageContentRect
                    val scale = minOf(area.width().toFloat() / page.width, area.height().toFloat() / page.height)
                    val w = page.width * scale; val h = page.height * scale
                    val ratio = minOf(2f, 2048f / maxOf(w, h))
                    val bitmap = Bitmap.createBitmap((w * ratio).toInt().coerceAtLeast(1), (h * ratio).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                    try {
                        bitmap.eraseColor(Color.WHITE); page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
                        check()
                        val p = pdf.startPage(i)
                        try {
                            val x = (area.width() - w) / 2; val y = (area.height() - h) / 2
                            p.canvas.drawBitmap(bitmap, null, RectF(x, y, x + w, y + h), Paint(Paint.FILTER_BITMAP_FLAG))
                        } finally { pdf.finishPage(p) }
                    } finally { bitmap.recycle() }
                }
                if (start < 0 || i != end + 1) {
                    if (start >= 0) written.add(PageRange(start, end))
                    start = i
                }
                end = i
            }
            check()
            if (start < 0) throw IOException("所选范围内没有可打印的页面")
            written.add(PageRange(start, end))
            val checkedOut = object : OutputStream() {
                override fun write(b: Int) { check(); out.write(b) }
                override fun write(b: ByteArray, off: Int, len: Int) {
                    var sent = 0
                    while (sent < len) {
                        check(); val n = minOf(65536, len - sent)
                        out.write(b, off + sent, n); sent += n
                    }
                }
            }
            try { pdf.writeTo(checkedOut) } catch (failure: IOException) { check(); throw failure }
            check()
            written.toTypedArray()
        } finally { pdf.close() }
    } }
}
