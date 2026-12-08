package cn.yuegou.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.preferencesDataStore
import androidx.navigation.compose.*
import cn.yuegou.engine.*
import cn.yuegou.storage.AuthorizedRoot
import cn.yuegou.storage.Book
import cn.yuegou.storage.DirectoryLibrary
import cn.yuegou.storage.IndexedPdf
import cn.yuegou.storage.Library
import java.text.Collator
import java.util.Date
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.map

private val Context.settings by preferencesDataStore("settings")
private val darkKey = booleanPreferencesKey("dark")

class MainActivity : ComponentActivity() {
    private val incoming = Channel<Uri>(Channel.CONFLATED)
    private fun receive(intent: Intent?) {
        // 不接受外部指定的私有文件路径，只消费系统交付的内容 URI。
        if (intent?.action == Intent.ACTION_VIEW) intent.data?.takeIf { it.scheme == "content" }?.let { incoming.trySend(it) }
    }
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); receive(intent) }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) receive(intent)
        val library = Library(applicationContext)
        setContent { Reflow(library, incoming) }
    }
}

@Composable
private fun Reflow(library: Library, incoming: Channel<Uri>) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val nav = rememberNavController()
    val entry by nav.currentBackStackEntryAsState()
    val directory = remember(library) { DirectoryLibrary(ctx.applicationContext) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val systemDark = isSystemInDarkTheme()
    val dark by remember(systemDark) { ctx.settings.data.map { it[darkKey] ?: systemDark } }.collectAsState(systemDark)
    var books by remember { mutableStateOf<List<Book>>(emptyList()) }
    var roots by remember { mutableStateOf<List<AuthorizedRoot>>(emptyList()) }
    var indexed by remember { mutableStateOf<List<IndexedPdf>>(emptyList()) }
    var favoriteIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var indexRevision by remember { mutableIntStateOf(0) }
    var resumeRevision by remember { mutableIntStateOf(0) }
    var loaded by remember { mutableStateOf(false) }
    var secret by remember { mutableStateOf<CharArray?>(null) }
    var active by remember { mutableStateOf<Book?>(null) }
    var task by remember { mutableStateOf<Job?>(null) }
    var taskTitle by remember { mutableStateOf("正在处理文档") }
    var error by remember { mutableStateOf<String?>(null) }

    // 回到前台时重新检查持久授权，不自动重扫，也不把撤权误认为删除本地副本。
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) resumeRevision++
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    suspend fun refreshBooks() {
        books = withContext(Dispatchers.IO) { library.list() }
        loaded = true
    }
    LaunchedEffect(entry?.destination?.route) {
        if (entry?.destination?.route == "shelf") { active = null; secret = null }
        if (!loaded || entry?.destination?.route == "shelf") {
            try { refreshBooks() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                loaded = true
                error = e.localizedMessage ?: "无法读取书架"
            }
        }
    }
    LaunchedEffect(indexRevision, resumeRevision) {
        try {
            val currentRoots = directory.roots()
            val currentIndex = directory.list(includeHidden = true)
            val currentFavorites = directory.favoriteIds()
            roots = currentRoots
            indexed = currentIndex
            favoriteIds = currentFavorites
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = e.localizedMessage ?: "无法读取目录索引" }
    }
    fun runTask(title: String = "正在处理文档", operation: suspend () -> Unit) {
        if (task?.isActive == true) return
        taskTitle = title
        // 先保存任务，再执行操作，保证同步完成或取消也能清理进度弹窗。
        task = scope.launch(start = CoroutineStart.LAZY) {
            try { operation() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = e.localizedMessage ?: "操作失败，请重试" }
            finally { task = null }
        }
        task?.start()
    }
    fun updateIndex(title: String, operation: suspend () -> Unit) = runTask(title) {
        try { operation() } finally { indexRevision++ }
    }
    var pendingPassword by remember { mutableStateOf<Pair<Uri?,String?>?>(null) }
    var badPassword by remember { mutableStateOf(false) }
    DisposableEffect(secret) { val value = secret; onDispose { value?.fill('\u0000') } }
    fun open(uri: Uri?, id: String?, password: CharArray? = null) = runTask {
        // 索引只记录来源；点开时沿用原有校验、导入和阅读流程。
        val book = try { withContext(Dispatchers.IO) { if (uri != null) library.importPdf(uri,password) else library.reopen(requireNotNull(id),password) }.also { secret = password?.copyOf() } }
        catch (e: cn.yuegou.storage.PdfPasswordException) { badPassword = e.wrongPassword; pendingPassword = uri to id; return@runTask }
        finally { password?.fill('\u0000') }
        pendingPassword = null
        active = book
        refreshBooks()
        nav.navigate("read/${book.id}") { popUpTo("shelf") }
    }
    fun removeBook(book: Book) = runTask {
        withContext(Dispatchers.IO) { library.remove(book.id) }
        refreshBooks()
    }
    suspend fun scanRoot(uri: Uri) {
        val count = directory.scan(uri)
        Toast.makeText(ctx, "扫描完成，发现 $count 份 PDF", Toast.LENGTH_SHORT).show()
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) open(uri, null) else Toast.makeText(ctx, "已取消选择", Toast.LENGTH_SHORT).show()
    }
    var expectedRoot by rememberSaveable { mutableStateOf<String?>(null) }
    val treePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val expected = expectedRoot
        expectedRoot = null
        when {
            uri == null -> Unit
            expected != null && uri.toString() != expected -> error = "请选择原目录重新授权；如需添加其他目录，请使用「添加目录」。"
            else -> updateIndex("正在扫描目录") {
                directory.authorize(uri)
                scanRoot(uri)
            }
        }
    }
    LaunchedEffect(incoming) { for (uri in incoming) { task?.join(); open(uri, null) } }
    val palette = if (dark) darkColorScheme(
        primary = Color(0xFFFFB4A7), onPrimary = Color(0xFF55211A),
        surface = Color(0xFF232B32), onSurface = Color(0xFFF2F1EA),
        onSurfaceVariant = Color(0xFFC1C9CB), outlineVariant = Color(0xFF435058),
    ) else lightColorScheme(
        primary = Color(0xFFAB3025), onPrimary = Color.White,
        surface = Color(0xFFF4F5F1), onSurface = Color(0xFF19221F),
        onSurfaceVariant = Color(0xFF4D5B55), outlineVariant = Color(0xFFCFD6CD),
    )
    MaterialTheme(colorScheme = palette) {
        Surface(Modifier.fillMaxSize()) { Box(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
            NavHost(nav, "shelf") {
                composable("shelf") {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                        Shelf(
                            books = books, indexed = indexed, favoriteIds = favoriteIds,
                            pick = { picker.launch(arrayOf("application/pdf")) },
                            settings = { nav.navigate("settings") },
                            manageRoots = { nav.navigate("roots") },
                            open = { open(null, it.id) }, openIndexed = { open(it.uri, null) },
                            remove = ::removeBook,
                            favorite = { id, enabled -> updateIndex("正在更新收藏") { directory.setFavorite(id, enabled) } },
                            hide = { id, enabled -> updateIndex("正在更新显示状态") { directory.setHidden(id, enabled) } },
                        )
                    }
                }
                composable("roots") {
                    var confirm by remember { mutableStateOf<AuthorizedRoot?>(null) }
                    Column(Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 12.dp)) {
                        TextButton(onClick = { nav.popBackStack() }) { Text("返回书架") }
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text("目录管理", Modifier.weight(1f), style = MaterialTheme.typography.headlineMedium)
                            TextButton(onClick = { expectedRoot = null; treePicker.launch(null) }) { Text("添加目录") }
                        }
                        Text("只查找你授权的目录及其子目录。扫描不会复制 PDF。", Modifier.padding(vertical = 8.dp))
                        HorizontalDivider()
                        if (roots.isEmpty()) Text("尚未添加目录", Modifier.padding(vertical = 16.dp))
                        LazyColumn(Modifier.weight(1f)) {
                            items(roots, key = { it.uri.toString() }) { root ->
                                Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                                    Text(root.name, style = MaterialTheme.typography.titleMedium)
                                    Text(
                                        if (root.authorized) "已授权" else "授权已失效，无法访问",
                                        color = if (root.authorized) palette.onSurfaceVariant else palette.error,
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                    Row {
                                        if (root.authorized) {
                                            TextButton(onClick = { updateIndex("正在扫描目录") { scanRoot(root.uri) } }) { Text("重新扫描") }
                                        } else {
                                            TextButton(onClick = { expectedRoot = root.uri.toString(); treePicker.launch(root.uri) }) { Text("重新授权") }
                                        }
                                        TextButton(onClick = { confirm = root }) { Text("移除目录") }
                                    }
                                }
                                HorizontalDivider()
                            }
                        }
                    }
                    confirm?.let { root ->
                        AlertDialog(
                            onDismissRequest = { confirm = null }, title = { Text("移除目录") },
                            text = { Text("将移除「${root.name}」的授权和索引，不会删除原文件或已保存的本地副本。") },
                            confirmButton = { TextButton(onClick = {
                                confirm = null
                                updateIndex("正在移除目录") { directory.removeRoot(root.uri) }
                            }) { Text("移除") } },
                            dismissButton = { TextButton(onClick = { confirm = null }) { Text("取消") } },
                        )
                    }
                }
                composable("settings") { Column(Modifier.padding(16.dp)) {
                    TextButton(onClick = { nav.popBackStack() }) { Text("返回书架") }
                    Text("设置", style = MaterialTheme.typography.headlineMedium)
                    var files by remember { mutableStateOf(false) }
                    TextButton(onClick = { files = true }) { Text("备份与恢复") }
                    if (files) FileTools(library, onDismiss = { files = false }, onRestored = { indexRevision++; scope.launch { refreshBooks() } })
                    Row(verticalAlignment = Alignment.CenterVertically) { Text("深色主题", Modifier.weight(1f)); Switch(dark, { value -> scope.launch { ctx.settings.edit { it[darkKey] = value } } }) }
                } }
                composable("read/{id}") { entry ->
                    val id = entry.arguments?.getString("id")
                    val book = active?.takeIf { it.id == id } ?: books.find { it.id == id }
                    if (book != null && (!book.encrypted || active?.id == id)) key(entry.id) { Reader(book, library, secret) { nav.popBackStack() } }
                    else if (book?.encrypted == true) LaunchedEffect(id) { nav.popBackStack(); open(null,id) }
                    else if (loaded) LaunchedEffect(id) { nav.popBackStack() }
                }
            }
        } }
        pendingPassword?.let { request ->
            var input by remember(request) { mutableStateOf("") }
            AlertDialog(onDismissRequest = { pendingPassword = null }, title = { Text(if (badPassword) "密码不正确，请重试" else "输入 PDF 打开密码") }, text = { OutlinedTextField(input,{input=it},singleLine=true, visualTransformation=androidx.compose.ui.text.input.PasswordVisualTransformation(),keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Password)) }, confirmButton = { TextButton(onClick={ val chars=input.toCharArray(); input=""; pendingPassword=null; open(request.first,request.second,chars) }) { Text("打开") } }, dismissButton={ TextButton(onClick={pendingPassword=null}) {Text("取消")} })
        }
        if (task != null) AlertDialog(onDismissRequest = {}, title = { Text(taskTitle) }, text = { LinearProgressIndicator() }, confirmButton = { TextButton(onClick = { task?.cancel() }) { Text("取消") } })
        error?.let { AlertDialog(onDismissRequest = { error = null }, title = { Text("操作未完成") }, text = { Text(it) }, confirmButton = { TextButton(onClick = { error = null }) { Text("知道了") } }) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Shelf(
    books: List<Book>,
    indexed: List<IndexedPdf>,
    favoriteIds: Set<String>,
    pick: () -> Unit,
    settings: () -> Unit,
    manageRoots: () -> Unit,
    open: (Book) -> Unit,
    openIndexed: (IndexedPdf) -> Unit,
    remove: (Book) -> Unit,
    favorite: (String, Boolean) -> Unit,
    hide: (String, Boolean) -> Unit,
) {
    data class RowItem(val book: Book? = null, val pdf: IndexedPdf? = null) {
        val id = book?.id ?: requireNotNull(pdf).id
        val name = book?.name ?: requireNotNull(pdf).name
        val source = pdf?.let { if (it.folder.isEmpty()) it.rootName else "${it.rootName}/${it.folder}" }
        // 本地副本与索引来源的身份不同；重叠授权目录也各有独立的列表键。
        val key = if (pdf == null) "local:$id" else "indexed:${pdf.rootUri.toString().length}:${pdf.rootUri}:$id"
    }

    var confirm by remember { mutableStateOf<Book?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    var sort by rememberSaveable { mutableIntStateOf(0) }
    var favoritesOnly by rememberSaveable { mutableStateOf(false) }
    var showHidden by rememberSaveable { mutableStateOf(false) }
    var sortMenu by remember { mutableStateOf(false) }
    val sortLabels = listOf("按最近打开排列", "按名称排列", "按修改时间排列")
    val visible = remember(books, indexed, favoriteIds, showHidden, favoritesOnly) {
        (books.map { RowItem(book = it) } + indexed.map { RowItem(pdf = it) }).filter { row ->
            (showHidden || row.pdf?.hidden != true) && (!favoritesOnly || row.id in favoriteIds)
        }
    }
    val matches = remember(visible, query, sort) {
        val term = query.trim()
        val rows = visible.filter { it.name.contains(term, ignoreCase = true) || it.source?.contains(term, ignoreCase = true) == true }
        val collator = Collator.getInstance().apply { strength = Collator.SECONDARY }
        val byName = Comparator<RowItem> { a, b -> collator.compare(a.name, b.name) }
            .thenBy { it.source.orEmpty() }.thenBy { it.key }
        when (sort) {
            1 -> rows.sortedWith(byName)
            // 未知修改时间排在最后，不用阅读时间冒充文件修改时间。
            2 -> rows.sortedWith(compareByDescending<RowItem> { it.pdf?.modifiedAt }.then(byName))
            else -> rows // 本地副本保留最近打开的顺序，目录索引条目排在后面。
        }
    }
    val context = LocalContext.current
    val dateFormat = remember(context) { android.text.format.DateFormat.getDateFormat(context) }
    val colors = MaterialTheme.colorScheme
    LazyColumn(
        Modifier.widthIn(max = 720.dp).fillMaxSize().padding(horizontal = 24.dp),
        contentPadding = PaddingValues(top = 20.dp, bottom = 24.dp),
    ) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("文档", Modifier.weight(1f), style = MaterialTheme.typography.displaySmall)
                TextButton(onClick = manageRoots) { Text("目录管理") }
                TextButton(onClick = settings) { Text("设置") }
            }
            OutlinedTextField(
                value = query, onValueChange = { query = it }, singleLine = true,
                label = { Text("搜索文件名") }, modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                placeholder = { Text("文件名、目录或来源") },
                trailingIcon = if (query.isNotEmpty()) ({ TextButton(onClick = { query = "" }) { Text("清除") } }) else null,
            )
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (query.isBlank()) "全部 PDF · ${visible.size}" else "${matches.size} 份匹配文档",
                    Modifier.weight(1f), style = MaterialTheme.typography.labelLarge,
                )
                TextButton(onClick = pick) { Text("打开 PDF") }
            }
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Box {
                    TextButton(onClick = { sortMenu = true }) { Text(sortLabels[sort]) }
                    DropdownMenu(sortMenu, { sortMenu = false }) {
                        sortLabels.forEachIndexed { index, label ->
                            DropdownMenuItem(text = { Text(label) }, onClick = { sort = index; sortMenu = false })
                        }
                    }
                }
                FilterChip(selected = favoritesOnly, onClick = { favoritesOnly = !favoritesOnly }, label = { Text("仅收藏") })
                FilterChip(selected = showHidden, onClick = { showHidden = !showHidden }, label = { Text("显示隐藏") })
            }
            HorizontalDivider()
            if (matches.isEmpty()) Text(
                when {
                    query.isNotBlank() -> "没有找到匹配的文件，试试其他关键词。"
                    favoritesOnly -> "没有符合条件的收藏。"
                    indexed.any { it.hidden } && !showHidden -> "没有可见文档，可开启「显示隐藏」。"
                    else -> "打开本地 PDF 后，可在这里继续阅读。也可在「目录管理」添加目录。"
                },
                modifier = Modifier.padding(vertical = 24.dp), color = colors.onSurfaceVariant,
            )
        }
        items(matches, key = { it.key }) { row ->
            var menu by remember { mutableStateOf(false) }
            val book = row.book
            val pdf = row.pdf
            val isFavorite = row.id in favoriteIds
            Row(verticalAlignment = Alignment.CenterVertically) {
                Spacer(Modifier.height(30.dp).width(2.dp).background(if (book != null && books.firstOrNull()?.id == book.id) colors.primary else colors.outlineVariant))
                Column(Modifier.weight(1f).clickable {
                    if (book != null) open(book) else if (pdf != null) openIndexed(pdf)
                }.padding(horizontal = 12.dp, vertical = 15.dp)) {
                    Text(row.name, style = MaterialTheme.typography.titleMedium)
                    if (book != null) {
                        Text("第 ${book.page} / ${book.pages} 页", color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                    }
                    Text(
                        buildList {
                            add(row.source ?: "本地副本")
                            if (isFavorite) add("已收藏")
                            if (pdf?.hidden == true) add("已隐藏")
                            pdf?.modifiedAt?.let { add(dateFormat.format(Date(it))) }
                        }.joinToString(" · "),
                        color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall,
                    )
                }
                Box {
                    IconButton(onClick = { menu = true }, modifier = Modifier.semantics { contentDescription = "更多操作" }) { Text("⋮") }
                    DropdownMenu(menu, { menu = false }) {
                        DropdownMenuItem(text = { Text(if (isFavorite) "取消收藏" else "收藏") }, onClick = {
                            menu = false
                            favorite(row.id, !isFavorite)
                        })
                        if (pdf != null) {
                            DropdownMenuItem(text = { Text(if (pdf.hidden) "取消隐藏" else "隐藏") }, onClick = {
                                menu = false
                                hide(pdf.id, !pdf.hidden)
                            })
                        } else if (book != null) {
                            DropdownMenuItem(text = { Text("从书架移除") }, onClick = { menu = false; confirm = book })
                        }
                    }
                }
            }
            HorizontalDivider()
        }
    }
    confirm?.let { book -> AlertDialog(onDismissRequest = { confirm = null }, title = { Text("从书架移除") }, text = { Text("将移除《${book.name}》在阅构中保存的副本和阅读进度，不会删除来源文件。") }, confirmButton = { TextButton(onClick = { confirm = null; remove(book) }) { Text("移除") } }, dismissButton = { TextButton(onClick = { confirm = null }) { Text("取消") } }) }
}

@Composable
private fun Reader(book: Book, library: Library, password: CharArray?, back: () -> Unit) {
    var page by rememberSaveable { mutableIntStateOf(book.page) }
    var view by remember { mutableStateOf<PdfView?>(null) }
    var dialog by rememberSaveable { mutableStateOf(false) }
    var input by rememberSaveable { mutableStateOf("") }
    var invalid by rememberSaveable { mutableStateOf(false) }
    val ctx = LocalContext.current
    val marks = remember { cn.yuegou.storage.ReadingMarks(ctx) }
    val navigation = remember { cn.yuegou.engine.PdfPageNavigation() }
    val scope = rememberCoroutineScope()
    var returnPage by remember { mutableStateOf<Int?>(null) }
    var panel by remember { mutableStateOf(false) }
    var bookmarks by remember { mutableStateOf(emptyList<Int>()) }
    var notes by remember { mutableStateOf(emptyList<cn.yuegou.storage.PageNote>()) }
    var notePage by remember { mutableStateOf<Int?>(null) }
    var note by remember { mutableStateOf("") }
    var markError by remember { mutableStateOf<String?>(null) }
    suspend fun refreshMarks() { bookmarks = marks.bookmarks(book.id); notes = marks.notes(book.id) }
    fun saveMark(action: suspend () -> Unit) { scope.launch { try { action(); refreshMarks() } catch (e: CancellationException) { throw e } catch (e: Exception) { markError = "保存失败：${e.localizedMessage}" } } }
    LaunchedEffect(book.id) { refreshMarks() }
    fun jump(target: Int) {
        val pdf = view ?: return
        // PdfView also accepts a pending target while its background open is running.
        if (pdf.pageCount != 0 && pdf.pageCount != book.pages) return
        navigation.jump(page, target, book.pages)?.let { pdf.jump(it); returnPage = navigation.returnPage }
    }
    // 系统最近任务缩略图亦可能记录原页；加密会话禁止截图和任务预览。
    DisposableEffect(book.encrypted,ctx) {
        val window = (ctx as? android.app.Activity)?.window
        val flag = android.view.WindowManager.LayoutParams.FLAG_SECURE
        val added = book.encrypted && window != null && (window.attributes.flags and flag) == 0
        if (added) window?.addFlags(flag)
        onDispose { if (added) window?.clearFlags(flag) }
    }
    val file = remember(book.id) { library.file(book.id) }
    val fdOpener: (() -> android.os.ParcelFileDescriptor)? = remember(file,password) {
        if (book.encrypted) ({ library.openReader(file,password) }) else null
    }
    val highlightStore = remember { cn.yuegou.storage.HighlightStore(ctx) }
    var highlightVersion by remember { mutableIntStateOf(0) }
    var stored by remember { mutableStateOf(emptyList<PdfMark>()) }
    var preview by remember { mutableStateOf(emptyList<PdfMark>()) }
    LaunchedEffect(book.id,page,highlightVersion) {
        val p = page
        try { stored = highlightStore.page(book.id,p).map { PdfMark(p,PdfRegion(it.left,it.top,it.right,it.bottom)) } }
        catch (e: CancellationException) { throw e } catch (e: Exception) { stored = emptyList(); markError = "读取高亮失败：${e.localizedMessage}" }
    }
    val overlay = remember(stored,preview) { stored + preview }
    var spread by rememberSaveable { mutableStateOf(false) }
    var crop by remember { mutableStateOf(PdfRegion.FULL) }
    var menu by remember { mutableStateOf(false) }
    var tools by remember { mutableStateOf("") }
    var url by remember { mutableStateOf<String?>(null) }
    fun openWeb(target: String) {
        try {
            val uri = Uri.parse(target)
            require(uri.scheme?.lowercase() in setOf("http","https") && !uri.host.isNullOrBlank() && uri.userInfo == null)
            ctx.startActivity(Intent(Intent.ACTION_VIEW,uri).addCategory(Intent.CATEGORY_BROWSABLE))
        } catch (e: Exception) { markError = "无法打开此链接" }
    }
    var linkJob by remember { mutableStateOf<Job?>(null) }
    var cachedLinks by remember(file) { mutableStateOf<Pair<Int,List<ContentLink>>?>(null) }
    fun tap(p: Int,x: Float,y: Float) {
        linkJob?.cancel()
        linkJob = scope.launch {
            try {
                val links = cachedLinks?.takeIf { it.first == p }?.second ?: withContext(Dispatchers.IO) {
                    PdfBoxContent.open(ctx,file,password?.concatToString().orEmpty()).use { it.page(p).links }
                }.also { cachedLinks = p to it }
                when (val target = links.firstOrNull { it.rect.contains(x,y) }?.target) {
                    is ContentTarget.Page -> jump(target.page)
                    is ContentTarget.Web -> url = target.url
                    null -> Unit
                }
            } catch (e: CancellationException) { throw e } catch (e: Exception) { markError = "无法读取本页链接" }
        }
    }
    fun locate(selection: ContentSelection) {
        tools = ""; crop = PdfRegion.FULL; view?.setCrop(crop); view?.fitPage(); jump(selection.page)
        preview = selection.rects.map { PdfMark(selection.page,PdfRegion(it.left,it.top,it.right,it.bottom),0x6637B5FF) }
    }
    val changed: (Int) -> Unit = { p -> if (page != p) { linkJob?.cancel(); page = p }; library.progress(book.id,p) }
    // 页码属于书架进度，局部放大与平移只属于这一次阅读。
    // 工具栏占独立空间，不在 PDF 上叠加模糊或遮挡正文。
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = back) { Text("返回书架") }
            Text(book.name, Modifier.weight(1f).padding(end = 12.dp), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        HorizontalDivider()
        val viewport = Modifier.weight(1f).fillMaxWidth()
        if (spread) SpreadReader(file,page,(page + 1).coerceAtMost(book.pages),changed,viewport,crop,overlay,
            onPrimaryReady = { if (it != null) view = it }, onPrimaryTap = ::tap, fdOpener = fdOpener)
        else AndroidView(factory = { context -> PdfView(context).also { pdf ->
            view = pdf; pdf.setCrop(crop); pdf.open(file,page,fdOpener,changed)
        } }, modifier = viewport, onRelease = { it.dispose() }, update = {
            it.onPageTap = ::tap; it.setCrop(crop); it.setMarks(overlay)
        })
        HorizontalDivider()
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { input = ""; invalid = false; dialog = true }) { Text("$page / ${book.pages}") }
            TextButton(onClick = { panel = true }) { Text("页览") }
            TextButton(onClick = { view?.fit() }, enabled = view != null) { Text("适合宽度") }
            Box {
                TextButton(onClick = { menu = true }) { Text("工具") }
                DropdownMenu(expanded = menu,onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text("适合整页") }, onClick = { menu = false; view?.fitPage() })
                    DropdownMenuItem(text = { Text("手动裁边") }, onClick = { menu = false; tools = "crop" })
                    DropdownMenuItem(text = { Text(if (spread) "退出双区对照" else "双区对照") }, onClick = { menu = false; spread = !spread })
                    DropdownMenuItem(text = { Text("文档工具") }, onClick = { menu = false; tools = "content" })
                    DropdownMenuItem(text = { Text("文件工具") }, onClick = { menu = false; tools = "file" })
                }
            }
        }
        returnPage?.let { p -> TextButton(onClick = { navigation.takeReturnPage()?.let { view?.jump(it) }; returnPage = null }) { Text("返回第 $p 页") } }
    }
    when (tools) {
        "file" -> FileTools(library,book,onDismiss = { tools = "" })
        "crop" -> ReaderCropDialog(crop,onClose = { tools = "" },onApply = { crop = it; tools = "" })
        "content" -> ContentTools(file,page,close = { tools = "" },jump = { jump(it); tools = "" },
            onLocate = ::locate,onHighlight = { selection ->
                locate(selection)
                saveMark {
                    highlightStore.add(book.id,selection.page,selection.rects.map { android.graphics.RectF(it.left,it.top,it.right,it.bottom) })
                    preview = emptyList(); highlightVersion++
                }
            },onWeb = ::openWeb,password = remember(password) { password?.concatToString().orEmpty() })
    }
    url?.let { target -> AlertDialog(onDismissRequest = { url = null },title = { Text("打开外部网站？") },text = { Text(target) },
        confirmButton = { TextButton(onClick = { url = null; openWeb(target) }) { Text("打开") } },
        dismissButton = { TextButton(onClick = { url = null }) { Text("取消") } }) }
    if (panel) ReaderPages(book, library, page, bookmarks, notes,password,content = { panel = false; tools = "content" },close = { panel = false },jump = { jump(it); panel = false }, { val p = page; saveMark { marks.setBookmark(book.id, p, p !in bookmarks) } }, { p -> note = notes.find { it.page == p }?.text.orEmpty(); notePage = p; panel = false })
    notePage?.let { p -> AlertDialog(onDismissRequest = { notePage = null }, title = { Text("第 $p 页便签") }, text = { OutlinedTextField(note, { note = it }) }, confirmButton = { TextButton(onClick = { val value = note; saveMark { marks.setNote(book.id, p, value) }; notePage = null }) { Text("保存") } }, dismissButton = { TextButton(onClick = { notePage = null }) { Text("取消") } }) }
    markError?.let { AlertDialog(onDismissRequest = { markError = null }, text = { Text(it) }, confirmButton = { TextButton(onClick = { markError = null }) { Text("知道了") } }) }
    if (dialog) AlertDialog(onDismissRequest = { dialog = false }, title = { Text("跳到指定页") }, text = { Column { OutlinedTextField(input, { input = it; invalid = false }, singleLine = true, label = { Text("页码") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)); if (invalid) Text("请输入 1 至 ${book.pages} 的页码") } }, confirmButton = { TextButton(onClick = { val p = input.trim().toIntOrNull(); if (p != null && p in 1..book.pages) { jump(p); dialog = false } else invalid = true }) { Text("跳转") } }, dismissButton = { TextButton(onClick = { dialog = false }) { Text("取消") } })
}
