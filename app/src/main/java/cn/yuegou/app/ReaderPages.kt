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
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.unit.dp
import cn.yuegou.engine.*
import cn.yuegou.storage.Book
import cn.yuegou.storage.Library
import cn.yuegou.storage.ProtectedPdfSession
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest

@Composable
internal fun ReaderPages(book: Book, file: java.io.File, library: Library, page: Int, bookmarks: List<Int>, protectedSession: ProtectedPdfSession?, session: PdfContentSession, askPage: () -> Unit, close: () -> Unit, jump: (Int) -> Unit, toggle: () -> Unit, web: (String) -> Unit) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    UiSheet("文档导航", close, scroll = false, footer = {
        HorizontalDivider()
        UiActionRow(R.drawable.lc_book_open, "跳转到页码", "$page / ${book.pages}", chevron = true, click = askPage)
    }) {
        UiSegments(listOf("目录", "缩略图", "书签"), tab) { tab = it }
        Spacer(Modifier.height(8.dp))
        when (tab) {
            1 -> {
                val state = rememberLazyListState(initialFirstVisibleItemIndex = (page - 1).coerceAtLeast(0))
                LaunchedEffect(page) { state.scrollToItem((page - 1).coerceAtLeast(0)) }
                val loader = remember(file, protectedSession) { PdfThumbnailLoader(file, book.pages, openFd = { file ->
                    if (book.encrypted) library.openReader(book, file, protectedSession = checkNotNull(protectedSession))
                    else ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                }) }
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
            0 -> {
                var outline by remember { mutableStateOf(emptyList<ContentOutline>()) }
                var status by remember { mutableStateOf("读取目录中…") }
                var labels by remember { mutableStateOf(emptyList<String>()) }
                LaunchedEffect(session) { try {
                    outline = session.outline()
                    labels = session.labels().takeIf { values -> values.withIndex().any { (i,label) -> label != (i+1).toString() } }.orEmpty()
                    status = if (outline.isEmpty()) "无内嵌目录" else ""
                } catch (e: CancellationException) { throw e } catch (_: Exception) { status = "目录读取失败" } }
                if (status.isNotEmpty()) Text(status, Modifier.padding(12.dp))
                val current = remember(outline, page) {
                    outline.indexOfLast { ((it.target as? ContentTarget.Page)?.page ?: Int.MAX_VALUE) <= page }
                }
                var collapsed by remember(outline) { mutableStateOf(emptySet<Int>()) }
                val visible = remember(outline, collapsed) {
                    var hiddenAt = Int.MAX_VALUE
                    outline.indices.filter { i ->
                        if (outline[i].depth > hiddenAt) false else {
                            hiddenAt = if (i in collapsed) outline[i].depth else Int.MAX_VALUE
                            true
                        }
                    }
                }
                val state = rememberLazyListState()
                LaunchedEffect(outline) {
                    if (current >= 0) state.scrollToItem((current - 2).coerceAtLeast(0))
                }
                LazyColumn(state = state) {
                    items(visible, key = { "outline:$it" }) { i ->
                        val node = outline[i]
                        val children = (outline.getOrNull(i + 1)?.depth ?: -1) > node.depth
                        fun fold() { collapsed = if (i in collapsed) collapsed - i else collapsed + i }
                        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .background(if (current == i) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface)
                            .clickable(enabled = node.target != null || children) {
                                when (val target = node.target) {
                                    is ContentTarget.Page -> jump(target.page)
                                    is ContentTarget.Web -> web(target.url)
                                    null -> fold()
                                }
                            }.padding(start = (node.depth.coerceIn(0, 5) * 12).dp, end = 8.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            if (children) IconButton(::fold, Modifier.rotate(if (i in collapsed) 0f else 90f)) {
                                Glyph(R.drawable.lc_chevron_right, if (i in collapsed) "展开" else "折叠")
                            }
                            Text(node.title.ifBlank { "未命名章节" }, Modifier.weight(1f).padding(8.dp),
                                color = if (i == current) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
                            (node.target as? ContentTarget.Page)?.let { Text(it.page.toString()) }
                        }
                    }
                    if(labels.isNotEmpty()) item { Text("印刷页标签 · 实际页码",Modifier.padding(8.dp),style=MaterialTheme.typography.labelMedium) }
                    items(labels.size) { i -> TextButton(onClick={jump(i+1)}) { Text("${labels[i]} · 第 ${i+1} 页") } }
                }
            }
            2 -> {
                TextButton(onClick = toggle) { Text(if (page in bookmarks) "取消当前页书签" else "添加当前页书签") }
                if (bookmarks.isEmpty()) Text("尚无书签", Modifier.padding(12.dp))
                LazyColumn {
                    items(bookmarks) { p -> TextButton(onClick = { jump(p) }) { Text("第 $p 页") } }
                }
            }
        }
    }
}
