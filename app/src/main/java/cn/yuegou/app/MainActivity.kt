package cn.yuegou.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.SystemBarStyle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.preferencesDataStore
import androidx.navigation.compose.*
import cn.yuegou.storage.AuthorizedRoot
import cn.yuegou.storage.Book
import cn.yuegou.storage.DirectoryLibrary
import cn.yuegou.storage.IndexedPdf
import cn.yuegou.storage.Library
import kotlinx.coroutines.*
import androidx.activity.viewModels
import cn.yuegou.storage.*
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map

internal val Context.settings by preferencesDataStore("settings", produceMigrations = { listOf(AppearanceMigration(it)) })
internal typealias LeaveGuard = (() -> Unit) -> Unit
internal val LocalLeaveCancelled = staticCompositionLocalOf<() -> Unit> { {} }

private val sortKey = androidx.datastore.preferences.core.stringPreferencesKey("shelfSort")

class MainActivity : ComponentActivity() {
    private val incoming by viewModels<Inbox>()
    private fun receive(intent: Intent?) = incoming.receive(intent)
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); receive(intent) }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val clear = android.graphics.Color.TRANSPARENT
        enableEdgeToEdge(statusBarStyle = SystemBarStyle.light(clear, clear), navigationBarStyle = SystemBarStyle.light(clear, clear))
        if (savedInstanceState == null) receive(intent) else incoming.guarding = false
        val library = Library(applicationContext)
        setContent { Reflow(this, library, incoming) }
    }
}

@Composable
private fun Reflow(activity: ComponentActivity, library: Library, incoming: Inbox) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val nav = rememberNavController()
    val entry by nav.currentBackStackEntryAsState()
    val directory = remember(library) { DirectoryLibrary(ctx.applicationContext) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val appearance by remember(ctx) { ctx.settings.data.map { it.readAppearance() } }
        .collectAsState(emptyPreferences().readAppearance())
    val shelfSort by remember { ctx.settings.data.map { prefs -> ShelfSort.entries.find { it.name == prefs[sortKey] } ?: ShelfSort.RECENT } }.collectAsState(ShelfSort.RECENT)
    var topics by remember { mutableStateOf<List<Topic>>(emptyList()) }
    var notes by remember { mutableStateOf<List<PersonalNote>>(emptyList()) }
    val decor by remember { ctx.settings.data.map { it.libraryStyle() } }.collectAsState(LibraryStyle())
    var books by remember { mutableStateOf<List<Book>>(emptyList()) }
    var roots by remember { mutableStateOf<List<AuthorizedRoot>>(emptyList()) }
    var folderPaths by remember { mutableStateOf<Map<String,List<String>>>(emptyMap()) }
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
        val snapshot = withContext(Dispatchers.IO) { Triple(library.list(),library.topics(),library.notes()) }
        books = snapshot.first
        topics = snapshot.second
        notes = snapshot.third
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
            folderPaths = currentRoots.filter { it.authorized }.associate { it.uri.toString() to directory.folders(it.uri) }
            roots = currentRoots
            indexed = currentIndex
            favoriteIds = currentFavorites
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = e.localizedMessage ?: "无法读取目录索引" }
    }
    var cancellable by remember { mutableStateOf(true) }
    fun runTask(title: String = "正在处理文档", allowCancel: Boolean = true, operation: suspend () -> Unit) {
        if (task != null) return
        cancellable = allowCancel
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
        val book = try { withContext(Dispatchers.IO) { if (uri != null) library.collect(uri,password) else library.reopen(requireNotNull(id),password) }.also { secret = password?.copyOf() } }
        catch (e: cn.yuegou.storage.PdfPasswordException) { badPassword = e.wrongPassword; pendingPassword = uri to id; return@runTask }
        finally { password?.fill('\u0000') }
        pendingPassword = null
        active = book
        indexRevision++
        refreshBooks()
        val mode = if (incoming.note != null) "lookup" else "normal"
        nav.navigate("read/${book.id}/$mode") { popUpTo("shelf") }
    }
    fun removeBook(book: Book) = runTask("正在移除资料", allowCancel = false) {
        val cleaned = withContext(NonCancellable + Dispatchers.IO) { library.remove(book.id) }
        if (!cleaned) error = "记录已移除，文件清理将在下次打开书架时重试"
        indexRevision++
        refreshBooks()
    }
    suspend fun scanRoot(uri: Uri) {
        val count = directory.scan(uri)
        Toast.makeText(ctx, "扫描完成，发现 $count 份资料", Toast.LENGTH_SHORT).show()
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) incoming.collecting = (incoming.target ?: Intake()).copy(uri = uri)
        incoming.target = null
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
    // Key by back-stack entry: an outgoing reader may remain composed during a transition.
    val leaveGuards = remember { mutableMapOf<String, (() -> Unit) -> Unit>() }
    val inboxBusy = incoming.target != null || incoming.collecting != null || incoming.saved != null || incoming.editing ||
        incoming.guarding || task != null || pendingPassword != null || error != null || !loaded
    LaunchedEffect(incoming.pending.size, inboxBusy, entry?.id) {
        if (inboxBusy || incoming.pending.isEmpty() || entry == null) return@LaunchedEffect
        val next = incoming.pending.first()
        if (next.invalid) {
            incoming.pending.removeAt(0)
            error = "无法接收此文件或网址，请检查文件授权或分享有效的 HTTP(S) 链接。"
            return@LaunchedEffect
        }
        val proceed: () -> Unit = {
            incoming.guarding = false
            incoming.pending.removeAt(0)
            incoming.note = null
            if (next.direct) open(next.uri, null) else {
                nav.popBackStack("shelf", false)
                incoming.collecting = next
            }
        }
        val guard = nav.currentBackStackEntry?.id?.let(leaveGuards::get)
        if (guard == null) proceed() else {
            incoming.guarding = true
            guard(proceed)
        }
    }
    fun mutate(operation: suspend () -> Unit) = runTask("正在更新书架", false) {
        withContext(Dispatchers.IO) { operation() }
        refreshBooks()
        indexRevision++
    }
    CompositionLocalProvider(LocalInbox provides incoming, LocalLeaveCancelled provides {
        if (incoming.guarding && incoming.pending.isNotEmpty()) incoming.pending.removeAt(0)
        incoming.guarding = false
    }) {
    AppearanceHost(activity, appearance,
        setTheme = { theme -> scope.launch { ctx.settings.edit { it[themeKey] = theme.name } } },
        setWarm = { warm -> scope.launch { ctx.settings.edit { it[warmKey] = warm } } },
    ) {
        LibraryTheme(decor) {
        Surface(Modifier.fillMaxSize()) { Box(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
            NavHost(nav, "shelf") {
                composable("shelf") {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                        Shelf(
                            books = books, indexed = indexed, favoriteIds = favoriteIds, roots = roots, library = library, folderPaths = folderPaths,
                            sort = shelfSort, changeSort = { v -> scope.launch { ctx.settings.edit { it[sortKey] = v.name } } },
                            refresh = { root -> updateIndex("正在扫描目录") { scanRoot(root.uri) } },
                            topics = topics, notes = notes, decor = decor, mutate = ::mutate,
                            reference = { incoming.note = it; open(null,it.bookId) },
                            pick = { target ->
                                incoming.target = target
                                picker.launch(arrayOf("application/pdf","text/plain","text/markdown","text/x-markdown","application/octet-stream"))
                            },
                            addLink = { incoming.collecting = it },
                            settings = { nav.navigate("settings") },
                            manageRoots = { nav.navigate("roots") },
                            open = { incoming.note = null; open(null, it.id) }, openIndexed = { incoming.note = null; open(it.uri, null) },
                            remove = ::removeBook,
                            favorite = { id, enabled -> updateIndex("正在更新收藏") { directory.setFavorite(id, enabled) } },
                            hide = { id, enabled -> updateIndex("正在更新显示状态") { directory.setHidden(id, enabled) } },
                        )
                    }
                }
                composable("roots") {
                    ShelfFolders(roots, back = { nav.popBackStack() }, add = { expectedRoot = null; treePicker.launch(null) },
                        refresh = { root -> updateIndex("正在扫描目录") { scanRoot(root.uri) } },
                        reauthorize = { root -> expectedRoot = root.uri.toString(); treePicker.launch(root.uri) },
                        remove = { root -> updateIndex("正在移除目录") { directory.removeRoot(root.uri) } })
                }
                composable("settings") { Column(Modifier.padding(16.dp)) {
                    TextButton(onClick = { nav.popBackStack() }) { Text("返回书架") }
                    Text("设置", style = MaterialTheme.typography.headlineMedium)
                    TextButton(onClick = { nav.navigate("roots") }) { Text("目录管理") }
                    AppearanceButton()
                    Text("阅构 2.0 · 数据仅保存在本机。卸载可能丢失资料、修改和笔记。导出的 Markdown 不包含整库备份。")
                } }
                composable("read/{id}/{mode}") { entry ->
                    val lookup = entry.arguments?.getString("mode") == "lookup"
                    val ref = remember(entry.id) { incoming.note.takeIf { lookup } }
                    if (lookup && ref == null) {
                        LaunchedEffect(Unit) { nav.popBackStack() }
                        return@composable
                    }
                    val id = entry.arguments?.getString("id")
                    val book = active?.takeIf { it.id == id } ?: books.find { it.id == id }
                    if (book != null && (!book.encrypted || active?.id == id)) key(entry.id) {
                        val register = remember(entry.id) { { guard: LeaveGuard? ->
                            if (guard == null) leaveGuards.remove(entry.id) else leaveGuards[entry.id] = guard
                            Unit
                        } }
                        if (book.format == BookFormat.PDF) Reader(book, library, secret, registerLeaveGuard = register, reference = ref) { nav.popBackStack() }
                        else TextReader(book, library, ref, register) { nav.popBackStack() }
                    }
                    else if (book?.encrypted == true) LaunchedEffect(id) { nav.popBackStack(); open(null,id) }
                    else if (loaded) LaunchedEffect(id) { nav.popBackStack() }
                }
            }
        } }
        incoming.collecting?.let { request ->
            key(request) { CollectDialog(request, library, topics, create = { name, ready ->
                val existing = topics.find { it.name == name }
                if (existing != null) ready(existing) else runTask("新建分类", false) {
                    val topic = withContext(Dispatchers.IO) { library.addTopic(name) }
                    refreshBooks()
                    ready(topic)
                }
            }, close = { incoming.collecting = null }, done = {
                incoming.collecting = null
                incoming.saved = it
                mutate {}
            }) }
        }
        incoming.saved?.let { book ->
            val where = topics.filter { it.id in book.topicIds }.joinToString("、") { it.name }.ifBlank { "未分类" }
            AlertDialog({ incoming.saved = null }, title = { Text("已存入书架") },
                text = { Text(book.name + " · " + where) },
                confirmButton = { TextButton({ incoming.saved = null }) { Text("完成") } },
                dismissButton = { if (book.format != BookFormat.LINK) TextButton({
                    incoming.saved = null; incoming.note = null; open(null, book.id)
                }) { Text("打开") } })
        }
        pendingPassword?.let { request ->
            var input by remember(request) { mutableStateOf("") }
            AlertDialog(onDismissRequest = { pendingPassword = null }, title = { Text(if (badPassword) "密码不正确，请重试" else "输入 PDF 打开密码") }, text = { OutlinedTextField(input,{input=it},singleLine=true, visualTransformation=androidx.compose.ui.text.input.PasswordVisualTransformation(),keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Password)) }, confirmButton = { TextButton(onClick={ val chars=input.toCharArray(); input=""; pendingPassword=null; open(request.first,request.second,chars) }) { Text("打开") } }, dismissButton={ TextButton(onClick={pendingPassword=null}) {Text("取消")} })
        }
        if (task != null) AlertDialog(onDismissRequest = {}, title = { Text(taskTitle) }, text = { LinearProgressIndicator() }, confirmButton = { if (cancellable) TextButton(onClick = { task?.cancel() }) { Text("取消") } })
        error?.let { AlertDialog(onDismissRequest = { error = null }, title = { Text("操作未完成") }, text = { Text(it) }, confirmButton = { TextButton(onClick = { error = null }) { Text("知道了") } }) }
        }
    }
    }
}

internal val LocalInbox = staticCompositionLocalOf<Inbox?> { null }
