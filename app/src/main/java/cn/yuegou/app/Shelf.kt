package cn.yuegou.app

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import cn.yuegou.storage.*
import kotlinx.coroutines.*
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.saveable.rememberSaveable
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
            if (recent.isNotEmpty()) {
                Row(Modifier.fillMaxWidth().padding(horizontal=12.dp)) {
                    recent.forEachIndexed { i, book ->
                        Box(Modifier.weight(1f),contentAlignment=Alignment.BottomCenter) {
                            Binding(book.name,book.format.name,book.id,Modifier.fillMaxWidth(.78f).widthIn(max=126.dp)
                                .aspectRatio(.71f).semantics { contentDescription = (if (i==0) "继续阅读：" else "打开：")+book.name }
                                .combinedClickable(onClick={open(book)},onLongClick={menu(book)},onLongClickLabel="资料操作"), i==0)
                        }
                    }
                    repeat(3-recent.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
    if (recent.isNotEmpty()) {
        Plank(style)
        Row(Modifier.fillMaxWidth().padding(horizontal=12.dp)) {
            recent.forEach { book ->
                Column(Modifier.weight(1f).heightIn(min=48.dp).clickable { menu(book) }.padding(8.dp),
                    horizontalAlignment=Alignment.CenterHorizontally) {
                    Text(book.position(),fontSize=12.sp,fontWeight=FontWeight.SemiBold)
                    if (!book.encrypted) LinearProgressIndicator({ (book.page.toFloat()/book.pages.coerceAtLeast(1)).coerceIn(0f,1f) },
                        Modifier.fillMaxWidth(.82f).padding(top=4.dp).height(3.dp))
                }
            }
            repeat(3-recent.size) { Spacer(Modifier.weight(1f)) }
        }
    }
}

@Composable private fun Destinations(tab: Int, wide: Boolean, select: (Int) -> Unit, add: () -> Unit) {
    val names = listOf("书架","分类","笔记")
    val icons = listOf(R.drawable.lc_library_big,R.drawable.lc_folders,R.drawable.lc_notebook_pen)
    val plus: @Composable () -> Unit = {
        FilledIconButton(add,Modifier.size(48.dp)) { Glyph(R.drawable.lc_plus,when(tab) {1 -> "添加分类或资料"; 2 -> "导出笔记"; else -> "添加资料" }) }
    }
    if (wide) NavigationRail {
        names.forEachIndexed { i,s -> NavigationRailItem(tab==i,{select(i)},{Glyph(icons[i])},label={Text(s)}) }
        plus()
    } else Row(Modifier.fillMaxWidth().padding(8.dp),verticalAlignment=Alignment.CenterVertically) {
        names.forEachIndexed { i,s ->
            Column(Modifier.weight(1f).heightIn(min=48.dp).semantics { selected=tab==i }.clickable {select(i)},
                horizontalAlignment=Alignment.CenterHorizontally) {
                Box(Modifier.background(if (tab==i) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent,
                    RoundedCornerShape(18.dp)).padding(horizontal=14.dp,vertical=4.dp)) { Glyph(icons[i]) }
                Text(s,fontSize=12.sp,fontWeight=FontWeight.SemiBold)
            }
        }
        plus()
    }
}

@OptIn(ExperimentalFoundationApi::class,ExperimentalMaterial3Api::class)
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
    val query by model.query.collectAsState()
    val term = query.trim()
    val tab = model.tab
    val topic = if (tab==1) model.topicId else if (tab==2) model.noteTopic else null
    val group = topics.find { it.id == topic }
    val overview = tab==1 && topic==null
    val notePage = tab==2 || (tab==1 && !overview && model.topicNotes)
    val searching = tab in model.searchOpen
    val recent = if (tab==0) books.filter { it.lastOpened>0 && it.format!=BookFormat.LINK }.take(3) else emptyList()
    val byId = remember(books) { books.associateBy { it.id } }
    val rows = remember(books,section,term,topic,tab,topics,sort,favoriteIds) {
        val matches = topics.filter { it.name.contains(term,true) }.map { it.id }.toSet()
        val scoped = if (tab == 0) books else books.filter { it.inTopic(topic) }
        orderDocuments(visibleBooks(scoped, recent, if (tab == 0) section else ShelfSection.RECENT,
            favoriteIds, term, matches, sort), sort)
    }
    val needNotes = notePage || term.isNotEmpty()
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
    val noteBook = model.noteBook
    val noteKind = model.noteKind
    val filter = remember(needNotes,topic,tab,term,section,noteBook,noteKind) { Any() }
    val request = remember(filter,notesEpoch,notes,books,favoriteIds,topics) { Any() }
    var result by remember(filter) { mutableStateOf<Pair<Any,List<PersonalNote>>?>(null) }
    LaunchedEffect(request) {
        if (!needNotes || notes == null) return@LaunchedEffect
        val rows = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            notes.values.asSequence().flatten().filter { n ->
                val b = byId[n.bookId] ?: return@filter false
                b.inTopic(topic) && !b.encrypted &&
                    (tab!=0 || (section!=ShelfSection.STARS || b.id in favoriteIds) && (section!=ShelfSection.ALL || b.topicIds.isEmpty())) &&
                    (tab!=2 || ((noteBook==null || noteBook==b.id) && (noteKind==0 || n.highlight==(noteKind==2)))) &&
                    (n.body.contains(term,true) || n.quote.contains(term,true) || b.name.contains(term,true) ||
                        topics.any { it.id in b.topicIds && it.name.contains(term,true) })
            }.sortedWith(compareByDescending<PersonalNote> { it.updated }.thenBy { it.id }).toList()
        }
        result = request to rows
    }
    val hits = result?.second.orEmpty()
    val ready = result?.first === request
    var panel by remember { mutableStateOf("") }
    var target by remember { mutableStateOf<Book?>(null) }
    var draft by remember { mutableStateOf<LibraryStyle?>(null) }
    val style = draft ?: decor
    var selected by remember { mutableStateOf(emptySet<String>()) }
    var chosen by remember { mutableStateOf(emptySet<String>()) }
    var name by remember { mutableStateOf("") }
    var undo by remember { mutableStateOf<Pair<Set<String>,String>?>(null) }
    val lists = listOf(rememberLazyListState(),rememberLazyListState(),rememberLazyListState(),rememberLazyListState())
    val results = listOf(rememberLazyListState(), rememberLazyListState(), rememberLazyListState())
    val list = if (term.isNotEmpty()) results[tab] else lists[if (tab==1 && !overview) 3 else tab]
    val scope = rememberCoroutineScope()
    fun updateSearch(value: String) {
        model.search(value)
        if (value.isNotBlank()) scope.launch { results[tab].scrollToItem(0) }
    }
    fun menu(row:Book) { target = row; panel="资料操作" }
    fun close() { panel="" }
    fun selectTopic(id:String?) { model.topicId=id; model.topicNotes=false; model.search("") }
    fun back() {
        when {
            selected.isNotEmpty() -> selected=emptySet()
            searching -> { model.search(""); model.searchOpen-=tab }
            tab==1 && !overview -> selectTopic(null)
            tab!=0 -> model.tab=0
            else -> model.back()
        }
    }
    BackHandler(selected.isNotEmpty() || searching || tab!=0 || section!=ShelfSection.RECENT) { back() }
    fun add() {
        name=""
        panel=when { overview -> "新建分类"; tab==2 -> "导出笔记"; tab==1 -> "添加到分类"; else -> "添加资料" }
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
    LibraryTheme(style) {
    Surface {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth>=720.dp
        val nav: @Composable () -> Unit = {
            Destinations(tab,wide,{ model.tab=it; selected=emptySet() },::add)
        }
        Row {
            if (wide) nav()
            Column(Modifier.weight(1f)) {
                LazyColumn(Modifier.weight(1f).fillMaxWidth(),state=list) {
                    item("front") {
                        Front(style,if (tab==0) null else scopeName,recent,
                            {
                                if (searching) { model.search(""); model.searchOpen-=tab }
                                else model.searchOpen+=tab
                            },{draft=decor},::activate,::menu,if (tab==1 && !overview) ::back else null)
                        if (searching) {
                            OutlinedTextField(query,::updateSearch,Modifier.fillMaxWidth().padding(10.dp),
                                label={Text("搜索 · "+scopeName)},singleLine=true,
                                trailingIcon={Action(R.drawable.lc_x,"清除搜索"){ model.search("") }})
                        }
                    }
                    if (overview) {
                        item {
                            TextButton({selectTopic(NONE)},Modifier.fillMaxWidth()) {
                                Glyph(R.drawable.lc_folder_open)
                                Text("未分类", Modifier.weight(1f).padding(8.dp))
                                Text("${books.count { it.topicIds.isEmpty() }} 份资料")
                                Glyph(R.drawable.lc_chevron_right)
                            }
                            HorizontalDivider()
                        }
                        val count=if (wide) 4 else 2
                        items(topics.filter { it.name.contains(term,true) }.chunked(count)) { batch ->
                            Row(Modifier.fillMaxWidth().padding(horizontal=16.dp).padding(top=24.dp)) {
                                batch.forEach { t ->
                                    Box(Modifier.weight(1f),contentAlignment=Alignment.Center) {
                                        Binding(t.name,"${books.count { t.id in it.topicIds }} 份资料",t.id,
                                            Modifier.fillMaxWidth(.82f).aspectRatio(.71f).clickable { selectTopic(t.id) })
                                    }
                                }
                                repeat(count-batch.size){Spacer(Modifier.weight(1f))}
                            }
                            Plank(style)
                        }
                        if (topics.isEmpty()) item { TextButton(::add,Modifier.fillMaxWidth()){ Text("新建分类") } }
                    } else {
                        item {
                            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),verticalAlignment=Alignment.CenterVertically) {
                                if (tab==0) {
                                    listOf(ShelfSection.RECENT to "全部",ShelfSection.ALL to "未分类",ShelfSection.STARS to "收藏").forEach { (s,label) ->
                                        TextButton({model.visit(s);model.search(term)},Modifier.semantics { this.selected=section==s }) {
                                            Text(label,fontWeight=if (section==s) FontWeight.Bold else FontWeight.Normal,
                                                color=if(section==s) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                    }
                                } else if (tab==1) {
                                    TextButton({model.topicNotes=false}) { Text("资料") }
                                    TextButton({model.topicNotes=true}) { Text("笔记") }
                                    if (group!=null) Action(R.drawable.lc_ellipsis_vertical,"管理分类"){target=null;panel="管理分类"}
                                } else if (tab==2) TextButton({panel="筛选笔记"}) {Text(group?.name ?: "所有笔记")}
                                if (notePage) TextButton({panel="导出笔记"}) { Text("导出笔记") }
                                else Action(R.drawable.lc_arrow_down_wide_narrow,"排序"){panel="排序"}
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
                                    Column(Modifier.weight(1f).padding(10.dp)) {
                                        Text(book.name,maxLines=2,overflow=TextOverflow.Ellipsis,fontWeight=FontWeight.SemiBold)
                                        val meta=when {
                                            book.format==BookFormat.LINK -> "仅链接 · "+Uri.parse(book.url).host
                                            else -> labels.ifEmpty { "未分类" }+" · "+book.position()
                                        }
                                        Text(meta+if (book.id in favoriteIds) " · 已收藏" else "",style=MaterialTheme.typography.bodySmall)
                                        if (alias != null && alias != book.name) Text(alias,
                                            style=MaterialTheme.typography.bodySmall,maxLines=2,overflow=TextOverflow.Ellipsis)
                                    }
                                    Action(R.drawable.lc_ellipsis_vertical,"更多操作："+book.name) { menu(book) }
                                }
                                HorizontalDivider(Modifier.padding(start=16.dp))
                            }
                            if (rows.isEmpty() && (term.isNotEmpty() || recent.isEmpty() || section!=ShelfSection.RECENT)) item {
                                TextButton(::add,Modifier.fillMaxWidth()) {Text(if(term.isEmpty()) "添加资料" else "没有匹配资料 · 添加资料")}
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
                                byId[n.bookId]?.let { NoteRow(n,it,library,reference) { mutate {} } }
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
    draft?.let { DecorSheet(it,{next->draft=next},{draft=null}) }
    val book=target?.let { chosenBook -> books.find { it.itemId==chosenBook.itemId } }
    val intake=Intake(topic=group?.id)
    when(panel) {
        "" -> Unit
        "下载" -> if (book != null) OfflineDialog(book,library,::close) { close();mutate {} }
        "格式转换" -> if (book != null) ConvertDialog(book,library.file(book),::close)
        "图片转 PDF" -> PhotosToPdf(::close)
        "导出笔记" -> if (ready) ExportNotes(hits,books,::close) else AlertDialog(
            onDismissRequest = ::close,
            text = { if (noteFailure) Text("笔记读取失败") else LinearProgressIndicator() },
            confirmButton = { if (noteFailure) TextButton({ noteFailure = false }) { Text("重试") } },
            dismissButton = { TextButton(::close) { Text("取消") } }
        )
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
                    "筛选笔记" -> {
                        option("所有笔记") {model.noteTopic=null;model.noteBook=null;model.noteKind=0;close()}
                        listOf("全部类型","个人笔记","仅高亮").forEachIndexed { i,s -> option(s) {model.noteKind=i;close()} }
                        topics.forEach { t-> option("分类 · "+t.name) {model.noteTopic=t.id;model.noteBook=null;close()} }
                        books.filter { !it.encrypted && it.format!=BookFormat.LINK }.forEach { b ->
                            option("资料 · "+b.name) {model.noteBook=b.id;model.noteTopic=null;close()}
                        }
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
