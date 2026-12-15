package cn.yuegou.app

import android.content.*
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
import cn.yuegou.storage.Book
import cn.yuegou.storage.Library
import java.io.File
import java.io.OutputStream
import kotlinx.coroutines.*

@Composable
fun FileTools(library: Library, book: Book, onDismiss: () -> Unit, edited: File = library.file(book.id),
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
    var conversion by rememberSaveable { mutableStateOf(false) }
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
    if (conversion && !book.encrypted) {
        ConvertDialog(book, source, { conversion = false }, label)
        return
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
            if (!book.encrypted) TextButton({ conversion = true }, enabled = !work.busy) { Text("转为 TXT 或 Markdown") }
            TextButton(enabled = !work.busy && !book.encrypted, onClick = { imageOptions = true }) { Text("PDF 页面导出图片") }
            if (work.message.isNotEmpty()) Text(work.message)
        }
    }, confirmButton = { TextButton(onClick = if (work.busy) work::cancel else onDismiss) { Text(if (work.busy) "取消处理" else "关闭") } })
}

internal fun copyOriginal(src: java.io.InputStream, dest: OutputStream, check: () -> Unit) {
    val buf = ByteArray(65536)
    while (true) { check(); val n = src.read(buf); if (n < 0) break; dest.write(buf, 0, n) }
}
