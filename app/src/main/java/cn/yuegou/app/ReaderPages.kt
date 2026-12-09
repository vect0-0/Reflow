package cn.yuegou.app

import android.graphics.Bitmap
import android.os.ParcelFileDescriptor
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import cn.yuegou.engine.*
import cn.yuegou.storage.Book
import cn.yuegou.storage.Library
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest

@Composable
internal fun ReaderPages(book: Book, library: Library, page: Int, bookmarks: List<Int>, password: CharArray?, session: PdfContentSession, close: () -> Unit, jump: (Int) -> Unit, toggle: () -> Unit, web: (String) -> Unit) {
    val ctx = LocalContext.current
    val libraryNotes = remember(ctx) { cn.yuegou.storage.ReadingMarks(ctx) }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    Column(Modifier.fillMaxSize().padding(horizontal = 8.dp)) {
        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Text("文档导航", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            TextButton(onClick = close) { Text("收起") }
        }
        TabRow(tab) { listOf("页览", "目录", "书签").forEachIndexed { i, name -> Tab(tab == i, { tab = i }, text = { Text(name) }) } }
        when (tab) {
            0 -> {
                val state = rememberLazyListState(initialFirstVisibleItemIndex = (page - 1).coerceAtLeast(0))
                LaunchedEffect(page) { state.scrollToItem((page - 1).coerceAtLeast(0)) }
                val loader = remember(book.id) { PdfThumbnailLoader(library.file(book.id), book.pages, openFd = { file -> if (book.encrypted) library.openReader(file,password) else ParcelFileDescriptor.open(file,ParcelFileDescriptor.MODE_READ_ONLY) }) }
                val thumbnails = remember(loader) { mutableStateMapOf<Int, Bitmap?>() }
                DisposableEffect(loader) { onDispose { loader.close() } }
                LaunchedEffect(loader) {
                    snapshotFlow { state.layoutInfo.visibleItemsInfo.map { it.index + 1 } }.collectLatest { visible ->
                        if (visible.isNotEmpty()) {
                            val range = visible.first()..visible.last()
                            thumbnails.keys.toList().filter { it !in (range.first - 2)..(range.last + 2) }.forEach { thumbnails.remove(it) }
                            loader.updateWindow(range) { p, bitmap -> thumbnails[p] = bitmap }
                        }
                    }
                }
                LazyColumn(state = state) { items(book.pages) { index ->
                    val p = index + 1
                    Row(Modifier.fillMaxWidth().background(if (p == page) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface).clickable { jump(p) }.padding(8.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        val bitmap = thumbnails[p]
                        if (bitmap != null) Image(bitmap.asImageBitmap(), "第 $p 页缩略图", Modifier.size(80.dp))
                        else Box(Modifier.size(80.dp)) { Text(if (thumbnails.containsKey(p)) "预览失败" else "加载中") }
                        Text("第 $p 页" + if (p == page) " · 当前" else "", Modifier.padding(8.dp))
                    }
                } }
            }
            1 -> {

                var outline by remember { mutableStateOf(emptyList<ContentOutline>()) }
                var status by remember { mutableStateOf("读取目录中…") }
                var labels by remember { mutableStateOf(emptyList<String>()) }
                LaunchedEffect(book.id) { try {
                    outline = session.outline()
                    labels = session.labels().takeIf { values -> values.withIndex().any { (i,label) -> label != (i+1).toString() } }.orEmpty()
                    status = if (outline.isEmpty()) "无内嵌目录" else ""
                } catch (e: CancellationException) { throw e } catch (_: Exception) { status = "目录读取失败" } }
                if (status.isNotEmpty()) Text(status, Modifier.padding(12.dp))
                LazyColumn { items(outline) { node -> TextButton(enabled = node.target != null, onClick = { when(val t=node.target) { is ContentTarget.Page -> jump(t.page); is ContentTarget.Web -> web(t.url); null -> Unit } }, modifier=Modifier.padding(start=(node.depth.coerceIn(0,6)*8).dp)) { Text(node.title.ifBlank { "未命名章节" }) } }
                    if(labels.isNotEmpty()) item { Text("印刷页标签 · 实际页码",Modifier.padding(8.dp),style=MaterialTheme.typography.labelMedium) }
                    items(labels.size) { i -> TextButton(onClick={jump(i+1)}) { Text("${labels[i]} · 第 ${i+1} 页") } }
                }
            }
            2 -> {
                TextButton(onClick = toggle) { Text(if (page in bookmarks) "取消当前页书签" else "添加当前页书签") }
                if (bookmarks.isEmpty()) Text("尚无书签", Modifier.padding(12.dp))
                val notes = produceState(emptyList<cn.yuegou.storage.PageNote>(),book.id) {
                    try { value = libraryNotes.notes(book.id) } catch(e: CancellationException){throw e} catch(_:Exception){ /* Optional legacy records do not block bookmarks. */ }
                }.value
                LazyColumn {
                    items(bookmarks) { p -> TextButton(onClick = { jump(p) }) { Text("第 $p 页") } }
                    if(notes.isNotEmpty()) item { Text("历史页级记录（无原文位置）",Modifier.padding(8.dp),style=MaterialTheme.typography.labelMedium) }
                    items(notes) { note -> TextButton(onClick={jump(note.page)}) { Text("第 ${note.page} 页 · ${note.text}") } }
                }
            }
        }
    }
}
