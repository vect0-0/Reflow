package cn.yuegou.app

import android.content.*
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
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

internal enum class PdfSource(val title: String, val detail: String) {
    ORIGINAL("导入原件", "不含后续编辑"),
    SAVED("已保存副本", "含已保存的 PDF 标记"),
    SAVE("保存当前修改并输出", "保存为新副本，不覆盖原件")
}

internal fun pdfSources(restricted: Boolean, saved: Boolean, dirty: Boolean) = buildList {
    add(PdfSource.ORIGINAL)
    if (!restricted && saved) add(PdfSource.SAVED)
    if (!restricted && dirty) add(PdfSource.SAVE)
}

@Composable
internal fun PdfDocumentRow(book: Book, detail: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.primary) {
            Glyph(R.drawable.lc_file_text)
        }
        Spacer(Modifier.width(12.dp))
        Column {
            Text(book.name, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text("PDF · $detail", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    HorizontalDivider()
}

@Composable
fun FileTools(library: Library, book: Book, onDismiss: () -> Unit, edited: File = library.file(book.id),
              preferSaved: Boolean = false, prepareSaved: (suspend () -> File)? = null,
              convert: Boolean = false, dirty: Boolean = false, saving: Boolean = false,
              saveForOutput: ((String) -> Unit)? = null, resume: String? = null, consumed: () -> Unit = {}) {
    val ctx = LocalContext.current
    val original = remember(library, book.id) { library.file(book.id) }
    val restricted = book.encrypted || book.readOnlyOriginal
    val sources = pdfSources(restricted, edited != original || preferSaved, dirty && saveForOutput != null)
    var choice by rememberSaveable(book.id, edited.path) {
        mutableStateOf(if (preferSaved && PdfSource.SAVED in sources) PdfSource.SAVED else PdfSource.ORIGINAL)
    }
    val version = choice.takeIf { it in sources } ?: sources.first()
    var resolved by remember(book.id, edited) { mutableStateOf<File?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val useSaved = version == PdfSource.SAVED
    val preparing = useSaved && prepareSaved != null && resolved == null
    val source = if (useSaved) resolved ?: edited else original
    val label = if (useSaved) "已保存编辑副本" else "原件"
    val name = safeOutputStem(book.name) + (if (useSaved) "-已保存" else "") + ".pdf"
    val work = rememberOutputWork()
    var imageOptions by rememberSaveable(book.id) { mutableStateOf(false) }
    var conversion by rememberSaveable { mutableStateOf(false) }
    val outputId = "${book.id}:${book.revision}:$version:${source.path}"
    var requested by rememberSaveable(book.id) { mutableStateOf<String?>(null) }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val intended = requested
        requested = null
        if (uri == null) work.message = "已取消，未导出文件"
        else if (intended != outputId || preparing) error = "输出版本尚未就绪，请重新选择目录。"
        else work.start { check ->
            withContext(Dispatchers.IO) {
                source.inputStream().use { input ->
                    check()
                    val actual = NewOutputDirectory(ctx.contentResolver, uri).write(name, "application/pdf") { copyOriginal(input, it, check) }
                    "已导出$label：$actual"
                }
            }
        }
    }
    if (conversion && !book.encrypted && !preparing) {
        ConvertDialog(book, source, { conversion = false }, label)
        return
    }
    if (imageOptions && !book.encrypted && !preparing) {
        PdfToImages(source, name, label) { imageOptions = false }
        return
    }

    fun deliver(action: String) {
        if (work.busy || saving || preparing) return
        if (version == PdfSource.SAVE) {
            saveForOutput?.invoke(action)
            return
        }
        when (action) {
            "share" -> work.start { check ->
                val file = withContext(Dispatchers.IO) { shareSnapshot(ctx, source, check) }
                val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.originals", file, name)
                val send = Intent(Intent.ACTION_SEND).setType("application/pdf").putExtra(Intent.EXTRA_STREAM, uri)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION).apply { clipData = ClipData.newRawUri("PDF", uri) }
                ctx.startActivity(Intent.createChooser(send, "分享 PDF $label"))
                "已打开系统分享面板"
            }
            "export" -> try { requested = outputId; export.launch(null) }
                catch (_: ActivityNotFoundException) { requested = null; error = "没有可用的目录选择器" }
            "convert" -> if (!book.encrypted) conversion = true
            "images" -> if (!book.encrypted) imageOptions = true
        }
    }

    LaunchedEffect(edited, version) {
        if (preparing) {
            try { resolved = requireNotNull(prepareSaved).invoke() }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) {
                consumed()
                error = "无法准备已保存副本，未输出文件。"
                choice = PdfSource.ORIGINAL
                conversion = false
                imageOptions = false
            }
        }
    }
    LaunchedEffect(resume, preparing, saving) {
        if (resume != null && !saving && !preparing) {
            consumed()
            // Never substitute the original after a failed or superseded save.
            if (useSaved) deliver(resume) else error = "已保存版本不可用，未输出文件。"
        }
    }

    val enabled = !work.busy && !saving && !preparing && requested == null
    val suffix = if (version == PdfSource.ORIGINAL) "原件" else "副本"
    UiSheet(if (convert) "格式转换" else "分享或导出", onDismiss, dismissible = !work.busy && !saving,
        footer = {
            Column {
                if (work.busy) TextButton(work::cancel) { Text("取消处理") }
                if (work.message.isNotEmpty()) Text(work.message)
                if (preparing || saving) LinearProgressIndicator(Modifier.fillMaxWidth())
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (!convert) Row(Modifier.padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    FilledTonalButton({ deliver("share") }, Modifier.weight(1f), enabled = enabled) { Text("分享$suffix") }
                    Button({ deliver("export") }, Modifier.weight(1.4f), enabled = enabled) { Text("导出$suffix") }
                }
            }
        }) {
        PdfDocumentRow(book, if (dirty) "有未保存的修改" else "${book.pages} 页")
        Text("输出版本", Modifier.padding(vertical = 12.dp), style = MaterialTheme.typography.labelLarge)
        for (item in sources) {
            val selected = version == item
            Row(Modifier.fillMaxWidth().selectable(selected, enabled = !work.busy && !saving && resume == null,
                role = Role.RadioButton, onClick = { choice = item; work.message = ""; error = null })
                .padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(item.title, style = MaterialTheme.typography.titleMedium, color = if (selected)
                        MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
                    Text(item.detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                RadioButton(selected, null)
            }
        }
        HorizontalDivider()
        Text(if (book.encrypted) "加密文档仅可分享或导出原始密文。" else "个人笔记、私人高亮和书签不会写入 PDF。",
            Modifier.padding(vertical = 12.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (convert && !book.encrypted) {
            UiActionRow(R.drawable.lc_file_text, "PDF 页面导出图片", chevron = true, enabled = enabled) { deliver("images") }
            UiActionRow(R.drawable.lc_file_code, "转为 TXT 或 Markdown", chevron = true, enabled = enabled) { deliver("convert") }
        }
    }
}

internal fun copyOriginal(src: java.io.InputStream, dest: OutputStream, check: () -> Unit) {
    val buf = ByteArray(65536)
    while (true) { check(); val n = src.read(buf); if (n < 0) break; dest.write(buf, 0, n) }
}
