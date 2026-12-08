package cn.yuegou.app

import android.content.*
import android.graphics.*
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.*
import android.print.*
import android.print.pdf.PrintedPdfDocument
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.FileProvider
import cn.yuegou.storage.*
import java.io.File
import java.io.IOException
import kotlinx.coroutines.*

@Composable
fun FileTools(library: Library, book: Book? = null, onDismiss: () -> Unit, onRestored: () -> Unit = {}, allowPrint: Boolean = true) {
    val ctx = LocalContext.current; val scope = rememberCoroutineScope(); val backup = remember(ctx) { LibraryBackup(ctx) }
    var busy by remember { mutableStateOf(false) }; var message by remember { mutableStateOf("") }; var pending by remember { mutableStateOf<Uri?>(null) }
    fun run(task: suspend () -> String) { if (busy) return; busy = true; message = "正在处理…"; scope.launch { try { message = task() } catch(e: CancellationException) { throw e } catch(e: Exception) { message = "未完成：${e.localizedMessage ?: "文件不可用"}" } finally { busy = false } } }
    var includeOriginals by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(true) }
    val archive = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri -> if(uri!=null) run { "已备份 ${backup.write(uri, includeOriginals)} 本" } }
    val restore = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { pending = it }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/pdf")) { uri -> if(uri!=null && book!=null) run { withContext(Dispatchers.IO) {
        val task = currentCoroutineContext(); val out = ctx.contentResolver.openOutputStream(uri,"wt") ?: throw IOException("无法写入所选位置")
        out.use { dest -> library.file(book.id).inputStream().use { src -> copyOriginal(src,dest) { task.ensureActive() } } }
    }; "已导出 PDF 原件" } }
    AlertDialog(onDismissRequest={ if(!busy) onDismiss() }, title={ Text(if(book==null) "书架备份与恢复" else "PDF 文件工具") }, text={ Column(Modifier.verticalScroll(rememberScrollState())) {
        if (book==null) {
            Text("备份续读、收藏、书签、便签和高亮。不含系统目录授权或主题设置；备份未加密，请妥善保管。")
            androidx.compose.foundation.layout.Row(verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
                Checkbox(checked=includeOriginals,onCheckedChange={includeOriginals=it},enabled=!busy); Text("包含 PDF 原件")
            }
            TextButton(enabled=!busy,onClick={archive.launch("阅构书架.rfb")}) { Text("备份书架") }
            TextButton(enabled=!busy,onClick={restore.launch(arrayOf("*/*"))}) { Text("选择备份恢复") }
        } else {
            Text(book.name); Text("分享和导出保留原件字节，不写入阅读标记。")
            TextButton(enabled=!busy,onClick={run {
                val uri = FileProvider.getUriForFile(ctx,"${ctx.packageName}.originals",library.file(book.id),book.name.substringAfterLast('/'))
                val send = Intent(Intent.ACTION_SEND).setType("application/pdf").putExtra(Intent.EXTRA_STREAM,uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                send.clipData = ClipData.newRawUri("PDF",uri); ctx.startActivity(Intent.createChooser(send,"分享 PDF 原件")); "已打开系统分享面板"
            }}) { Text("分享原件") }
            TextButton(enabled=!busy,onClick={export.launch(book.name.substringAfterLast('/').let { if(it.endsWith(".pdf",true)) it else "$it.pdf" })}) { Text("导出原件") }
            TextButton(enabled=!busy && allowPrint && !book.encrypted,onClick={run { ctx.getSystemService(PrintManager::class.java).print(book.name,OriginalPrint(ctx,library.file(book.id),book),null); "已打开系统打印面板" }}) { Text("打印 PDF") }
            if(!allowPrint || book.encrypted) Text("此文档不提供打印。")
        }
        if(message.isNotEmpty()) Text(message)
    } },confirmButton={ TextButton(onClick=onDismiss,enabled=!busy) { Text("关闭") } })
    pending?.let { uri -> AlertDialog(onDismissRequest={ pending=null },title={Text("合并备份到书架？")},text={Text("含原件的备份只添加新文档。仅记录备份会替换匹配原件的本机进度、收藏和标记；找不到原件时只报告，不创建空文档。")},confirmButton={TextButton(onClick={pending=null;run { val result=backup.restoreDetailed(uri);onRestored();buildString {
                append("新增 ${result.added} 本，恢复记录 ${result.matched} 本，跳过重复 ${result.skipped} 本。")
                if(result.missing.isNotEmpty()) append("\n缺失或不匹配的原件（${result.missing.size}）：\n" + result.missing.joinToString("\n"))
            } }}) { Text("恢复") }},dismissButton={TextButton(onClick={pending=null}){Text("取消")}}) }
}

internal fun copyOriginal(src: java.io.InputStream, dest: java.io.OutputStream, check: () -> Unit) {
    val buf = ByteArray(65536)
    while(true) { check(); val n = src.read(buf); if(n < 0) break; dest.write(buf,0,n) }
}

/** Android page ranges are zero-based. Render only requested pages at bounded resolution. */
private class OriginalPrint(private val ctx: Context, private val file: File, private val book: Book): PrintDocumentAdapter() {
    private lateinit var attributes: PrintAttributes
    private val scope = CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    override fun onLayout(old: PrintAttributes?, new: PrintAttributes, cancel: CancellationSignal, cb: LayoutResultCallback, extras: Bundle?) {
        attributes = new
        if(cancel.isCanceled) cb.onLayoutCancelled() else cb.onLayoutFinished(PrintDocumentInfo.Builder(book.name).setPageCount(book.pages).setContentType(PrintDocumentInfo.CONTENT_TYPE_DOCUMENT).build(),old != new)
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
            if(cancel.isCanceled) cb.onWriteCancelled() else cb.onWriteFinished(written)
        } catch(e: CancellationException) { cb.onWriteCancelled(); throw e } catch(e: OperationCanceledException) { cb.onWriteCancelled() } catch(e: Exception) {
            if (cancel.isCanceled) cb.onWriteCancelled() else cb.onWriteFailed(e.localizedMessage ?: "打印失败")
        } }
    }
    override fun onFinish() { scope.cancel(); super.onFinish() }
}

internal fun writePrintPages(ctx: Context, file: File, attrs: PrintAttributes, ranges: Array<PageRange>,
                             out: java.io.OutputStream, check: () -> Unit): Array<PageRange> {
    check()
    // PdfRenderer owns the descriptor only after successful construction.
    val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    val renderer = try { PdfRenderer(fd) } catch (failure: Throwable) {
        try { fd.close() } catch (close: IOException) { failure.addSuppressed(close) }
        throw failure
    }
    return renderer.use { src -> val pdf = PrintedPdfDocument(ctx, attrs); try {
        val written = mutableListOf<PageRange>()
        var start = -1; var end = -1
        for (i in 0 until src.pageCount) {
            check()
            if (ranges.none { i in it.start..it.end }) continue
            src.openPage(i).use { page ->
                val area = pdf.pageContentRect
                val scale = minOf(area.width().toFloat()/page.width, area.height().toFloat()/page.height)
                val w = page.width*scale; val h = page.height*scale
                val ratio = minOf(2f, 2048f/maxOf(w,h))
                val bitmap = Bitmap.createBitmap((w*ratio).toInt().coerceAtLeast(1), (h*ratio).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                try {
                    bitmap.eraseColor(Color.WHITE); page.render(bitmap,null,null,PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
                    check()
                    val p = pdf.startPage(i)
                    try {
                        val x=(area.width()-w)/2; val y=(area.height()-h)/2
                        p.canvas.drawBitmap(bitmap,null,RectF(x,y,x+w,y+h),Paint(Paint.FILTER_BITMAP_FLAG))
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
        // Check between spool writes, not just before and after native PDF serialization.
        val checkedOut = object : java.io.OutputStream() {
            override fun write(b: Int) { check(); out.write(b) }
            override fun write(b: ByteArray, off: Int, len: Int) {
                var sent = 0
                while (sent < len) {
                    check(); val n = minOf(65536, len - sent)
                    out.write(b, off + sent, n); sent += n
                }
            }
        }
        try { pdf.writeTo(checkedOut) } catch (failure: IOException) {
            check() // Native serialization can translate a cancelled write into IOException.
            throw failure
        }
        check()
        written.toTypedArray()
    } finally { pdf.close() } }
}
