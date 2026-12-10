package cn.yuegou.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import cn.yuegou.engine.PhotoOrientation
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import cn.yuegou.engine.PdfConvert
import kotlinx.coroutines.*
import java.io.File
import java.io.IOException

/** Both the preview and final PDF follow exactly the same decoder and orientation transform. */
internal fun readPhoto(ctx: Context, uri: Uri, quarterTurns: Int, longEdge: Int, check: () -> Unit): Bitmap {
    check()
    val tmp = File.createTempFile("photo-source-", ".img", ctx.cacheDir)
    try {
        (ctx.contentResolver.openAssetFileDescriptor(uri, "r") ?: throw IOException("无法打开图片")).use { asset ->
            asset.createInputStream().use { input ->
                tmp.outputStream().use { copyOriginal(input, it, check) }
                asset.parcelFileDescriptor.checkError()
                if (asset.length >= 0 && asset.length != tmp.length()) throw IOException("图片读取不完整")
            }
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(tmp.path, bounds)
        if (bounds.outMimeType !in setOf("image/png", "image/jpeg") || bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            throw IOException("请选择可读取的 JPG、JPEG 或 PNG 图片")
        }
        var sample = 1
        val max = maxOf(bounds.outWidth, bounds.outHeight).toLong()
        while ((max + sample - 1) / sample > longEdge) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample; inPreferredConfig = Bitmap.Config.ARGB_8888 }
        check()
        val raw = BitmapFactory.decodeFile(tmp.path, opts) ?: throw IOException("无法解码图片，文件可能已损坏")
        try {
            val exif = PhotoOrientation.read(tmp)
            val matrix = Matrix().apply {
                when (exif) {
                    2 -> setScale(-1f, 1f)
                    3 -> setRotate(180f)
                    4 -> setScale(1f, -1f)
                    5 -> { setRotate(90f); postScale(-1f, 1f) }
                    6 -> setRotate(90f)
                    7 -> { setRotate(90f); postScale(1f, -1f) }
                    8 -> setRotate(-90f)
                }
                postRotate((quarterTurns % 4) * 90f)
            }
            check()
            if (matrix.isIdentity) return raw
            val transformed = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true)
            if (transformed !== raw) raw.recycle()
            return transformed
        } catch (failure: Throwable) { raw.recycle(); throw failure }
    } finally { tmp.delete() }
}

@Composable
fun PhotosToPdf(onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val work = rememberOutputWork()
    var items by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    var turns by rememberSaveable { mutableStateOf(arrayListOf<Int>()) }
    var index by rememberSaveable { mutableIntStateOf(0) }
    var filename by rememberSaveable { mutableStateOf("图片合集") }
    val item = items.getOrNull(index)
    val turn = turns.getOrNull(index) ?: 0
    var preview by remember(item, turn) { mutableStateOf<Bitmap?>(null) }
    var previewName by remember(item) { mutableStateOf("") }
    var previewError by remember(item, turn) { mutableStateOf("") }
    LaunchedEffect(item, turn) {
        if (item == null) return@LaunchedEffect
        val uri = Uri.parse(item)
        try {
            val job = currentCoroutineContext()
            previewName = withContext(Dispatchers.IO) {
                runCatching { ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                    if (it.moveToFirst()) it.getString(0) else null
                } }.getOrNull() ?: "图片"
            }
            preview = withContext(Dispatchers.IO) { readPhoto(ctx, uri, turn, 640) { job.ensureActive() } }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { previewError = e.localizedMessage ?: "无法预览图片" }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isEmpty()) { work.message = "已取消选择" }
        else {
            val added = uris.map { it.toString() }.distinct().filter { it !in items }
            if (added.isNotEmpty()) {
                index = items.size
                items = ArrayList(items + added)
                turns = ArrayList(turns + List(added.size) { 0 })
            }
            work.message = if (added.isEmpty()) "已选择过这些图片" else ""
        }
    }
    fun move(delta: Int) {
        val target = index + delta
        items = ArrayList(items).apply { java.util.Collections.swap(this, index, target) }
        turns = ArrayList(turns).apply { java.util.Collections.swap(this, index, target) }
        index = target
    }
    val folder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        if (tree == null) work.message = "已取消，未生成 PDF"
        else work.start { check -> withContext(Dispatchers.IO) {
            val tmp = File.createTempFile("photo-book-", ".pdf", ctx.cacheDir)
            try {
                tmp.outputStream().use { out ->
                    PdfConvert.photos(ctx, items.size, out, check) { i ->
                        try { readPhoto(ctx, Uri.parse(items[i]), turns[i], 2400, check) }
                        catch (e: CancellationException) { throw e }
                        catch (e: IOException) { throw IOException("第 ${i + 1} 张图片：${e.localizedMessage ?: "读取失败"}", e) }
                    }
                }
                check()
                val name = safeOutputStem(filename) + ".pdf"
                val actual = NewOutputDirectory(ctx.contentResolver, tree).write(name, "application/pdf") { out ->
                    tmp.inputStream().use { copyOriginal(it, out, check) }
                }
                "已生成 $actual，共 ${items.size} 页。"
            } finally { tmp.delete() }
        } }
    }
    AlertDialog(onDismissRequest = { if (!work.busy) onDismiss() }, title = { Text("图片生成 PDF") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            TextButton(enabled = !work.busy, onClick = { picker.launch(arrayOf("image/jpeg", "image/png")) }) {
                Text(if (items.isEmpty()) "选择图片（可多选）" else "添加图片")
            }
            if (item != null) {
                Text("第 ${index + 1} / ${items.size} 页 · $previewName")
                val bitmap = preview
                if (bitmap != null) Image(bitmap.asImageBitmap(), "第 ${index + 1} 页方向预览",
                    Modifier.fillMaxWidth().height(155.dp), contentScale = ContentScale.Fit)
                else Text(if (previewError.isEmpty()) "正在读取预览…" else "无法预览：$previewError")
                Row {
                    TextButton({ index-- }, enabled = index > 0 && !work.busy) { Text("上一张") }
                    TextButton({ index++ }, enabled = index < items.lastIndex && !work.busy) { Text("下一张") }
                }
                Row {
                    TextButton({ move(-1) }, enabled = index > 0 && !work.busy) { Text("前移") }
                    TextButton({ move(1) }, enabled = index < items.lastIndex && !work.busy) { Text("后移") }
                    TextButton({ turns = ArrayList(turns).apply { set(index, (turn + 1) % 4) } }, enabled = !work.busy) { Text("右转") }
                }
                TextButton({ items = ArrayList(items).apply { removeAt(index) }; turns = ArrayList(turns).apply { removeAt(index) }
                    index = index.coerceAtMost(items.lastIndex).coerceAtLeast(0)
                }, enabled = !work.busy) { Text("移除本页") }
                OutlinedTextField(filename, { filename = it }, enabled = !work.busy, label = { Text("PDF 文件名") }, singleLine = true)
            }
            if (work.message.isNotEmpty()) Text(work.message)
        }
    }, confirmButton = { TextButton(onClick = { folder.launch(null) }, enabled = items.isNotEmpty() && filename.isNotBlank() && !work.busy) { Text("选择输出目录") } },
        dismissButton = { TextButton(onClick = if (work.busy) work::cancel else onDismiss) { Text(if (work.busy) "取消处理" else "关闭") } })
}
