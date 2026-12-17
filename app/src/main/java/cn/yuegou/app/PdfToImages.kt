package cn.yuegou.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import cn.yuegou.engine.PdfConvert
import kotlinx.coroutines.*
import java.io.File
import java.io.IOException

@Composable
internal fun PdfToImages(file: File, name: String, version: String, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val work = rememberOutputWork()
    var count by remember(file) { mutableIntStateOf(0) }
    var ranges by rememberSaveable(file.path) { mutableStateOf("1") }
    var png by rememberSaveable { mutableStateOf(true) }
    var annotations by rememberSaveable { mutableStateOf(true) }
    var edge by rememberSaveable { mutableIntStateOf(2000) }
    LaunchedEffect(file) {
        try { count = withContext(Dispatchers.IO) { PdfConvert.withRenderer(file) { it.pageCount } } }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { work.message = "无法读取所选版本：${e.localizedMessage ?: "文件不可用"}" }
    }
    val pages = remember(ranges, count) { runCatching { parseOutputPages(ranges, count) } }
    val folder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        if (tree == null) work.message = "已取消，未生成图片"
        else work.start { check -> withContext(Dispatchers.IO) {
            val actualCount = PdfConvert.withRenderer(file) { it.pageCount }
            val selected = parseOutputPages(ranges, actualCount)
            val directory = NewOutputDirectory(ctx.contentResolver, tree)
            var completed = 0
            try {
                PdfConvert.rasterPages(ctx, file, selected, edge, annotations, check) { page, bitmap ->
                    val ext = if (png) "png" else "jpg"
                    val mime = if (png) "image/png" else "image/jpeg"
                    val number = page.toString().padStart(actualCount.toString().length, '0')
                    stagedOutput(ctx,check,{ ready ->
                        directory.write("${safeOutputStem(name)}-第${number}页.$ext", mime) { out ->
                            ready.inputStream().use { copyOriginal(it,out,check) }
                        }
                    }) { tmp ->
                        tmp.outputStream().use { out ->
                            if (!bitmap.compress(if (png) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG, 94, out)) {
                                throw IOException("无法编码第 $page 页")
                            }
                        }
                        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeFile(tmp.path,bounds)
                        require(bounds.outWidth == bitmap.width && bounds.outHeight == bitmap.height &&
                            bounds.outMimeType == mime) { "第 $page 页图片无法回读" }
                    }
                    completed++
                }
                "已导出 $completed 张图片，文件名含页码。"
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { "${e.localizedMessage ?: "导出中断"}。已完成 $completed / ${selected.size} 张；已完成的图片保留在所选目录。" }
        } }
    }
    AlertDialog(onDismissRequest = { if (!work.busy) onDismiss() }, title = { Text("PDF 页面导出图片") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("$version · ${if (count == 0) "正在读取页数" else "共 $count 页"}")
            OutlinedTextField(ranges, { ranges = it }, enabled = !work.busy, label = { Text("页码，例如 1,3-5") }, singleLine = true)
            if (count > 0 && pages.isFailure) Text(pages.exceptionOrNull()?.localizedMessage.orEmpty(), color = MaterialTheme.colorScheme.error)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(png, { png = true }, { Text("PNG") }, enabled = !work.busy)
                FilterChip(!png, { png = false }, { Text("JPG") }, enabled = !work.busy)
            }
            Text("输出长边（像素）")
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (size in listOf(1200, 2000, 3000)) FilterChip(edge == size, { edge = size }, { Text("$size") }, enabled = !work.busy)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(annotations, { annotations = it }, enabled = !work.busy)
                Text("包含 PDF 可见批注")
            }
            Text("原页内已合并的笔迹和图片会随正文一起输出。")
            if (work.message.isNotBlank()) Text(work.message)
        }
    }, confirmButton = { TextButton(onClick = { folder.launch(null) }, enabled = !work.busy && pages.isSuccess) { Text("选择输出目录") } },
        dismissButton = { TextButton(onClick = if (work.busy) work::cancel else onDismiss) { Text(if (work.busy) "取消处理" else "返回") } })
}
