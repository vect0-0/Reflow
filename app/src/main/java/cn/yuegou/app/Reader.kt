package cn.yuegou.app

import android.app.Activity
import android.content.*
import android.graphics.RectF
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import cn.yuegou.engine.*
import cn.yuegou.storage.*
import kotlinx.coroutines.*

private data class Draft(val selection: ContentSelection, val id: String? = null, val body: String = "")

@Composable
internal fun Reader(book: Book, library: Library, password: CharArray?, registerLeaveGuard: (((() -> Unit) -> Unit)?) -> Unit = {}, back: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var workspace by remember(book.id) { mutableStateOf<PdfWorkspace?>(null) }
    var error by remember(book.id) { mutableStateOf<String?>(null) }
    LaunchedEffect(book.id) { try { workspace=PdfWorkspace.open(ctx,book) } catch(e:CancellationException){throw e} catch(e:Exception){error=e.localizedMessage ?: "打开工作版本失败"} }
    val work=workspace
    DisposableEffect(work) { onDispose { work?.close() } }
    if (work != null) WorkingReader(work, library, password, registerLeaveGuard, back)
    else if(error!=null) AlertDialog(onDismissRequest=back,text={Text(error.orEmpty())},confirmButton={TextButton(onClick=back){Text("返回书架")}})
    else CircularProgressIndicator()
}

@Composable
private fun WorkingReader(work: PdfWorkspace, library: Library, password: CharArray?, registerLeaveGuard: (LeaveGuard?) -> Unit, back: () -> Unit) {
    val book = work.source.copy(pages=work.pages)
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val ui = remember(book.id) { ReaderUi() }; val chrome by ui.flow.collectAsState()
    val file = work.file
    var paper by remember(file) { mutableStateOf<java.io.File?>(null) }
    val session = remember(file,password) { PdfContentSession(ctx,file,password?.concatToString().orEmpty()) }
    DisposableEffect(session) { onDispose { session.close() } }
    val marks = remember(ctx) { ReadingMarks(ctx) }
    var delivery by remember { mutableStateOf<java.io.File?>(null) }
    var workshopLeave by remember { mutableStateOf<LeaveGuard?>(null) }
    var workshopInput by remember { mutableStateOf<java.io.File?>(null) }
    var afterLeave by remember { mutableStateOf<(() -> Unit)?>(null) }
    var leaveWhileSaving by remember { mutableStateOf<(() -> Unit)?>(null) }
    var confirmCancelInput by remember { mutableStateOf(false) }
    var input by remember { mutableStateOf("") }
    var threadId by remember(book.id) { mutableStateOf<String?>(null) }
    var threadCandidates by remember { mutableStateOf<List<String>?>(null) }
    var replyText by remember(threadId) { mutableStateOf("") }
    var editMessage by remember { mutableStateOf<NativeMark?>(null) }
    var editValue by remember { mutableStateOf("") }
    val history = remember { PdfPageNavigation() }
    var page by rememberSaveable { mutableIntStateOf(book.page) }; var returnPage by remember { mutableStateOf<Int?>(null) }
    var pdf by remember { mutableStateOf<PdfView?>(null) }; var crop by remember { mutableStateOf(PdfRegion.FULL) }
    var bookmarks by remember { mutableStateOf(emptyList<Int>()) }; var revision by remember { mutableIntStateOf(0) }
    var status by remember { mutableStateOf<String?>(null) }; var tool by remember { mutableStateOf("") }; var menu by remember { mutableStateOf(false) }
    var url by remember { mutableStateOf<String?>(null) }; var permissions by remember { mutableStateOf<ContentPermissions?>(null) }
    var parsed by remember { mutableStateOf<ContentPage?>(null) }; var selected by remember { mutableStateOf<ContentSelection?>(null) }
    var preview by remember { mutableStateOf<ContentSelection?>(null) }; var draft by remember { mutableStateOf<Draft?>(null) }; var saving by remember { mutableStateOf(false) }
    var editorViewport by remember { mutableStateOf<ReaderViewport?>(null) }; var viewportSize by remember { mutableStateOf(IntSize.Zero) }
    var bounds by remember { mutableStateOf<RectF?>(null) }; var interaction by remember { mutableStateOf<Job?>(null) }
    var activeMark by remember { mutableStateOf<NativeMark?>(null) }
    var palette by remember { mutableStateOf(false) }
    val prefs = remember { ctx.getSharedPreferences("reader_ink", Context.MODE_PRIVATE) }
    var authorName by remember { mutableStateOf(prefs.getString("author", "").orEmpty()) }
    fun byline(): String? = authorName.trim().takeIf { it.isNotEmpty() }.also { prefs.edit().putString("author",it).apply() }
    var recent by remember { mutableIntStateOf(prefs.getInt("recent",InkColors.common.first().second)) }
    val snack = remember { SnackbarHostState() }
    var loading by remember { mutableStateOf(false) }
    val annotations = if (!book.encrypted || permissions?.extract == true) work.visible() else emptyList()
    var searchHits by remember(file) { mutableStateOf(emptyList<ContentSelection>()) }
    var searchIndex by remember(file) { mutableIntStateOf(-1) }
    val dirty = work.dirty
    val inputDirty = draft?.let { input != it.body } == true || replyText.isNotBlank() || editMessage?.let { editValue != it.body.orEmpty() } == true
    val appearance = LocalReadAppearance.current
    var discussionOrigin by remember(file) { mutableStateOf<Pair<PdfRegion, ReaderViewport>?>(null) }
    var located by remember(file) { mutableStateOf<NativeMark?>(null) }
    var pendingLocate by remember(file) { mutableStateOf<NativeMark?>(null) }
    fun rememberOrigin() {
        if (located == null || discussionOrigin == null) discussionOrigin = pdf?.captureViewport()?.let { crop to it }
    }
    fun openThread(id: String) {
        rememberOrigin(); threadId=id; tool="thread"
    }
    fun closeThread() {
        if (replyText.isNotBlank()) { confirmCancelInput=true; return }
        threadId=null; tool=""
        if (located==null) discussionOrigin=null
    }
    fun locateMark(mark: NativeMark) {
        if (replyText.isNotBlank()) { status="请先发送回复，或关闭面板放弃输入后再定位"; return }
        if (threadId==null || discussionOrigin==null) rememberOrigin(); located=mark; pendingLocate=mark; threadId=null; threadCandidates=null; tool=""
    }
    fun returnToReading() {
        val origin=discussionOrigin ?: return
        crop=origin.first; pdf?.setCrop(crop); pdf?.restoreViewport(origin.second)
        located=null; pendingLocate=null; discussionOrigin=null
    }
    // Run after the sidebar is removed so reveal uses the full reading area's dimensions.
    LaunchedEffect(pendingLocate,pdf) {
        val mark=pendingLocate ?: return@LaunchedEffect
        val view=pdf ?: return@LaunchedEffect
        withFrameNanos { }
        val lines=mark.rects.takeUnless { mark.kind=="note" }.orEmpty()
        if (lines.any { it.left<crop.left || it.right>crop.right || it.top<crop.top || it.bottom>crop.bottom }) {
            crop=PdfRegion.FULL; view.setCrop(crop)
        }
        view.reveal(mark.page,lines.firstOrNull()); pendingLocate=null
    }
    var ambiguous by remember { mutableStateOf(false) }
    var dragging by remember { mutableStateOf(false) }
    fun clear() { ambiguous=false; dragging=false; loading = false; activeMark = null; palette = false; editorViewport?.let { pdf?.restoreViewport(it) }; editorViewport = null; interaction?.cancel(); selected = null; draft = null; bounds = null; pdf?.setSelection(null,null) }
    fun edit(d: Draft) { ui.close(); editorViewport = pdf?.captureViewport(); input = d.body; draft = d }
    // While the IME animates the available reader height changes. Keep the start of the
    // selected passage inside the remaining paper area, without changing the user's zoom.
    LaunchedEffect(draft, viewportSize) {
        val v = pdf ?: return@LaunchedEffect; val selection = draft?.selection ?: return@LaunchedEffect
        withFrameNanos { }
        val r = selection.rects.firstOrNull() ?: return@LaunchedEffect
        val x = (r.left + r.right) / 2f; val y = (r.top + r.bottom) / 2f
        val pt = v.pageToScreen(selection.page,x,y) ?: return@LaunchedEffect
        if (v.height > 0 && pt.y !in (v.height * .12f)..(v.height * .85f)) {
            val top = v.pageToScreen(selection.page,x,0f) ?: return@LaunchedEffect
            val end = v.pageToScreen(selection.page,x,1f) ?: return@LaunchedEffect
            val anchor = v.captureViewport() ?: return@LaunchedEffect
            if (end.y > top.y) v.restoreViewport(anchor.copy(page=selection.page,y=(y - v.height * .4f/(end.y-top.y)).coerceIn(crop.top,crop.bottom)))
        }
    }
    fun jump(to: Int) { if(draft!=null || saving) return; clear(); preview = null; history.jump(page,to,book.pages)?.let { pdf?.jump(it); returnPage = history.returnPage } }
    fun locateSearch(index: Int) {
        val hit=searchHits.getOrNull(index) ?: return
        crop=PdfRegion.FULL; pdf?.setCrop(crop); pdf?.fitPage(); jump(hit.page); preview=hit; searchIndex=index
    }
    LaunchedEffect(book.id,revision) { try { bookmarks = marks.bookmarks(book.id) } catch(e: CancellationException){throw e} catch(_:Exception){ status = "无法读取书签" } }
    LaunchedEffect(session) {
        parsed=null; preview=null; selected=null; work.loaded(emptyList())
        try {
            val policy=session.permissions(); permissions=policy
            val tmp = work.newPaper()
            val (readMarks,displayFile) = withContext(Dispatchers.IO) {
                val job = currentCoroutineContext()
                PdfAnnotations.reviewPaper(ctx,file,password?.concatToString().orEmpty(),tmp) { job.ensureActive() }
            }
            work.loaded(readMarks); paper=displayFile
        } catch(e:CancellationException){throw e} catch(e:Exception){paper=file;status="无法读取批注：${e.localizedMessage}"}
    }
    val overlay = annotations.filter { it.kind=="highlight" || it.kind=="discussion" }.flatMap { a -> a.rects.mapNotNull { r ->
        if(r.right<=r.left || r.bottom<=r.top) null else PdfMark(a.page,PdfRegion(r.left,r.top,r.right,r.bottom),if(a.kind=="discussion") 0xff405a86.toInt() else InkColors.overlay(a.color,false), underline=a.kind=="discussion")
    } } + preview?.let { s -> s.rects.map { PdfMark(s.page,PdfRegion(it.left,it.top,it.right,it.bottom),0x6637B5FF) } }.orEmpty()
    val focusId = if (tool=="thread") threadId else located?.id
    val focusMark = annotations.find { it.id==focusId }
    val focusBands = focusMark?.takeUnless { it.kind=="note" }?.let { m -> m.rects.mapNotNull { r ->
        if (r.right>r.left && r.bottom>r.top) PdfMark(m.page,PdfRegion(r.left,r.top,r.right,r.bottom),0x6637B5FF) else null
    } }.orEmpty()
    fun resolve(content: ContentPage, s: ContentSelection?, snap: Boolean, tapped: NativeMark? = null) {
        val hits = if(s==null) emptyList() else annotations.filter { m -> m.kind=="highlight" && m.page==s.page && m.rects.any { r -> s.rects.any { g -> r.contains((g.left+g.right)/2,(g.top+g.bottom)/2) } } }
        val mark = tapped ?: hits.singleOrNull()
        val whole = mark?.anchor(content)
        activeMark = mark?.takeIf { whole!=null && permissions?.annotate==true && work.editable(it) }
        ambiguous = hits.size>1
        selected=if(snap && whole!=null) whole else s
        pdf?.setSelection(content,selected);bounds=pdf?.selectionBounds()
    }
    fun interact(p:Int,x:Float,y:Float,long:Boolean) {
        if (saving || draft != null || palette || afterLeave != null || tool.isNotEmpty()) return
        // Undo belongs to the just-created highlight, not a later edited annotation.
        snack.currentSnackbarData?.dismiss()
        if (!long && selected != null) { clear(); return }
        clear(); preview = null
        loading = long && parsed?.page != p
        interaction = scope.launch { try {
            val perm = permissions ?: session.permissions().also { permissions = it }
            val content = parsed?.takeIf { it.page == p } ?: session.page(p).also { parsed = it }
            if(long) {
                loading = false
                val selection = if (perm.extract) pdf?.selectAtTouch(content,x,y) else null
                resolve(content,selection,true)
                if(selection == null) Toast.makeText(ctx,when { !perm.extract -> "文档不允许提取文字"; content.text.isBlank() -> "本页没有文字层，仍可阅读原页"; else -> "请长按文字" },Toast.LENGTH_SHORT).show()
                else ui.motion()
            } else {
                val under = (if(perm.extract) work.visible() else emptyList()).filter { m -> m.page==p && m.kind!="reply" && m.rects.any { it.contains(x,y) } }
                val hits = under.filter { it.kind=="highlight" }.ifEmpty { under }
                val mark=hits.singleOrNull()
                val link = content.links.firstOrNull { it.rect.contains(x,y) }?.target
                when {
                    hits.size>1 -> {threadCandidates=hits.map { it.id };tool="marks"}
                    mark?.isThread()==true -> { openThread(mark.id) }
                    mark!=null && mark.anchor(content)!=null && perm.annotate && work.editable(mark) -> {resolve(content,mark.anchor(content),true,mark);ui.motion()}
                    mark!=null -> status=mark.body ?: if(mark.kind=="ink") "手绘笔迹" else "高亮"
                    link is ContentTarget.Page -> jump(link.page)
                    link is ContentTarget.Web -> url = link.url
                    else -> ui.tap()
                }
            }
        } catch(e:CancellationException){throw e} catch(_:Exception){ loading = false; if(long) status="无法读取本页文字" else ui.tap() } }
    }
    fun stage(s: ContentSelection, body: String?, mark: NativeMark? = null, color: Int? = null) {
        if (saving || permissions?.annotate != true || permissions?.extract != true) return
        val created=when {
            body!=null -> work.discuss(s,body,byline())
            mark!=null -> { work.update(mark,mark.copy(color=color ?: recent)); null }
            else -> work.highlight(s,color ?: recent)
        }
        color?.let { recent=it; prefs.edit().putInt("recent",it).apply() }
        clear()
        if(created != null && body == null) scope.launch {
            if(snack.showSnackbar("已添加高亮（未保存）","撤销",duration=SnackbarDuration.Short)==SnackbarResult.ActionPerformed && !saving) {
                work.update(created,null)
            }
        }
    }
    fun finishInput(): Boolean {
        val root=work.visible().find { it.id==threadId }
        if(replyText.isNotBlank() && root!=null && permissions?.annotate==true && permissions?.extract==true) {
            work.reply(root,replyText.trim(),byline()); replyText=""
        }
        editMessage?.let { m ->
            if(editValue!=m.body.orEmpty() && editValue.isBlank()) {status="批注内容不能为空";return false}
            if(editValue!=m.body.orEmpty() && permissions?.annotate==true && work.editable(m)) work.update(m,m.copy(body=editValue.trim()))
            editMessage=null
        }
        val d=draft ?: return true
        if(input != d.body && input.isBlank()) { status="批注内容不能为空。请继续编辑，或选择放弃修改。"; return false }
        if(input != d.body) stage(d.selection,input.trim(),activeMark) else clear()
        return true
    }
    fun save(then: (() -> Unit)? = null) {
        if(saving || !finishInput()) return
        snack.currentSnackbarData?.dismiss()
        if(!work.dirty && !work.needsLocalEmbedding) { then?.invoke(); return }
        interaction?.cancel()
        saving=true
        scope.launch {
            try {
                work.save(); revision++; clear()
                val destination = leaveWhileSaving ?: then
                leaveWhileSaving=null; destination?.invoke()
                if(destination==null) Toast.makeText(ctx,"已保存到阅构，源 PDF 未修改",Toast.LENGTH_SHORT).show()
            } catch(e:CancellationException){throw e} catch(e:Exception){status="保存失败，修改仍保留：${e.localizedMessage}"} finally { saving=false; leaveWhileSaving=null }
        }
    }
    fun requestLeave(next: () -> Unit) {
        if(saving) { leaveWhileSaving=next; return }
        if(workshopLeave != null || work.dirty || inputDirty) afterLeave=next else next()
    }
    val guard by rememberUpdatedState<(() -> Unit) -> Unit> { requestLeave(it) }
    DisposableEffect(registerLeaveGuard) { registerLeaveGuard { next -> guard(next) }; onDispose { registerLeaveGuard(null) } }
    BackHandler { if (!saving) when {
        tool=="thread" -> closeThread()
        tool.isEmpty() && located!=null && draft==null && selected==null -> returnToReading()
        draft != null && !inputDirty -> clear()
        draft == null && selected != null -> clear()
        chrome.navigation && draft==null -> ui.close()
        else -> requestLeave(back)
    } }
    val window = (ctx as? Activity)?.window
    DisposableEffect(window,book.encrypted) {
        val flag = WindowManager.LayoutParams.FLAG_SECURE; val added = window != null && book.encrypted && window.attributes.flags and flag == 0
        if(added) window?.addFlags(flag)
        onDispose { if(added) window?.clearFlags(flag); window?.let { WindowCompat.getInsetsController(it,it.decorView).show(WindowInsetsCompat.Type.systemBars()) } }
    }
    LaunchedEffect(chrome,draft != null,tool,window) { window?.let {
        val c = WindowCompat.getInsetsController(it,it.decorView); c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if(chrome.bars || chrome.navigation || draft != null || tool.isNotEmpty()) c.show(WindowInsetsCompat.Type.systemBars()) else c.hide(WindowInsetsCompat.Type.systemBars())
    } }
    val density = LocalDensity.current
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= 600.dp
        val discussionWidth = (maxWidth*.42f).coerceIn(320.dp,400.dp)
        val nav: @Composable () -> Unit = { ReaderPages(book,file,library,page,work.previous.mapIndexedNotNull { index, old -> (index+1).takeIf { old in bookmarks } },password,session,{ tool="page" },ui::close,{ jump(it); ui.picked(wide) },{
            val current = work.previous.getOrNull(page-1)
            if(current==null) status="请先保存新增页面，再添加书签" else scope.launch { try { marks.setBookmark(book.id,current,current !in bookmarks); revision++ } catch(e:CancellationException){throw e} catch(_:Exception){status="书签保存失败"} }
        }, { url = it }) }
        val discussion: @Composable () -> Unit = {
            annotations.find { it.id==threadId }?.let { root ->
            val quoted by produceState(root.quote,root.id,file) {
                if(value==null && root.kind=="discussion" && permissions?.extract==true) try {value=root.anchor(session.page(root.page))?.text} catch(e:CancellationException){throw e}catch(_:Exception){}
            }
            DiscussionSheet(root,threadReplies(root,annotations),quoted,root.kind in setOf("discussion","note") && permissions?.annotate==true && permissions?.extract==true && !saving,
                {permissions?.annotate==true && !saving && work.editable(it)}, replyText,{replyText=it},authorName,{authorName=it.take(40)},
                { if(replyText.isNotBlank()){work.reply(root,replyText.trim(),byline());replyText=""} },
                { m -> editMessage=m;editValue=m.body.orEmpty() },
                { m -> work.update(m,null);if(m.id==root.id){replyText="";threadId=null;tool=""} },
                ::closeThread, locate={locateMark(root)}, wide=wide)
        }
        }
        Row(Modifier.fillMaxSize()) {
            // A fixed slot keeps the AndroidView alive when the wide sidebar opens or closes.
            if (showPageSidebar(wide,chrome.navigation,tool=="thread")) Surface(Modifier.width(244.dp).fillMaxHeight(), tonalElevation=2.dp) { nav() }
            Column(Modifier.weight(1f).fillMaxHeight()) {
                if((chrome.bars || draft!=null) && tool!="thread") Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                    TextButton(onClick={requestLeave(back)}){Text("返回书架")}; Text(book.name,Modifier.weight(1f),maxLines=1,overflow=TextOverflow.Ellipsis,style=MaterialTheme.typography.titleMedium)
                    if(dirty || inputDirty) TextButton(enabled=!saving,onClick={save()}){Text("保存")}
                    TextButton(enabled=draft==null,onClick={tool="search"}){Text("搜索")}
                }
                Box(Modifier.weight(1f).fillMaxWidth().background(MaterialTheme.colorScheme.surfaceVariant).padding(horizontal=8.dp,vertical=6.dp)) {
                    paper?.let { displayFile -> key(displayFile) { AndroidView(factory={ context -> PdfView(context).also { v ->
                        pdf=v
                        val opener:(()->ParcelFileDescriptor)? = if(book.encrypted) ({library.openReader(file,password)}) else null
                        v.open(displayFile,page,opener){ p -> page=p; work.previous.getOrNull(p-1)?.let { library.progress(book.id,it) } }
                    } },modifier=Modifier.fillMaxSize().onSizeChanged {viewportSize=it}.semantics { contentDescription="PDF 原页，点按显示阅读工具，长按选择文字" },onRelease={ it.dispose() },update={ v ->
                        appearance.applyTo(v); v.setCrop(crop); v.setMarks(overlay+focusBands); v.setInk(annotations.filter { it.kind=="ink" }); v.setSelection(parsed,selected)
                        v.onPageTap={p,x,y->interact(p,x,y,false)};v.onPageLongPress={p,x,y->interact(p,x,y,true)}
                        v.onSelectionChanged={ raw -> if(draft==null && !saving) { dragging=true;parsed?.let {resolve(it,raw,false)} } else v.setSelection(parsed,selected) }
                        v.setOnTouchListener { _,event ->
                            if(dragging && event.actionMasked in listOf(android.view.MotionEvent.ACTION_UP,android.view.MotionEvent.ACTION_CANCEL)) {
                                dragging=false; v.post { if(draft==null && !saving) parsed?.let {resolve(it,selected,true)} }
                            }; false
                        }
                        v.onReaderMotion={interaction?.cancel();ui.motion();if(draft==null) clear()}
                    }) } } ?: CircularProgressIndicator(Modifier.align(Alignment.Center))
                    if(tool.isEmpty() && draft==null && selected==null && !saving && !chrome.navigation) {
                        DiscussionPins(pdf,crop,annotations) { ids ->
                            clear(); threadCandidates=ids.takeIf { it.size>1 }
                            ids.singleOrNull()?.let(::openThread) ?: run { tool="marks" }
                        }
                        if (!chrome.bars) Surface(Modifier.align(Alignment.BottomEnd),shape=MaterialTheme.shapes.medium) {
                            TextButton(onClick={threadCandidates=null;tool="marks"}) { Text("全部批注") }
                        }
                        if(located!=null) Surface(Modifier.align(Alignment.BottomStart),shape=MaterialTheme.shapes.medium) {
                            TextButton(onClick=::returnToReading){Text("返回阅读位置")}
                        }
                    }
                    // Refresh bounds on layout/viewport changes, without a perpetual frame polling loop.
                    DisposableEffect(pdf) { val v=pdf
                        val listener=android.view.ViewTreeObserver.OnPreDrawListener {
                            if(v!=null && v.width>0 && v.height>0 && v.pageCount>0) {
                                if(selected!=null) bounds=v.selectionBounds()
                            };true
                        };v?.viewTreeObserver?.addOnPreDrawListener(listener)
                        onDispose { if(v?.viewTreeObserver?.isAlive==true) v.viewTreeObserver.removeOnPreDrawListener(listener) }
                    }
                    if(preview!=null && searchHits.getOrNull(searchIndex)==preview && draft==null) Surface(Modifier.align(Alignment.BottomCenter)) {
                        Row(verticalAlignment=Alignment.CenterVertically) {
                            TextButton(enabled=searchIndex>0,onClick={locateSearch(searchIndex-1)}){Text("上一处")}
                            Text("${searchIndex+1} / ${searchHits.size}")
                            TextButton(enabled=searchIndex+1<searchHits.size,onClick={locateSearch(searchIndex+1)}){Text("下一处")}
                            TextButton(onClick={preview=null;searchHits=emptyList()}){Text("关闭")}
                        }
                    }
                    if (loading) Surface(Modifier.align(Alignment.TopCenter), shape=MaterialTheme.shapes.medium) { Text("正在读取本页文字…",Modifier.padding(8.dp)) }
                    val s=selected; val area=bounds
                    if(s!=null && area!=null && draft==null) {
                        var h by remember { mutableIntStateOf(with(density){48.dp.roundToPx()}) }
                        Surface(Modifier.align(Alignment.TopCenter).offset { IntOffset(0,toolbarTop(area.top.toInt(),area.bottom.toInt(),pdf?.height ?: 0,h,with(density){16.dp.roundToPx()})) }.onSizeChanged {h=it.height},shape=MaterialTheme.shapes.large,shadowElevation=4.dp){
                            Row(Modifier.horizontalScroll(rememberScrollState())) {
                                val mark = activeMark
                                if (ambiguous && permissions?.annotate==true) Text("选区与已有标记相交",Modifier.align(Alignment.CenterVertically).padding(start=10.dp),style=MaterialTheme.typography.labelMedium)
                                TextButton(enabled=permissions?.extract==true,onClick={ctx.getSystemService(android.content.ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("PDF",s.text));clear()}){Text("复制")}
                                if(mark==null) TextButton(enabled=!ambiguous && permissions?.annotate==true && !saving,onClick={stage(s,null,color=recent)}){Text("高亮")}
                                else TextButton(enabled=!saving,onClick={work.update(mark,null);clear()}){Text("取消高亮")}
                                TextButton(enabled=permissions?.annotate==true && !saving,onClick={edit(Draft(s))}){Text("写批注")}
                                if(mark!=null) InkDot(InkColors.overlay(mark.color,false),"更改标记颜色",!saving){palette=true}
                                if(ambiguous) TextButton(onClick={tool="marks"}){Text("选择标记")}

                            }
                        }
                    }
                }
                draft?.let { d -> key(d.id,d.selection.start,d.selection.page) { AnnotationEditor(d,input,{input=it},authorName,{authorName=it.take(40)},saving,{if(inputDirty) confirmCancelInput=true else clear()},{finishInput()}) } }
                if(chrome.bars && draft==null && tool!="thread") Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),verticalAlignment=Alignment.CenterVertically) {
                    TextButton(onClick={if(chrome.navigation) ui.close() else ui.navigate()}){Text("$page / ${book.pages}")}
                    TextButton(onClick={threadCandidates=null;tool="marks"}){Text("全部批注")}
                    TextButton(onClick={pdf?.fit()}){Text("适合宽度")}
                    AppearanceButton()
                    Box { TextButton(onClick={menu=true}){Text("更多")};DropdownMenu(menu,{menu=false}){
                        DropdownMenuItem({Text("适合整页")},{menu=false;pdf?.fitPage()})
                        DropdownMenuItem({Text("手动裁边")},{menu=false;tool="crop"})
                        DropdownMenuItem({Text("填写、签名与页面整理")},{menu=false;tool="workshop"})
                        DropdownMenuItem({Text("分享、导出与打印")},{menu=false;tool=if(dirty || inputDirty) "chooseOutput" else "savedOutput"})
                    } };returnPage?.let { p -> TextButton(onClick={clear();history.takeReturnPage()?.let {pdf?.jump(it)};returnPage=null}){Text("返回第 $p 页")} }
                }
            }
            if(wide && tool=="thread") Box(Modifier.width(discussionWidth).fillMaxHeight()) { discussion() }
        }
        if(!wide && tool=="thread") discussion()
        SnackbarHost(snack,Modifier.align(Alignment.BottomCenter))
        if (!wide && chrome.navigation) {
            Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.scrim.copy(alpha=.32f)).clickable(onClick=ui::close))
            Surface(Modifier.width((maxWidth-48.dp).coerceIn(1.dp,340.dp)).fillMaxHeight()){ nav() }
        }
    }
    if (palette) selected?.let { s ->
        InkPicker(activeMark?.let { InkColors.overlay(it.color,it.body!=null) } ?: recent, { palette=false }) { color ->
            palette=false; stage(s,null,activeMark,color)
        }
    }
    when(tool){
        "search" -> Dialog(onDismissRequest={tool=""}) {Surface(shape=MaterialTheme.shapes.large){Column(Modifier.fillMaxWidth().heightIn(max=560.dp).padding(16.dp)){
            Text("文内搜索",style=MaterialTheme.typography.titleLarge);SearchTools(session){ hits,index -> tool="";searchHits=hits;locateSearch(index) };TextButton(onClick={tool=""}){Text("关闭")}
        }}}
        "crop" -> ReaderCropDialog(crop,onClose={tool=""},onApply={crop=it;tool=""})
        "marks" -> ReviewMarks(annotations.filter { it.kind!="reply" && (threadCandidates==null || it.id in threadCandidates.orEmpty()) },{tool="";threadCandidates=null},{ m ->
            threadCandidates=null
            if(m.isThread()) openThread(m.id) else locateMark(m)
        },{permissions?.annotate==true && work.editable(it)},work::update,replies=annotations.filter { it.kind=="reply" })
        "workshop" -> {
            LaunchedEffect(file) {try { workshopInput=if(book.encrypted) file else work.materialize() } catch(e:CancellationException){throw e}catch(e:Exception){status=e.localizedMessage;tool=""} }
            workshopInput?.let { inputFile -> WorkshopDialog(inputFile,book,page,library,{workshopInput=null;tool=""},{result,map ->
                val target=map.indexOf(page); page=if(target>=0) target+1 else 1
                work.stage(result,map); parsed=null;preview=null;clear();workshopInput=null;tool=""
            },{status=it},{workshopLeave=it}) }
        }
        "chooseOutput" -> AlertDialog(onDismissRequest={tool=""},title={Text("选择输出版本")},text={Text("当前修改尚未保存。")},
            confirmButton={TextButton(enabled=!saving,onClick={save {tool="savedOutput"}}){Text("保存并输出")}},
            dismissButton={Column { TextButton(onClick={tool="savedOutput"}){Text("输出上次保存的版本")};TextButton(onClick={tool=""}){Text("返回编辑")} }})
        "savedOutput" -> LaunchedEffect(work.saved) {
            try { delivery=work.savedForDelivery();tool="file" }
            catch(e:CancellationException){throw e} catch(e:Exception){tool="";status="读取已保存副本失败：${e.localizedMessage}"}
        }
        "file" -> delivery?.let { FileTools(library,book,onDismiss={tool="";delivery=null},edited=it) }
        "page" -> { var input by remember { mutableStateOf("") };val target=input.trim().toIntOrNull()
            AlertDialog(onDismissRequest={tool=""},title={Text("跳到指定页")},text={OutlinedTextField(input,{input=it},label={Text("页码（1 至 ${book.pages}）")},singleLine=true,keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Number))},confirmButton={TextButton(enabled=target!=null && target in 1..book.pages,onClick={target?.let(::jump);ui.close();tool=""}){Text("跳转")}},dismissButton={TextButton(onClick={tool=""}){Text("取消")}})
        }
    }
    url?.let { target -> AlertDialog(onDismissRequest={url=null},title={Text("打开外部网站？")},text={Text(target)},confirmButton={TextButton(onClick={url=null;try {val uri=Uri.parse(target);require(uri.scheme?.lowercase() in setOf("http","https") && !uri.host.isNullOrBlank() && uri.userInfo==null);ctx.startActivity(Intent(Intent.ACTION_VIEW,uri).addCategory(Intent.CATEGORY_BROWSABLE))}catch(_:Exception){status="无法打开此链接"}}){Text("打开")}},dismissButton={TextButton(onClick={url=null}){Text("取消")}}) }
    editMessage?.let { m -> AlertDialog(onDismissRequest={if(editValue==m.body.orEmpty()) editMessage=null else confirmCancelInput=true},title={Text("编辑批注")},text={ OutlinedTextField(editValue,{editValue=it},label={Text("批注内容")}) },
        confirmButton={TextButton(enabled=editValue.isNotBlank(),onClick={work.update(m,m.copy(body=editValue.trim()));editMessage=null}){Text("完成")}},dismissButton={TextButton(onClick={if(editValue==m.body.orEmpty())editMessage=null else confirmCancelInput=true}){Text("取消")}}) }
    if(confirmCancelInput) AlertDialog(onDismissRequest={confirmCancelInput=false},title={Text("放弃正在输入的批注？")},confirmButton={TextButton(onClick={confirmCancelInput=false;if(editMessage!=null)editMessage=null else if(threadId!=null){replyText="";threadId=null;tool=""} else clear()}){Text("放弃输入")}},dismissButton={TextButton(onClick={confirmCancelInput=false}){Text("继续编辑")}})
    afterLeave?.let { next -> AlertDialog(onDismissRequest={afterLeave=null}, title={Text("这份文档有未保存的修改")},text={Text("保存到阅构，不会改写源 PDF。")}, confirmButton={TextButton(onClick={afterLeave=null;val apply=workshopLeave;if(apply==null) save(next) else apply { save(next) }}){Text("保存并离开")}},dismissButton={Row { TextButton(onClick={afterLeave=null;snack.currentSnackbarData?.dismiss();clear();next()}){Text("放弃修改")};TextButton(onClick={afterLeave=null}){Text("继续阅读")} }}) }
    status?.let { AlertDialog(onDismissRequest={status=null},text={Text(it)},confirmButton={TextButton(onClick={status=null}){Text("知道了")}}) }
}

@Composable
private fun InkDot(color: Int, label: String, enabled: Boolean, click: () -> Unit) {
    IconButton(onClick=click, enabled=enabled, modifier=Modifier.size(48.dp).semantics { contentDescription=label }) {
        Box(Modifier.size(22.dp).background(androidx.compose.ui.graphics.Color(color or 0xff000000.toInt()),androidx.compose.foundation.shape.CircleShape))
    }
}

@Composable
private fun InkPicker(current:Int, close:()->Unit, pick:(Int)->Unit) {
    var custom by rememberSaveable { mutableStateOf(false) }
    var input by rememberSaveable { mutableStateOf(InkColors.rgb(current)) }
    AlertDialog(onDismissRequest=close,title={Text(if(custom) "更多颜色" else "高亮颜色")},text={
        Column {
            if(custom) OutlinedTextField(input,{input=it},label={Text("十六进制颜色 RRGGBB")},singleLine=true)
            else {
                InkColors.common.chunked(3).forEach { row -> Row { row.forEach { (name,color) ->
                    InkDot(color,"$name，${if(InkColors.rgb(color)==InkColors.rgb(current)) "当前颜色" else "设为高亮颜色"}",true) {pick(color)}
                } } }
                TextButton(onClick={custom=true}) {Text("更多颜色")}
            }
        }
    },confirmButton={if(custom) TextButton(enabled=InkColors.custom(input)!=null,onClick={InkColors.custom(input)?.let(pick)}) {Text("使用颜色")}},
        dismissButton={TextButton(onClick=close){Text("取消")}})
}

@Composable
private fun AnnotationEditor(draft:Draft,value:String,change:(String)->Unit,author:String,setAuthor:(String)->Unit,saving:Boolean,cancel:()->Unit,save:()->Unit) {
    val focus=remember {FocusRequester()};val ime=LocalSoftwareKeyboardController.current
    Surface(tonalElevation=4.dp) { Column(Modifier.fillMaxWidth().padding(horizontal=12.dp)) {
        Row(verticalAlignment=Alignment.CenterVertically) {
            Text("第 ${draft.selection.page} 页 · ${draft.selection.text}",Modifier.weight(1f),maxLines=1,overflow=TextOverflow.Ellipsis,style=MaterialTheme.typography.labelMedium)
            TextButton(onClick=cancel,enabled=!saving){Text("取消")}
            TextButton(onClick={ime?.hide();save()},enabled=!saving && value.isNotBlank()){Text("完成")}
        }
        OutlinedTextField(author,setAuthor,Modifier.fillMaxWidth(),label={Text("我的署名（可留空）")},singleLine=true,enabled=!saving)
        OutlinedTextField(value,change,Modifier.fillMaxWidth().focusRequester(focus),label={Text("批注内容")},maxLines=3,enabled=!saving)
    } };LaunchedEffect(Unit){focus.requestFocus();ime?.show()}
}
