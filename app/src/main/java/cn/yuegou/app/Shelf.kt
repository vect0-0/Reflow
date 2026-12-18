package cn.yuegou.app

import androidx.compose.foundation.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import cn.yuegou.storage.*
import kotlinx.coroutines.*
import androidx.activity.compose.BackHandler
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.style.*
import androidx.compose.foundation.shape.RoundedCornerShape
import android.content.Intent
import android.net.Uri
import android.widget.Toast

private const val NONE = "uncategorized"
private fun Book.inTopic(id: String?) = when (id) {
    null -> true
    NONE -> topicIds.isEmpty()
    else -> id in topicIds
}
private fun Book.position() = when {
    encrypted -> "受保护"
    format == BookFormat.LINK -> "仅链接"
    format == BookFormat.WEB -> if (missing.isEmpty()) "已离线 · 第 $page 段" else "缓存不完整 · ${missing.size} 项"
    lastOpened == 0L -> "未读"
    format == BookFormat.PDF -> "$page / $pages 页"
    else -> "第 $page 段"
}

@OptIn(ExperimentalFoundationApi::class)
@Composable private fun Front(style: LibraryStyle, title: String?, recent: List<Book>, onSearch: () -> Unit,
    decorate: () -> Unit, open: (Book) -> Unit, menu: (Book) -> Unit, back: (() -> Unit)?) {
    val skin = style.skin
    val home = title == null
    val banner = home
    Box(Modifier.fillMaxWidth()) {
        if (banner) Image(painterResource(skin.art), null, Modifier.matchParentSize(), contentScale=ContentScale.Crop)
        Column {
            Row(Modifier.fillMaxWidth().padding(12.dp),verticalAlignment=Alignment.CenterVertically) {
                back?.let { Action(R.drawable.lc_arrow_left, "返回", it) }
                Row(Modifier.weight(1f),verticalAlignment=Alignment.CenterVertically) {
                    Text(title ?: style.name,Modifier.weight(1f,fill=false).padding(start=6.dp),
                        fontFamily=if (home && skin != Skin.CITY) FontFamily.Serif else FontFamily.SansSerif,
                        fontSize=if (!home || style.name.length > 7) 21.sp else 28.sp, lineHeight=32.sp,
                        fontWeight=FontWeight.Bold,maxLines=2,overflow=TextOverflow.Ellipsis)
                    if (home) Text("藏\n书", Modifier.padding(start=6.dp)
                        .background(Color(0xffac3927), RoundedCornerShape(3.dp)).padding(3.dp),
                        fontSize=10.sp,lineHeight=11.sp,color=Color.White)
                }
                Row(Modifier.background(if (home) skin.paper.copy(alpha=.84f) else Color.Transparent,
                    RoundedCornerShape(24.dp))) {
                    Action(R.drawable.lc_search,"搜索",onSearch)
                    Action(R.drawable.lc_palette,"装扮文库",decorate)
                }
            }
            if (banner) Spacer(Modifier.height(if (recent.isEmpty()) 116.dp else 84.dp))
            if (recent.isNotEmpty() && LocalDensity.current.fontScale >= 1.5f) {
                Plank(style)
                Column(Modifier.background(skin.paper)) {
                    recent.forEachIndexed { i, book ->
                        Row(Modifier.fillMaxWidth().semantics {
                            contentDescription = (if (i == 0) "继续阅读：" else "打开：") + book.name
                        }.combinedClickable(onClick = { open(book) }, onLongClick = { menu(book) },
                            onLongClickLabel = "资料操作").padding(horizontal = 16.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Glyph(if (i == 0) R.drawable.lc_bookmark else R.drawable.lc_book_open)
                            Column(Modifier.padding(start = 12.dp)) {
                                Text(book.name, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Text(book.position(), style = MaterialTheme.typography.bodySmall, color = skin.accent)
                            }
                        }
                    }
                }
            } else if (recent.isNotEmpty()) BoxWithConstraints(Modifier.fillMaxWidth()) {
                val coverWidth = minOf((maxWidth - 24.dp) / 3 * .78f, 126.dp)
                val coverHeight = coverWidth / .71f
                Column(Modifier.matchParentSize()) {
                    Spacer(Modifier.height(coverHeight))
                    Plank(style)
                    Spacer(Modifier.fillMaxSize().background(skin.paper))
                }
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
                    recent.forEachIndexed { i, book ->
                        Column(Modifier.weight(1f)
                            .semantics { contentDescription = (if (i == 0) "继续阅读：" else "打开：") + book.name }
                            .combinedClickable(onClick = { open(book) }, onLongClick = { menu(book) },
                                onLongClickLabel = "资料操作"), horizontalAlignment = Alignment.CenterHorizontally) {
                            Binding(book.name, if (book.format == BookFormat.MARKDOWN) "MD" else book.format.name,
                                book.id, Modifier.size(coverWidth,coverHeight), i == 0)
                            Spacer(Modifier.height(PlankHeight))
                            Column(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(8.dp),
                                horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(book.position(), fontSize = 12.sp, lineHeight = 16.sp,
                                    fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
                                if (!book.encrypted) LinearProgressIndicator(
                                    { (book.page.toFloat() / book.pages.coerceAtLeast(1)).coerceIn(0f,1f) },
                                    Modifier.fillMaxWidth(.82f).padding(top = 4.dp).height(3.dp),
                                    color = if (i == 0) skin.accent else MaterialTheme.colorScheme.onSurfaceVariant,
                                    trackColor = skin.soft)
                            }
                        }
                    }
                    repeat(3-recent.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
}

@Composable private fun Destinations(tab: Int, wide: Boolean, select: (Int) -> Unit, add: () -> Unit) {
    val names = listOf("书架","分类","笔记")
    val icons = listOf(R.drawable.lc_library_big,R.drawable.lc_folders,R.drawable.lc_notebook_pen)
    val plus: @Composable () -> Unit = {
        if (tab != 2) FilledIconButton(add,Modifier.size(48.dp)) {
            Glyph(R.drawable.lc_plus, if (tab == 1) "添加分类或资料" else "添加资料")
        }
    }
    if (wide) NavigationRail {
        names.forEachIndexed { i,s -> NavigationRailItem(tab==i,{select(i)},{Glyph(icons[i])},label={Text(s)}) }
        plus()
    } else Row(Modifier.fillMaxWidth().padding(8.dp),verticalAlignment=Alignment.CenterVertically) {
        for (i in names.indices) {
            val s = names[i]
            Column(Modifier.weight(1f).heightIn(min=48.dp).selectable(
                selected = tab == i, role = Role.Tab, onClick = { select(i) }),
                horizontalAlignment=Alignment.CenterHorizontally) {
                Box(Modifier.background(if (tab==i) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent,
                    RoundedCornerShape(18.dp)).padding(horizontal=14.dp,vertical=4.dp)) { Glyph(icons[i]) }
                Text(s,fontSize=12.sp,fontWeight=FontWeight.SemiBold)
            }
        }
        if (tab != 2) plus() else Spacer(Modifier.size(48.dp))
    }
}

@OptIn(ExperimentalFoundationApi::class,ExperimentalMaterial3Api::class,ExperimentalLayoutApi::class)
@Composable internal fun Shelf(
    books: List<Book>, favoriteIds: Set<String>,
    library: Library, topics: List<Topic>, notes: Map<String,List<PersonalNote>>?,
    notesEpoch: Long, onNotes: (Long, Map<String,List<PersonalNote>>) -> Unit,
    decor: LibraryStyle, mutate: (suspend () -> Unit) -> Unit, reference: (PersonalNote) -> Unit,
    sort: ShelfSort, changeSort: (ShelfSort) -> Unit,
    pick: (Intake) -> Unit, addLink:(Intake)->Unit, open: (Book) -> Unit,
    remove: (Book) -> Unit, favorite: (String, Boolean) -> Unit,
    model: ShelfModel = viewModel(),
) {
    val context = LocalContext.current
    val section by model.section.collectAsState()
    val query by key(model.tab) { model.query.collectAsState() }
    val term = query.trim()
    val tab = model.tab
    val noteFilter = model.noteFilter
    val topic = if (tab==1) model.topicId else if (tab==2) noteFilter.topicId else null
    val group = topics.find { it.id == topic }
    val overview = tab==1 && topic==null
    val notePage = tab==2 || (tab==1 && !overview && model.topicNotes)
    val searching = tab in model.searchOpen
    val recent = remember(tab,books) {
        if (tab==0) books.asSequence().filter { it.lastOpened>0 && it.format!=BookFormat.LINK }.take(3).toList()
        else emptyList()
    }
    val byId = remember(books) { books.associateBy { it.id } }
    val rows = remember(books,section,term,topic,tab,topics,sort,favoriteIds,notePage) {
        if (overview || notePage) return@remember emptyList()
        val matches = topics.filter { it.name.contains(term,true) }.map { it.id }.toSet()
        val scoped = if (tab == 0) books else books.filter { it.inTopic(topic) }
        orderDocuments(visibleBooks(scoped, recent, if (tab == 0) section else ShelfSection.RECENT,
            favoriteIds, term, matches, sort), sort)
    }
    val needNotes = notePage || (!overview && term.isNotEmpty())
    var noteFailure by remember(notesEpoch) { mutableStateOf(false) }
    LaunchedEffect(needNotes, notesEpoch, noteFailure) {
        if (needNotes && notes == null && !noteFailure) {
            try {
                val grouped = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    library.notes().groupBy { it.bookId }
                }
                onNotes(notesEpoch, grouped)
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { noteFailure = true }
        }
    }
    val noteBookName = byId[noteFilter.bookId]?.name
    val filter = remember(needNotes,topic,tab,term,section,noteFilter) { Any() }
    val request = remember(filter,notesEpoch,notes,books,favoriteIds,topics) { Any() }
    var result by remember(filter) { mutableStateOf<Pair<Any,List<PersonalNote>>?>(null) }
    LaunchedEffect(request) {
        if (!needNotes || notes == null) return@LaunchedEffect
        val rows = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            notes.values.asSequence().flatten().filter { n ->
                val b = byId[n.bookId] ?: return@filter false
                (tab!=1 || b.inTopic(topic)) && !b.encrypted &&
                    (tab!=0 || (section!=ShelfSection.STARS || b.id in favoriteIds) && (section!=ShelfSection.ALL || b.topicIds.isEmpty())) &&
                    (tab!=2 || noteFilter.accepts(b,n)) &&
                    (n.body.contains(term,true) || n.quote.contains(term,true) || b.name.contains(term,true) ||
                        topics.any { it.id in b.topicIds && it.name.contains(term,true) })
            }.sortedWith(compareByDescending<PersonalNote> { it.updated }.thenBy { it.id }).toList()
        }
        result = request to rows
    }
    val hits = result?.second.orEmpty()
    val ready = result?.first === request
    val export = viewModel { ExportState() }
    var panel by remember { mutableStateOf("") }
    var target by remember { mutableStateOf<Book?>(null) }
    var draft by remember { mutableStateOf<LibraryStyle?>(null) }
    val style = draft ?: decor
    var selected by remember(tab,topic,notePage,section,term,rows) { mutableStateOf(emptySet<String>()) }
    var chosen by remember { mutableStateOf(emptySet<String>()) }
    var name by remember { mutableStateOf("") }
    var undo by remember { mutableStateOf<Pair<Set<String>,String>?>(null) }
    // Home, topics, all notes, a topic's books, a topic's notes. Search never moves the normal list.
    val lists = List(5) { rememberLazyListState() }
    val results = List(5) { rememberLazyListState() }
    val slot = if (tab != 1 || overview) tab else if (notePage) 4 else 3
    val list = if (term.isNotEmpty()) results[slot] else lists[slot]
    val focus = LocalFocusManager.current
    val inputFocus = remember { FocusRequester() }
    var requestFocus by remember(tab) { mutableStateOf(false) }
    // Do not let the interim loading row clamp an independently restored note list.
    var restore by remember(list, filter) {
        mutableStateOf(if (needNotes && !ready && list.firstVisibleItemIndex > 0)
            list.firstVisibleItemIndex to list.firstVisibleItemScrollOffset else null)
    }
    LaunchedEffect(list, filter, ready) {
        if (ready) restore?.let { (row, offset) ->
            list.scrollToItem(row, offset)
            restore = null
        }
    }
    fun updateSearch(value: String) {
        model.search(value)
        if (value.isNotBlank()) results[slot].requestScrollToItem(0)
    }
    fun clearSearch() {
        focus.clearFocus()
        model.search("")
    }
    fun changeNoteFilter(value: NoteFilter) {
        model.noteFilter = value
        list.requestScrollToItem(0)
    }
    fun menu(row:Book) { target = row; panel="资料操作" }
    fun close() { panel="" }
    fun selectTopic(id:String?) { model.topicId=id; model.topicNotes=false; model.search("") }
    fun back() {
        when {
            selected.isNotEmpty() -> selected=emptySet()
            searching -> { clearSearch(); model.searchOpen-=tab }
            tab==1 && !overview -> selectTopic(null)
            tab!=0 -> model.tab=0
            else -> model.back()
        }
    }
    BackHandler(selected.isNotEmpty() || searching || tab!=0 || section!=ShelfSection.RECENT) { back() }
    fun add() {
        name=""
        panel=when { overview -> "新建分类"; tab==1 -> "添加到分类"; else -> "添加资料" }
    }
    fun toggle(id:String) { selected=if (id in selected) selected-id else selected+id }
    fun activate(book:Book) {
        if (book.format==BookFormat.LINK) { target=book; panel="打开原链接" }
        else open(book)
    }
    val scopeName=when {
        overview -> "分类"
        tab==2 -> "笔记"
        tab==1 -> group?.name ?: "未分类"
        section==ShelfSection.STARS -> "收藏"
        section==ShelfSection.ALL -> "未分类"
        else -> "全部"
    }
    // Keep scroll and filter state above the destination-specific content.
    key(slot, topic) {
    LibraryTheme(style) {
    Surface {
    BoxWithConstraints(Modifier.fillMaxSize().imePadding()) {
        val wide = maxWidth>=720.dp
        val density = LocalDensity.current
        val nav: @Composable () -> Unit = {
            Destinations(tab,wide,{ destination ->
                selected=emptySet()
                model.tab=destination
            },::add)
        }
        Row {
            if (wide) nav()
            Column(Modifier.weight(1f)) {
                LazyColumn(Modifier.weight(1f).fillMaxWidth(),state=list) {
                    item("front") {
                        Front(style,if (tab==0) null else scopeName,recent,
                            {
                                if (searching) {
                                    clearSearch()
                                    model.searchOpen-=tab
                                } else {
                                    val front = list.layoutInfo.visibleItemsInfo.firstOrNull { it.key == "front" }
                                    requestFocus = front != null && with(density) {
                                        canFocusShelfSearch(list.layoutInfo.viewportSize.height.toDp().value.toInt(),
                                            front.size.toDp().value.toInt(), fontScale)
                                    }
                                    model.searchOpen+=tab
                                }
                            },{draft=decor},::activate,::menu,if (tab==1 && !overview) ::back else null)
                        if (searching) {
                            OutlinedTextField(query,::updateSearch,
                                Modifier.fillMaxWidth().padding(horizontal = 16.dp,vertical = 8.dp).focusRequester(inputFocus),
                                label={Text("搜索 · "+scopeName)},singleLine=true,
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                                keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
                                trailingIcon={Action(R.drawable.lc_x,"清除搜索",::clearSearch)})
                            LaunchedEffect(requestFocus) {
                                if (requestFocus) {
                                    inputFocus.requestFocus()
                                    requestFocus = false
                                }
                            }
                        }
                    }
                    if (overview) {
                        if ("未分类".contains(term)) item {
                            TextButton({selectTopic(NONE)},Modifier.fillMaxWidth()) {
                                Glyph(R.drawable.lc_folder_open)
                                Text("未分类", Modifier.weight(1f).padding(8.dp))
                                Text("${books.count { it.topicIds.isEmpty() }} 份资料")
                                Glyph(R.drawable.lc_chevron_right)
                            }
                            HorizontalDivider()
                        }
                        val count=if (wide) 4 else 2
                        val visibleTopics = topics.filter { it.name.contains(term,true) }
                        items(visibleTopics.chunked(count)) { batch ->
                            Row(Modifier.fillMaxWidth().padding(horizontal=16.dp).padding(top=24.dp)) {
                                batch.forEach { t ->
                                    Box(Modifier.weight(1f),contentAlignment=Alignment.Center) {
                                        Binding(t.name,"${books.count { t.id in it.topicIds }} 份资料",t.id,
                                            Modifier.fillMaxWidth(.82f).aspectRatio(.71f)
                                                .semantics { contentDescription = "打开分类：" + t.name }
                                                .clickable { selectTopic(t.id) })
                                    }
                                }
                                repeat(count-batch.size){Spacer(Modifier.weight(1f))}
                            }
                            Plank(style)
                        }
                        if (visibleTopics.isEmpty() && term.isNotEmpty() && !"未分类".contains(term)) item {
                            TextButton(::clearSearch,Modifier.fillMaxWidth()) { Text("清除搜索") }
                        } else if (topics.isEmpty() && term.isEmpty()) item {
                            TextButton(::add,Modifier.fillMaxWidth()){ Text("新建分类") }
                        }
                    } else {
                        item {
                            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp),verticalAlignment=Alignment.CenterVertically) {
                                Row(Modifier.weight(1f).horizontalScroll(rememberScrollState())) {
                                    when (tab) {
                                        0 -> ShelfSection.entries.forEach { s ->
                                            ShelfTab(s.label,section == s) { model.visit(s) }
                                        }
                                        1 -> {
                                            ShelfTab("资料",!notePage,"分类资料") { model.topicNotes=false }
                                            ShelfTab("笔记",notePage,"分类笔记") { model.topicNotes=true }
                                        }
                                        else -> {
                                            var filtering by remember { mutableStateOf(false) }
                                            TextButton({ filtering = true }) { Text("筛选笔记") }
                                            if (filtering) NoteFilterSheet(noteFilter, topics, books, { filtering = false }) {
                                                changeNoteFilter(it)
                                                filtering = false
                                            }
                                        }
                                    }
                                }
                                if (tab == 1 && group!=null) Action(R.drawable.lc_ellipsis_vertical,"管理分类"){target=null;panel="管理分类"}
                                if (notePage) TextButton({
                                    val range = if (tab == 2) noteFilter.range(group?.name,noteBookName,term)
                                        else NoteFilter(topicId = topic).range(scopeName,null,term)
                                    export.prepare(hits, books, range)
                                }, enabled = ready) { Text("导出笔记") }
                                else Action(R.drawable.lc_arrow_down_wide_narrow,"排序"){panel="排序"}
                            }
                            if (tab == 2 && noteFilter != NoteFilter()) {
                                FlowRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    noteFilter.source(group?.name, noteBookName)?.let { source ->
                                        RemovableFilter(source) { changeNoteFilter(NoteFilter(kind = noteFilter.kind)) }
                                    }
                                    if (noteFilter.kind != NoteKind.ALL) RemovableFilter(noteFilter.kind.label) {
                                        changeNoteFilter(noteFilter.copy(kind = NoteKind.ALL))
                                    }
                                }
                            }
                            HorizontalDivider()
                        }
                        if (!notePage) {
                            if (term.isNotEmpty()) item { Text("资料 · "+rows.size,Modifier.padding(12.dp)) }
                            items(rows,key={ "row:" + it.itemId }) { book ->
                                val type=book.format.name
                                val labels=topics.filter { it.id in book.topicIds }.joinToString("、"){it.name}
                                val alias=book.sources.find { term.isNotEmpty() && it.name.contains(term,true) }?.name
                                Row(Modifier.fillMaxWidth().combinedClickable(
                                    onLongClick={toggle(book.itemId)},onLongClickLabel="多选",
                                    onClick={
                                        when {
                                            selected.isNotEmpty() -> toggle(book.itemId)
                                            else -> activate(book)
                                        }
                                    }).padding(start=16.dp).heightIn(min=72.dp),verticalAlignment=Alignment.CenterVertically) {
                                    if (selected.isNotEmpty()) Checkbox(book.itemId in selected,{toggle(book.itemId)})
                                    else FormatTile(type)
                                    Column(Modifier.weight(1f).padding(horizontal=12.dp,vertical=10.dp)) {
                                        Text(book.name, fontSize = 16.sp, lineHeight = 22.sp, maxLines=2,
                                            overflow=TextOverflow.Ellipsis,fontWeight=FontWeight.Medium)
                                        val meta=when {
                                            book.format==BookFormat.LINK -> "仅链接 · "+Uri.parse(book.url).host
                                            book.format==BookFormat.WEB -> book.position()+" · "+labels.ifEmpty { "未分类" }
                                            else -> labels.ifEmpty { "未分类" }+" · "+book.position()
                                        }
                                        Text(meta+if (book.id in favoriteIds) " · 已收藏" else "",
                                            color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp, lineHeight = 19.sp)
                                        if (alias != null && alias != book.name) Text(alias,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            style=MaterialTheme.typography.bodySmall,maxLines=2,overflow=TextOverflow.Ellipsis)
                                    }
                                    Action(R.drawable.lc_ellipsis_vertical,"更多操作："+book.name) { menu(book) }
                                }
                                HorizontalDivider(Modifier.padding(start=16.dp))
                            }
                            if (rows.isEmpty() && term.isEmpty() && (recent.isEmpty() || section!=ShelfSection.RECENT)) item {
                                if (tab==0 && section!=ShelfSection.RECENT)
                                    TextButton({model.visit(ShelfSection.RECENT)}, Modifier.fillMaxWidth()) { Text("清除筛选") }
                                else TextButton(::add,Modifier.fillMaxWidth()) { Text("添加资料") }
                            }
                        }
                        if (notePage || term.isNotEmpty()) {
                            item {
                                when {
                                    noteFailure -> TextButton({ noteFailure = false }) { Text("笔记读取失败，重试") }
                                    !ready -> LinearProgressIndicator()
                                    else -> Text("笔记 · "+hits.size,Modifier.padding(12.dp))
                                }
                            }
                            items(hits,key={"note:"+it.id}) { n ->
                                byId[n.bookId]?.let { book ->
                                    NoteRow(n,book,library,reference) { mutate {} }
                                }
                            }
                            if (ready && hits.isEmpty() && rows.isEmpty()) item {
                                when {
                                    term.isNotEmpty() -> TextButton(::clearSearch,Modifier.fillMaxWidth()) { Text("清除搜索") }
                                    tab == 2 && noteFilter != NoteFilter() ->
                                        TextButton({ changeNoteFilter(NoteFilter()) },Modifier.fillMaxWidth()) { Text("清除筛选") }
                                }
                            }
                        }
                    }
                }
                if (selected.isNotEmpty()) Row(Modifier.horizontalScroll(rememberScrollState())) {
                    TextButton({selected=emptySet()}) { Text("取消 · "+selected.size) }
                    TextButton({chosen=emptySet();panel="加入分类"}) { Text("加入分类") }
                    if (group!=null) TextButton({
                        val ids=selected
                        mutate { library.addToTopics(ids,setOf(group.id),true) }
                        undo=ids to group.id
                        selected=emptySet()
                    }) {Text("移出本分类")}
                }
                undo?.let { (ids,id) -> TextButton({mutate {library.addToTopics(ids,setOf(id))};undo=null}) { Text("撤销移出") } }
                HorizontalDivider()
                if (!wide) nav()
            }
        }
    }
    }
    }
    draft?.let { DecorSheet(it,{next->draft=next},{draft=null}) }
    val book=target?.let { chosenBook -> books.find { it.itemId==chosenBook.itemId } }
    val intake=Intake(topic=group?.id)
    if (export.preparing || export.snapshot != null) ExportNotes(export)
    when(panel) {
        "" -> Unit
        "下载" -> if (book != null) OfflineDialog(book,library,::close) { close();mutate {} }
        "格式转换" -> if (book != null) ConvertDialog(book,library.file(book),::close)
        "图片转 PDF" -> PhotosToPdf(::close)
        else -> ModalBottomSheet(::close, sheetState=rememberModalBottomSheetState(skipPartiallyExpanded=true)) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal=20.dp).imePadding()) {
                Text(panel,style=MaterialTheme.typography.titleLarge)
                @Composable fun option(label:String, action:()->Unit) {
                    TextButton(action,Modifier.fillMaxWidth()) { Text(label,Modifier.fillMaxWidth()) }
                }
                when(panel) {
                    "添加资料" -> {
                        option("选取文件") {close();pick(intake)}
                        option("粘贴链接") {close();addLink(intake)}
                        option("图片转 PDF") {panel="图片转 PDF"}
                    }
                    "排序" -> {
                        ShelfSort.entries.forEach { s -> option(s.label+if (sort==s) " · 当前" else "") {changeSort(s);close()} }
                    }
                    "管理分类" -> {
                        if (tab==1 && group!=null && selected.isEmpty() && target==null) {
                            option("修改分类名称") {name=group.name;panel="分类改名"}
                            option("删除分类") {panel="删除分类"}
                        } else if (book!=null) {
                            TopicChecks(topics,chosen){chosen=it}
                            option("应用") {val ids=chosen;mutate {library.setTopics(book.itemId,ids)};close()}
                        }
                    }
                    "删除分类" -> if(group!=null) {
                        Text("只解除《"+group.name+"》的关联，保留资料、来源、进度及笔记。")
                        option("确认删除") {mutate {library.deleteTopic(group.id)};selectTopic(null);close()}
                    }
                    "新建分类","分类改名","改显示名" -> {
                        OutlinedTextField(name,{name=it},singleLine=true,label={Text("名称")})
                        Button({
                            val text=name.trim()
                            val existing=topics.find { it.name==text }
                            when(panel) {
                                "改显示名" -> if(book!=null) mutate {library.rename(book.itemId,text)}
                                "分类改名" -> if(group!=null) mutate {library.renameTopic(group.id,text)}
                                else -> if(existing!=null) selectTopic(existing.id) else mutate {library.addTopic(text)}
                            }
                            close()
                        },enabled=name.isNotBlank()) {Text("确认")}
                    }
                    "添加到分类" -> {
                        if (group!=null) option("从书架选择") {chosen=emptySet();panel="从书架选择"}
                        option("收集新资料") {panel="添加资料"}
                    }
                    "从书架选择" -> if (group!=null) {
                        books.filterNot { group.id in it.topicIds }.forEach { b ->
                            option((if (b.itemId in chosen) "已选 · " else "")+b.name) {
                                chosen=if(b.itemId in chosen) chosen-b.itemId else chosen+b.itemId
                            }
                        }
                        option("加入分类") {val ids=chosen;mutate {library.addToTopics(ids,setOf(group.id))};close()}
                    }
                    "加入分类" -> {
                        TopicChecks(topics,chosen){chosen=it}
                        option("确认加入") {
                            val ids=selected
                            val destinations=chosen
                            mutate {library.addToTopics(ids,destinations)}
                            selected=emptySet()
                            close()
                        }
                    }
                    "资料操作" -> if (book!=null) {
                        Text(book.name)
                        val star=book.id in favoriteIds
                        option(if(star) "取消收藏" else "收藏") {favorite(book.id,!star);close()}
                        option("改显示名") {name=book.name;panel="改显示名"}
                        option("管理分类") {chosen=book.topicIds;panel="管理分类"}
                        if (book.url!=null) option("打开原链接"){panel="打开原链接"}
                        if (book.format==BookFormat.LINK) {
                            option("关联本地文件"){close();pick(Intake(link=book))}
                            option("保存离线"){panel="下载"}
                        }
                        if (book.format==BookFormat.WEB) {
                            option("刷新离线内容"){panel="下载"}
                            book.missing.forEach { Text("缺失 · $it") }
                        }
                        if (!book.encrypted && book.format !in listOf(BookFormat.LINK,BookFormat.PDF))
                            option("格式转换"){panel="格式转换"}
                        option("从书架移除"){panel="从书架移除"}
                    }
                    "从书架移除" -> if(book!=null) {
                        Text("移除《"+book.name+"》的本地副本、已保存的修改、笔记、阅读进度、书签和批注？不能撤销。来源文件和已另存的输出不变。")
                        option("确认移除"){close();remove(book)}
                    }
                    "打开原链接" -> book?.url?.let { url ->
                        Text(url)
                        option("打开原链接") {
                            try {
                                require(sharedLinks(url).singleOrNull()==url)
                                context.startActivity(Intent(Intent.ACTION_VIEW,Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE))
                                close()
                            } catch (_:Exception) {Toast.makeText(context,"无法打开，可复制网址",Toast.LENGTH_SHORT).show()}
                        }
                        option("复制网址") {
                            context.getSystemService(android.content.ClipboardManager::class.java)
                                .setPrimaryClip(android.content.ClipData.newPlainText("网址",url));close()
                        }
                    }
                }
                option("取消",::close)
            }
        }
    }
    }
}

@Composable private fun ShelfTab(label: String, active: Boolean, description: String? = null, select: () -> Unit) {
    val color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
    Box(Modifier.widthIn(min = 60.dp).heightIn(min = 48.dp)
        .semantics {
            selected = active
            role = Role.Tab
            if (description != null) contentDescription = description
        }.clickable(onClick = select), contentAlignment = Alignment.Center) {
        Text(label, Modifier.padding(horizontal = 10.dp, vertical = 10.dp), color = color,
            fontWeight = if (active) FontWeight.Bold else FontWeight.Normal)
        if (active) Box(Modifier.align(Alignment.BottomCenter).size(24.dp, 3.dp)
            .background(color, RoundedCornerShape(2.dp)))
    }
}

@Composable private fun RemovableFilter(label: String, remove: () -> Unit) {
    InputChip(selected = true, onClick = remove, label = {
        Text(label, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }, trailingIcon = { Glyph(R.drawable.lc_x, "清除" + label) })
}

@Composable private fun FormatTile(type:String) {
    val color=when(type) {
        "PDF" -> Color(0xffb63b26)
        "MARKDOWN" -> Color(0xff305496)
        "TXT" -> Color(0xff79510c)
        else -> Color(0xff145f50)
    }
    Column(Modifier.widthIn(min=38.dp).background(androidx.compose.ui.graphics.lerp(Color.White,color,.15f),RoundedCornerShape(4.dp)).padding(horizontal=5.dp,vertical=5.dp),
        horizontalAlignment=Alignment.CenterHorizontally) {
        CompositionLocalProvider(LocalContentColor provides color) {
            Glyph(when(type) {
                "LINK" -> R.drawable.lc_link_2
                "MARKDOWN" -> R.drawable.lc_file_code
                "TXT" -> R.drawable.lc_scroll_text
                else -> R.drawable.lc_file_text
            })
            if(type!="LINK") Text(if(type=="MARKDOWN") "MD" else type,fontSize=10.sp,lineHeight=12.sp,maxLines=1)
        }
    }
}
