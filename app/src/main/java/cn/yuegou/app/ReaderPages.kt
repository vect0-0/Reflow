package cn.yuegou.app

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import cn.yuegou.engine.PdfThumbnailLoader
import cn.yuegou.storage.Book
import cn.yuegou.storage.Library
import cn.yuegou.storage.PageNote
import kotlinx.coroutines.flow.collectLatest

@Composable
internal fun ReaderPages(book: Book, library: Library, page: Int, bookmarks: List<Int>, notes: List<PageNote>, password: CharArray?, content: () -> Unit, close: () -> Unit, jump: (Int) -> Unit, toggle: () -> Unit, editNote: (Int) -> Unit) {
    var tab by remember { mutableIntStateOf(0) }
    Dialog(onDismissRequest = close) {
        Surface(shape = MaterialTheme.shapes.medium) {
            Column(Modifier.padding(16.dp).heightIn(max = 620.dp)) {
                Text("文档导航", style = MaterialTheme.typography.headlineSmall)
                TextButton(onClick = content) { Text("内嵌目录、搜索与选取") }
                TabRow(selectedTabIndex = tab) {
                    listOf("页览", "书签", "便签").forEachIndexed { i, name -> Tab(selected = tab == i, onClick = { tab = i }, text = { Text(name) }) }
                }
                when (tab) {
                    0 -> {
                        val state = rememberLazyListState(initialFirstVisibleItemIndex = (page - 1).coerceAtLeast(0))
                        val loader = remember(book.id) { PdfThumbnailLoader(library.file(book.id), book.pages, openFd = { file -> if (book.encrypted) library.openReader(file,password) else android.os.ParcelFileDescriptor.open(file,android.os.ParcelFileDescriptor.MODE_READ_ONLY) }) }
                        val thumbnails = remember { mutableStateMapOf<Int, Bitmap?>() }
                        DisposableEffect(loader) { onDispose { loader.close() } }
                        // 仅为可见窗口及邻页保留 UI 引用，避免长文档浏览耗尽内存。
                        LaunchedEffect(loader) {
                            snapshotFlow { state.layoutInfo.visibleItemsInfo.map { it.index + 1 } }.collectLatest { visible ->
                                if (visible.isNotEmpty()) {
                                    val range = visible.first()..visible.last()
                                    thumbnails.keys.toList().filter { it !in (range.first - 2)..(range.last + 2) }.forEach { thumbnails.remove(it) }
                                    loader.updateWindow(range) { p, bitmap -> thumbnails[p] = bitmap }
                                }
                            }
                        }
                        LazyColumn(state = state, modifier = Modifier.weight(1f)) {
                            items(book.pages) { index ->
                                val p = index + 1
                                Row(Modifier.fillMaxWidth().clickable { jump(p) }.padding(8.dp)) {
                                    val bitmap = thumbnails[p]
                                    if (bitmap != null) Image(bitmap.asImageBitmap(), contentDescription = "第 $p 页缩略图", modifier = Modifier.size(100.dp))
                                    else Box(Modifier.size(100.dp)) { Text(if (thumbnails.containsKey(p)) "预览失败" else "加载中") }
                                    Text("第 $p 页" + if (p == page) " · 当前" else "", Modifier.padding(12.dp))
                                }
                                HorizontalDivider()
                            }
                        }
                    }
                    1 -> LazyColumn(Modifier.weight(1f)) { items(bookmarks) { p -> TextButton(onClick = { jump(p) }) { Text("第 $p 页") } } }
                    2 -> LazyColumn(Modifier.weight(1f)) { items(notes) { note -> Row { TextButton(onClick = { jump(note.page) }, modifier = Modifier.weight(1f)) { Text("第 ${note.page} 页 · ${note.text}") }; TextButton(onClick = { editNote(note.page) }) { Text("编辑") } } } }
                }
                TextButton(onClick = toggle) { Text(if (page in bookmarks) "取消当前页书签" else "收藏当前页") }
                TextButton(onClick = { editNote(page) }) { Text("当前页便签") }
                TextButton(onClick = close) { Text("关闭") }
            }
        }
    }
}
