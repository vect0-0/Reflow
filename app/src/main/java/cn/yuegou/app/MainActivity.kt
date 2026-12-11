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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.map

private val Context.settings by preferencesDataStore("settings", produceMigrations = { listOf(AppearanceMigration(it)) })
internal typealias LeaveGuard = (() -> Unit) -> Unit

private val sortKey = androidx.datastore.preferences.core.stringPreferencesKey("shelfSort")

class MainActivity : ComponentActivity() {
    private val incoming = Channel<Uri>(Channel.CONFLATED)
    private fun receive(intent: Intent?) {
        // 不接受外部指定的私有文件路径，只消费系统交付的内容 URI。
        if (intent?.action == Intent.ACTION_VIEW) intent.data?.takeIf { it.scheme == "content" }?.let { incoming.trySend(it) }
    }
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); receive(intent) }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val clear = android.graphics.Color.TRANSPARENT
        enableEdgeToEdge(statusBarStyle = SystemBarStyle.light(clear, clear), navigationBarStyle = SystemBarStyle.light(clear, clear))
        if (savedInstanceState == null) receive(intent)
        val library = Library(applicationContext)
        setContent { Reflow(this, library, incoming) }
    }
}

@Composable
private fun Reflow(activity: ComponentActivity, library: Library, incoming: Channel<Uri>) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val nav = rememberNavController()
    val entry by nav.currentBackStackEntryAsState()
    val directory = remember(library) { DirectoryLibrary(ctx.applicationContext) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val appearance by remember(ctx) { ctx.settings.data.map { it.readAppearance() } }
        .collectAsState(emptyPreferences().readAppearance())
    val shelfSort by remember { ctx.settings.data.map { prefs -> ShelfSort.entries.find { it.name == prefs[sortKey] } ?: ShelfSort.RECENT } }.collectAsState(ShelfSort.RECENT)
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
            folderPaths = currentRoots.filter { it.authorized }.associate { it.uri.toString() to directory.folders(it.uri) }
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
        indexRevision++
        refreshBooks()
        nav.navigate("read/${book.id}") { popUpTo("shelf") }
    }
    fun removeBook(book: Book) = runTask {
        withContext(Dispatchers.IO) { library.remove(book.id) }
        indexRevision++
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
    // Key by back-stack entry: an outgoing reader may remain composed during a transition.
    val leaveGuards = remember { mutableMapOf<String, (() -> Unit) -> Unit>() }
    LaunchedEffect(incoming) { for (uri in incoming) {
        task?.join()
        val leave = nav.currentBackStackEntry?.id?.let(leaveGuards::get)
        if (leave != null) leave { open(uri, null) } else open(uri, null)
    } }
    AppearanceHost(activity, appearance,
        setTheme = { theme -> scope.launch { ctx.settings.edit { it[themeKey] = theme.name } } },
        setWarm = { warm -> scope.launch { ctx.settings.edit { it[warmKey] = warm } } },
    ) {
        Surface(Modifier.fillMaxSize()) { Box(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
            NavHost(nav, "shelf") {
                composable("shelf") {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                        Shelf(
                            books = books, indexed = indexed, favoriteIds = favoriteIds, roots = roots, library = library, folderPaths = folderPaths,
                            sort = shelfSort, changeSort = { v -> scope.launch { ctx.settings.edit { it[sortKey] = v.name } } },
                            refresh = { root -> updateIndex("正在扫描目录") { scanRoot(root.uri) } },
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
                } }
                composable("read/{id}") { entry ->
                    val id = entry.arguments?.getString("id")
                    val book = active?.takeIf { it.id == id } ?: books.find { it.id == id }
                    if (book != null && (!book.encrypted || active?.id == id)) key(entry.id) {
                        val register = remember(entry.id) { { guard: LeaveGuard? ->
                            if (guard == null) leaveGuards.remove(entry.id) else leaveGuards[entry.id] = guard
                            Unit
                        } }
                        Reader(book, library, secret, registerLeaveGuard = register) { nav.popBackStack() }
                    }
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
