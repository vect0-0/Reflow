package cn.yuegou.app

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import cn.yuegou.engine.PdfThumbnailLoader
import cn.yuegou.storage.*
import java.text.DateFormat
import java.util.Date

@Composable
internal fun Shelf(
    books: List<Book>, indexed: List<IndexedPdf>, favoriteIds: Set<String>, roots: List<AuthorizedRoot>, library: Library, folderPaths: Map<String,List<String>>,
    sort: ShelfSort, changeSort: (ShelfSort) -> Unit, refresh: (AuthorizedRoot) -> Unit,
    pick: () -> Unit, settings: () -> Unit, manageRoots: () -> Unit, open: (Book) -> Unit,
    openIndexed: (IndexedPdf) -> Unit, remove: (Book) -> Unit, favorite: (String, Boolean) -> Unit, hide: (String, Boolean) -> Unit,
    model: ShelfModel = viewModel(),
) {
    val section by model.section.collectAsState(); val rootId by model.root.collectAsState(); val path by model.path.collectAsState()
    val query by model.query.collectAsState(); val showHidden by model.hidden.collectAsState()
    val root = roots.find { it.uri.toString() == rootId }
    var confirm by remember { mutableStateOf<Book?>(null) }
    val folders = section == ShelfSection.FOLDERS && query.isBlank()
    val src = remember(indexed, folders, rootId, path) { if (folders) indexed.filter { it.rootUri.toString() == rootId && it.folder == path } else indexed }
    val allRows = remember(books, src, showHidden, folders) {
        if (folders) {
            val copies = books.associateBy { it.id }; val recency = books.mapIndexed { index, book -> book.id to index }.toMap()
            src.filter { showHidden || !it.hidden }.map { pdf -> ShelfDocument(pdf.bookId ?: pdf.id, copies[pdf.bookId], listOf(pdf)) }
                .sortedBy { recency[it.key] ?: Int.MAX_VALUE }
        } else shelfDocuments(books, src, { it.bookId }, showHidden)
    }
    val rows = remember(allRows, section, query, sort, favoriteIds) {
        val term = query.trim()
        val filtered = allRows.filter { row ->
            if (term.isNotEmpty()) row.matches(term) else when (section) {
                ShelfSection.RECENT -> row.book != null
                ShelfSection.STARS -> row.key in favoriteIds
                else -> true
            }
        }
        if (section == ShelfSection.RECENT && term.isEmpty()) filtered else orderDocuments(filtered, sort)
    }
    val children = remember(indexed, folderPaths, rootId, path, showHidden, sort) {
        val counts = subfolders(indexed.filter { it.rootUri.toString() == rootId && (showHidden || !it.hidden) }.map { it.folder }, path)
        val childrenIncludingEmpty = subfolders(folderPaths[rootId].orEmpty(), path).keys.associateWith { 0 } + counts
        val collator = java.text.Collator.getInstance()
        childrenIncludingEmpty.entries.sortedWith { a,b -> collator.compare(a.key,b.key) * (if (sort == ShelfSort.NAME_DESC) -1 else 1) }
    }
    val home = section == ShelfSection.RECENT && query.isBlank()
    val hero = if (home) rows.firstOrNull()?.book else null
    val list = rememberLazyListState()
    LaunchedEffect(section, rootId, path, query, sort) { list.scrollToItem(0) }
    BackHandler(section != ShelfSection.RECENT || query.isNotBlank()) { model.back() }
    Column(Modifier.widthIn(max = 760.dp).fillMaxSize().padding(horizontal = 20.dp)) {
        Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            if (!home) TextButton(onClick = { model.back() }) { Text("返回") }
            Text(if (home) "阅构" else if (query.isNotBlank()) "搜索文档" else section.label, Modifier.weight(1f), style = MaterialTheme.typography.headlineLarge)
            AppearanceButton()
            TextButton(onClick = settings) { Text("设置") }
        }
        OutlinedTextField(query, model::search, Modifier.fillMaxWidth().padding(vertical = 6.dp), singleLine = true,
            shape = RoundedCornerShape(24.dp), placeholder = { Text("搜索文档、目录") },
            trailingIcon = if (query.isNotEmpty()) ({ TextButton(onClick = { model.search("") }) { Text("清除") } }) else null)
        LazyColumn(Modifier.weight(1f), state = list, contentPadding = PaddingValues(vertical = 8.dp)) {
            if (hero != null) item(key = "hero") { ContinueCard(hero, library, open) {
                DocumentMenu(rows.first(), hero.id in favoriteIds, { favorite(hero.id, hero.id !in favoriteIds) },
                    { pdf -> hide(pdf.id, !pdf.hidden) }, { confirm = it })
            } }
            if (folders && root != null) item { FolderBreadcrumb(root, path, model) }
            item {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(when { query.isNotBlank() -> "搜索结果 · ${rows.size}"; folders -> path.substringAfterLast('/').ifEmpty { root?.name ?: "授权目录" }; else -> section.label },
                        Modifier.weight(1f), style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (home) TextButton(onClick = { model.visit(ShelfSection.ALL) }) { Text("全部文档 ›") }
                    else ShelfSortMenu(sort, changeSort, showHidden, model::showHidden)
                }
            }
            if (folders && root == null) {
                items(roots, key = { "root:${it.uri}" }) { r ->
                    FolderRow(r.name, if (r.authorized) "授权目录" else "授权已失效 · 前往管理", action = {
                        if (r.authorized) model.visit(ShelfSection.FOLDERS, r.uri.toString()) else manageRoots()
                    })
                }
                item { TextButton(onClick = manageRoots) { Text("管理授权目录") } }
            } else if (folders && root != null) {
                item { if (root.authorized) TextButton(onClick = { refresh(root) }) { Text("刷新目录") } else TextButton(onClick = manageRoots) { Text("授权已失效，前往管理") } }
                items(children, key = { "dir:${it.key}" }) { (dir, count) -> FolderRow(dir, "$count 份 PDF") {
                    model.visit(ShelfSection.FOLDERS, rootId, if (path.isEmpty()) dir else "$path/$dir")
                } }
            }
            val documents = if (hero != null) rows.drop(1) else rows
            items(documents, key = { "doc:${if (folders) it.sources.single().id else it.key}" }) { row ->
                DocumentRow(row, row.key in favoriteIds, { if (folders) openIndexed(row.sources.single()) else row.book?.let(open) ?: row.sources.firstOrNull()?.let(openIndexed) },
                    { favorite(row.key, row.key !in favoriteIds) }, { pdf -> hide(pdf.id, !pdf.hidden) }, { confirm = it })
            }
            if (documents.isEmpty() && (!folders || (if (root == null) roots.isEmpty() else children.isEmpty()))) item {
                Text(when { query.isNotBlank() -> "没有找到匹配的文件，试试其他关键词。"; home && hero != null -> "暂无其他阅读记录"; home -> "打开一份 PDF 后，即可在这里继续阅读。"; section == ShelfSection.STARS -> "还没有收藏。可从文档的更多操作中添加。"; folders && root == null -> "尚未添加授权目录。"; folders -> "此目录暂无可见 PDF。"; else -> "没有可见文档。" },
                    Modifier.padding(vertical = 18.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        HorizontalDivider()
        Row(Modifier.fillMaxWidth().padding(vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { model.visit(ShelfSection.FOLDERS) }) { Text("文件夹") }
                TextButton(onClick = { model.visit(ShelfSection.STARS) }) { Text("收藏") }
                var photos by remember { mutableStateOf(false) }
                TextButton(onClick = { photos = true }) { Text("图片转 PDF") }
                if (photos) PhotosToPdf { photos = false }
            }
            Button(onClick = pick) { Text("打开 PDF") }
        }
    }
    confirm?.let { b -> AlertDialog(onDismissRequest = { confirm = null }, title = { Text("从书架移除") },
        text = { Text("将移除《${b.name}》的本地副本、已保存的修改、阅读进度、书签和批注。这些记录不能从原件恢复；来源 PDF 不会被删除。") },
        confirmButton = { TextButton(onClick = { confirm = null; remove(b) }) { Text("移除") } }, dismissButton = { TextButton(onClick = { confirm = null }) { Text("取消") } }) }
}

@Composable private fun ShelfSortMenu(sort: ShelfSort, set: (ShelfSort) -> Unit, hidden: Boolean, show: (Boolean) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Box { TextButton(onClick = { menu = true }) { Text("排序 · ${sort.label}") }; DropdownMenu(menu, { menu = false }) {
        ShelfSort.entries.forEach { item -> DropdownMenuItem(text = { Text(item.label) }, onClick = { set(item); menu = false }) }
        HorizontalDivider()
        DropdownMenuItem(text = { Text(if (hidden) "不显示隐藏来源" else "显示隐藏来源") }, onClick = { show(!hidden); menu = false })
    } }
}

@Composable private fun FolderBreadcrumb(root: AuthorizedRoot, path: String, model: ShelfModel) {
    val parts = path.split('/').filter { it.isNotEmpty() }
    Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = { model.visit(ShelfSection.FOLDERS) }) { Text("文件夹") }
        listOf(root.name).plus(parts).forEachIndexed { i, title -> Text("/"); TextButton(onClick = { model.visit(ShelfSection.FOLDERS, root.uri.toString(), parts.take(i).joinToString("/")) }) { Text(title) } }
    }
}
@Composable private fun FolderRow(title: String, subtitle: String, action: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = action).padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Tile("▱"); Column(Modifier.weight(1f)) { Text(title, style = MaterialTheme.typography.titleMedium); Meta(subtitle) }; Text("›")
    }; HorizontalDivider()
}
@Composable private fun Tile(label: String) {
    Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.secondaryContainer) { Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) { Text(label, style = MaterialTheme.typography.labelLarge) } }
}
@Composable private fun Meta(label: String) = Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)

@Composable private fun ContinueCard(book: Book, library: Library, open: (Book) -> Unit, actions: @Composable () -> Unit) {
    val theme = LocalReadAppearance.current.theme
    val edition = when (theme) {
        ReadTheme.PROOF -> "修订本"
        ReadTheme.QUEST -> "河谷勘察图志"
        ReadTheme.PIXEL -> "存档槽 01"
        else -> "阅读记录"
    }
    Text("继续阅读", Modifier.padding(vertical = 8.dp), style = MaterialTheme.typography.titleLarge)
    val coverInk = if (theme.dark) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onPrimary
    Surface(shape = RoundedCornerShape(if (theme == ReadTheme.PIXEL) 4.dp else 16.dp),
        color = if (theme.dark) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.primary,
        contentColor = coverInk,
        onClick = { open(book) }, modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(edition, Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
                ShelfArtwork(Modifier.width(84.dp).height(34.dp))
                actions()
            }
            Row(Modifier.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            var cover by remember(book.id) { mutableStateOf<Bitmap?>(null) }
            DisposableEffect(book.id) {
                val loader = if (book.encrypted) null else PdfThumbnailLoader(library.file(book.id), pageCount = 1, maxEdgePx = 192)
                loader?.updateWindow(1..1) { _, bmp -> cover = bmp }; onDispose { loader?.close() }
            }
            Box(Modifier.width(66.dp).height(90.dp).background(MaterialTheme.colorScheme.secondaryContainer), contentAlignment = Alignment.Center) {
                cover?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize()) } ?: Text("PDF", color = MaterialTheme.colorScheme.onSecondaryContainer)
            }
            Column(Modifier.weight(1f)) {
                Text(book.name, maxLines = 3, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleLarge)
                val progress = (book.page.toFloat() / book.pages.coerceAtLeast(1)).coerceIn(0f, 1f)
                Text("第 ${book.page} / ${book.pages} 页 · ${(100 * progress).toInt()}%", style = MaterialTheme.typography.bodySmall)
                LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth().padding(vertical = 7.dp),
                    color = coverInk, trackColor = coverInk.copy(alpha = .25f))
                FilledTonalButton(onClick = { open(book) }) { Text("继续阅读 ›") }
            }
            }
        }
    }
}

@Composable private fun DocumentRow(row: ShelfDocument, starred: Boolean, open: () -> Unit, favorite: () -> Unit, hide: (IndexedPdf) -> Unit, remove: (Book) -> Unit) {
    val pdf = row.sources.firstOrNull(); val book = row.book
    val source = pdf?.let { listOf(it.rootName, it.folder).filter(String::isNotBlank).joinToString("/") } ?: "本地副本"
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.weight(1f).clickable(onClick = open).padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Tile("PDF"); Column {
                Text(row.name, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
                Meta(listOfNotNull(source, if (starred) "已收藏" else null, if (pdf?.hidden == true) "已隐藏" else null).joinToString(" · "))
                val meta = listOfNotNull(book?.let { "第 ${it.page} / ${it.pages} 页" }, row.modified?.let { "修改于 ${DateFormat.getDateInstance().format(Date(it))}" }, pdf?.sizeBytes?.let { android.text.format.Formatter.formatShortFileSize(androidx.compose.ui.platform.LocalContext.current, it) }).joinToString(" · ")
                if (meta.isNotEmpty()) Meta(meta)
            }
        }
        DocumentMenu(row, starred, favorite, hide, remove)
    }; HorizontalDivider()
}

@Composable private fun DocumentMenu(row: ShelfDocument, starred: Boolean, favorite: () -> Unit, hide: (IndexedPdf) -> Unit, remove: (Book) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    val pdf = row.sources.firstOrNull(); val book = row.book
        Box { IconButton(onClick = { menu = true }, modifier = Modifier.semantics { contentDescription = "更多操作：${row.name}" }) { Text("⋮") }
            DropdownMenu(menu, { menu = false }) {
                DropdownMenuItem(text = { Text(if (starred) "取消收藏" else "收藏") }, onClick = { menu = false; favorite() })
                if (pdf != null) DropdownMenuItem(text = { Text(if (pdf.hidden) "取消隐藏来源" else "隐藏来源") }, onClick = { menu = false; hide(pdf) })
                if (book != null) DropdownMenuItem(text = { Text("从书架移除") }, onClick = { menu = false; remove(book) })
            }
        }
}
