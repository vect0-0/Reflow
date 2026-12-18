package cn.yuegou.app

import cn.yuegou.engine.ReaderPerf
import cn.yuegou.engine.ReaderMemory
import cn.yuegou.storage.ProtectedPdfSession

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.preferencesDataStore
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.navigation.compose.*
import kotlinx.coroutines.*
import androidx.activity.viewModels
import cn.yuegou.storage.*
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map

internal val Context.settings by preferencesDataStore("settings", produceMigrations = { listOf(AppearanceMigration(it)) })
internal typealias LeaveGuard = (() -> Unit) -> Unit
internal val LocalLeaveCancelled = staticCompositionLocalOf<() -> Unit> { {} }

private val sortKey = androidx.datastore.preferences.core.stringPreferencesKey("shelfSort")

internal fun Book.lookupNote(noteId: String, notes: List<PersonalNote>): PersonalNote? =
    notes.singleOrNull {
        it.id == noteId && it.bookId == id && it.revision == revision && it.page != null
    }

class MainActivity : ComponentActivity() {
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= 10) {
            ReaderMemory.trim()
            cn.yuegou.storage.TextIndex.trimStructures()
        }
    }

    private val incoming by viewModels<Inbox>()
    private fun receive(intent: Intent?) = incoming.receive(intent)
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); setIntent(intent); receive(intent) }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val clear = android.graphics.Color.TRANSPARENT
        enableEdgeToEdge(statusBarStyle = SystemBarStyle.light(clear, clear), navigationBarStyle = SystemBarStyle.light(clear, clear))
        // A retained ViewModel (rotation) already owns the launch intent; a new ViewModel means
        // the process was recreated and the intent must be accepted again (it may be a new share).
        if (savedInstanceState == null || !incoming.launchConsumed) incoming.receiveLaunch(intent)
        else incoming.guarding = false
        val library = Library(applicationContext, object : cn.yuegou.storage.OpenProbe {
            override fun start(stage: String) = ReaderPerf.start(stage)
            override fun end(stage: String, start: Long) = ReaderPerf.end(stage, start)
            override fun count(name: String) = ReaderPerf.count(name)
            override fun total(name: String, value: Long) = ReaderPerf.total(name, value)
        })
        setContent { Reflow(this, library, incoming) }
    }
}

@Composable
internal fun Reflow(activity: ComponentActivity, library: Library, incoming: Inbox) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val nav = rememberNavController()
    val entry by nav.currentBackStackEntryAsState()
    val appearance by remember(ctx) { ctx.settings.data.map { it.readAppearance() } }
        .collectAsState(emptyPreferences().readAppearance())
    val shelfSort by remember { ctx.settings.data.map { prefs -> ShelfSort.entries.find { it.name == prefs[sortKey] } ?: ShelfSort.RECENT } }.collectAsState(ShelfSort.RECENT)
    var topics by remember { mutableStateOf<List<Topic>>(emptyList()) }
    var notes by remember { mutableStateOf<Map<String,List<PersonalNote>>?>(null) }
    var notesEpoch by remember { mutableLongStateOf(0L) }
    val decor by remember { ctx.settings.data.map { it.libraryStyle() } }.collectAsState(LibraryStyle())
    var books by remember { mutableStateOf<List<Book>>(emptyList()) }
    var favoriteIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var readError by remember { mutableStateOf<String?>(null) }
    var retry by remember { mutableIntStateOf(0) }
    var loaded by remember { mutableStateOf(false) }
    var protectedSession by remember { mutableStateOf<ProtectedPdfSession?>(null) }
    val authorization = remember { java.util.concurrent.atomic.AtomicLong() }
    DisposableEffect(Unit) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_STOP && !activity.isChangingConfigurations) {
                authorization.incrementAndGet()
                protectedSession?.close()
            }
        }
        activity.lifecycle.addObserver(observer)
        onDispose {
            authorization.incrementAndGet()
            activity.lifecycle.removeObserver(observer)
            protectedSession?.close()
        }
    }
    fun clearSession() {
        protectedSession?.close()
        protectedSession = null
    }
    var prepared by remember { mutableStateOf<PreparedPdf?>(null) }
    var active by remember { mutableStateOf<Book?>(null) }
    val changedReaders = remember { linkedSetOf<String>() }
    var task by remember { mutableStateOf<Job?>(null) }
    var taskTitle by remember { mutableStateOf("正在处理文档") }
    var error by remember { mutableStateOf<String?>(null) }

    suspend fun refreshBooks() {
        val refreshNotes = notes != null
        val snapshot = withContext(Dispatchers.IO) { Triple(library.list(),library.topics(),library.favoriteIds()) }
        val updated = if (!refreshNotes) null else withContext(Dispatchers.IO) {
            library.notes().groupBy { it.bookId }
        }
        favoriteIds = snapshot.third
        books = snapshot.first
        topics = snapshot.second
        notesEpoch++
        notes = updated
        readError = null
        loaded = true
    }
    suspend fun refreshReader(id: String) {
        val cached = notes
        val (row, changed) = withContext(Dispatchers.IO) {
            library.find(id) to cached?.let { library.notes(id) }
        }
        val previous = books.indexOfFirst { it.id == id }
        if (row == null || previous < 0) return refreshBooks()
        val old = books[previous]
        if (row != old) {
            books = books.toMutableList().apply {
                removeAt(previous)
                if (row.opened == old.opened) add(previous, row)
                else add(indexOfFirst { it.opened < row.opened }.let { if (it < 0) size else it }, row)
            }
        }
        notesEpoch++
        if (cached == null || cached !== notes) notes = null
        else if (changed != cached[id].orEmpty()) notes = cached + (id to changed.orEmpty())
        ReaderPerf.mark("shelf_refreshed")
    }
    LaunchedEffect(entry?.destination?.route,retry) {
        if (entry == null) return@LaunchedEffect
        val shelf = entry?.destination?.route == "shelf"
        if (shelf) { active = null; prepared = null; clearSession() }
        if (!loaded || shelf) {
            try {
                val pending = changedReaders.toList()
                if (!loaded || pending.isEmpty()) refreshBooks()
                else pending.forEach { refreshReader(it) }
                if (shelf) changedReaders.removeAll(pending.toSet())
            }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                loaded = false
                readError = e.localizedMessage ?: "无法读取书架，原有资料已保留"
            }
        }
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
    var pendingPassword by remember { mutableStateOf<Pair<Uri?,String?>?>(null) }
    var pendingTool by remember { mutableStateOf("") }
    var badPassword by remember { mutableStateOf(false) }
    fun open(uri: Uri?, id: String?, password: CharArray? = null, note: PersonalNote? = null, tool: String = "") = runTask {
        ReaderPerf.mark("dispatch")
        val generation = authorization.get()
        val openJob = currentCoroutineContext().job
        val pendingSession = ProtectedPdfSession { generation == authorization.get() && openJob.isActive }
        try {
        val book = try { withContext(Dispatchers.IO) {
            if (uri != null) library.collect(uri, password, protectedSession = pendingSession)
            else runInterruptible { library.reopen(requireNotNull(id), password, protectedSession = pendingSession) }
        } }
        catch (e: cn.yuegou.storage.PdfPasswordException) { badPassword = e.wrongPassword; pendingTool = tool; pendingPassword = uri to id; return@runTask }
        if (book.encrypted) ReaderPerf.mark("unlock_done")
        pendingPassword = null
        // Reopening can repair text blocks and remap or invalidate the selected note.
        val reference = if (note != null && note.revision != book.revision) {
            refreshBooks()
            withContext(Dispatchers.IO) { book.lookupNote(note.id, library.notes(book.id)) } ?: run {
                error = "原文位置已失效，无法跳转"
                return@runTask
            }
        } else note
        prepared = if (book.format == BookFormat.PDF && !book.encrypted && !book.readOnlyOriginal && reference == null) {
            val start = System.nanoTime()
            withContext(Dispatchers.IO) {
                PreparedPdf(PdfWorkspace.open(ctx,book),library.pdfPosition(book))
            }.also { ReaderPerf.add("workspace", System.nanoTime() - start) }
        } else null
        if (book.encrypted && (generation != authorization.get() ||
                !activity.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED))) return@runTask
        active = book
        changedReaders.add(book.id)
        // Only an accepted open may change the lookup target; a second tap can be ignored by runTask.
        incoming.note = reference
        val mode = if (reference != null) "lookup" else tool.ifEmpty { "normal" }
        nav.navigate("read/${book.id}/$mode") { popUpTo("shelf") }
        clearSession()
        if (book.encrypted) {
            protectedSession = pendingSession
        }
        // Start the initial indexed read while the destination is composing. The
        // navigation entry owns the same model and closes it even on a quick back.
        if (book.format != BookFormat.PDF) {
            val destination = nav.currentBackStackEntry ?: return@runTask
            if (destination.arguments?.getString("id") == book.id) {
                ViewModelProvider.create(destination, viewModelFactory {
                    initializer { ReadingText(book, library, reference) }
                })[ReadingText::class].open(ctx.resources.configuration)
            }
        }
        } finally {
            password?.fill('\u0000')
            if (protectedSession !== pendingSession) pendingSession.close()
        }
    }
    fun removeBook(book: Book) = runTask("正在移除资料", allowCancel = false) {
        val cleaned = withContext(NonCancellable + Dispatchers.IO) { library.remove(book.id) }
        if (!cleaned) error = "记录已移除，文件清理将在下次打开书架时重试"
        refreshBooks()
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) incoming.collecting = (incoming.target ?: Intake()).copy(uri = uri)
        incoming.target = null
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
    }
    CompositionLocalProvider(LocalInbox provides incoming, LocalLeaveCancelled provides {
        if (incoming.guarding && incoming.pending.isNotEmpty()) incoming.pending.removeAt(0)
        incoming.guarding = false
    }) {
    AppearanceHost(activity, appearance,
        setTheme = { theme -> scope.launch { ctx.settings.edit { it[themeKey] = theme.name } } },
        setWarm = { warm -> scope.launch { ctx.settings.edit { it[warmKey] = warm } } },
    ) {
        Surface(Modifier.fillMaxSize()) { Box(Modifier.fillMaxSize()) {
            NavHost(nav, "shelf",
                enterTransition = { androidx.compose.animation.EnterTransition.None },
                exitTransition = { androidx.compose.animation.ExitTransition.None }
            ) {
                composable("shelf") {
                    Box(Modifier.fillMaxSize().safeDrawingPadding().imePadding(), contentAlignment = Alignment.TopCenter) {
                        if (!loaded) {
                            val problem = readError
                            if (problem == null) LinearProgressIndicator()
                            else Column(Modifier.padding(16.dp)) {
                                Text(problem)
                                TextButton({readError=null; retry++}) { Text("重试") }
                            }
                        } else Shelf(
                            books = books, favoriteIds = favoriteIds, library = library,
                            sort = shelfSort, changeSort = { v -> scope.launch { ctx.settings.edit { it[sortKey] = v.name } } },
                            topics = topics, notes = notes, notesEpoch = notesEpoch,
                            onNotes = { epoch, rows -> if (epoch == notesEpoch) notes = rows },
                            decor = decor, mutate = ::mutate,
                            reference = { open(null, it.bookId, note = it) },
                            pick = { target ->
                                incoming.target = target
                                picker.launch(arrayOf("application/pdf","text/plain","text/markdown","text/x-markdown","application/octet-stream"))
                            },
                            addLink = { incoming.collecting = it },
                            open = { open(null, it.id) },
                            openTool = { book, tool -> open(null, book.id, tool = tool) },
                            creatingTopic = task != null,
                            createTopic = { text, done ->
                                runTask("正在新建分类", false) {
                                    val topic = withContext(Dispatchers.IO) { library.addTopic(text) }
                                    refreshBooks()
                                    done(topic)
                                }
                            },
                            remove = ::removeBook,
                            favorite = { id, enabled -> mutate { library.setFavorite(id, enabled) } },
                        )
                    }
                }
                composable("read/{id}/{mode}") { entry ->
                    // 离场动画期间旧阅读器仍可重组，不能替下一页触发返回或解锁。
                    fun leave() {
                        if (nav.currentBackStackEntry?.id == entry.id) {
                            ReaderPerf.mark("navigate_back")
                            nav.popBackStack()
                        }
                    }
                    val mode = entry.arguments?.getString("mode")
                    val lookup = mode == "lookup"
                    val tool = mode?.takeIf { it in setOf("workshop", "tools", "file") }.orEmpty()
                    val ref = remember(entry.id) { incoming.note.takeIf { lookup } }
                    if (lookup && ref == null) {
                        LaunchedEffect(Unit) { leave() }
                        return@composable
                    }
                    val id = entry.arguments?.getString("id")
                    val book = active?.takeIf { it.id == id } ?: books.find { it.id == id }
                    if (book != null && (!book.encrypted || active?.id == id)) key(entry.id) {
                        ReaderPerf.mark("reader")
                        val register = remember(entry.id) { { guard: LeaveGuard? ->
                            if (guard == null) leaveGuards.remove(entry.id) else leaveGuards[entry.id] = guard
                            Unit
                        } }
                        if (book.format == BookFormat.PDF) Reader(book, library, null, registerLeaveGuard = register, reference = ref, prepared = prepared, protectedSession = protectedSession, initialTool = tool) { leave() }
                        else Box(Modifier.fillMaxSize().windowInsetsPadding(
                            WindowInsets.systemBars.union(WindowInsets.displayCutout)
                        )) { TextReader(book, library, ref, register) { leave() } }
                    }
                    else if (book?.encrypted == true) LaunchedEffect(id) { if (nav.currentBackStackEntry?.id == entry.id) { leave(); open(null,id,tool=tool) } }
                    else if (loaded) LaunchedEffect(id) { leave() }
                }
            }
        } }
        incoming.collecting?.let { request ->
            key(request) { CollectDialog(request, library, topics, create = { name, ready ->
                val existing = topics.find { it.name.equals(name, ignoreCase = true) }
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
                    incoming.saved = null; open(null, book.id)
                }) { Text("打开") } })
        }
        pendingPassword?.let { request ->
            var input by remember(request) { mutableStateOf("") }
            AlertDialog(onDismissRequest = { pendingPassword = null }, title = { Text(if (badPassword) "密码不正确，请重试" else "输入 PDF 打开密码") }, text = { OutlinedTextField(input,{input=it},singleLine=true, visualTransformation=androidx.compose.ui.text.input.PasswordVisualTransformation(),keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Password)) }, confirmButton = { TextButton(onClick={ val chars=input.toCharArray(); input=""; pendingPassword=null; open(request.first,request.second,chars,tool=pendingTool) }) { Text("打开") } }, dismissButton={ TextButton(onClick={pendingPassword=null}) {Text("取消")} })
        }
        // Fast local opens should not create a second window just before the first frame.
        var visibleTask by remember { mutableStateOf<Job?>(null) }
        LaunchedEffect(task) {
            val current = task
            visibleTask = null
            if (current != null) {
                delay(250)
                visibleTask = current
            }
        }
        if (task != null && visibleTask === task) AlertDialog(onDismissRequest = {}, title = { Text(taskTitle) }, text = { LinearProgressIndicator() }, confirmButton = { if (cancellable) TextButton(onClick = { task?.cancel() }) { Text("取消") } })
        error?.let { AlertDialog(onDismissRequest = { error = null }, title = { Text("操作未完成") }, text = { Text(it) }, confirmButton = { TextButton(onClick = { error = null }) { Text("知道了") } }) }
    }
    }
}

internal val LocalInbox = staticCompositionLocalOf<Inbox?> { null }
