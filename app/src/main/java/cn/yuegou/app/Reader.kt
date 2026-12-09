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
    val ui = remember(book.id) { ReaderUi() }; val chrome by ui.flow.collectAsState()
    val file = remember(book.id) { library.file(book.id) }
    val session = remember(file,password) { PdfContentSession(ctx,file,password?.concatToString().orEmpty()) }
    DisposableEffect(session) { onDispose { session.close() } }
    val marks = remember { ReadingMarks(ctx) }; val oldMarks = remember { HighlightStore(ctx) }; val store = remember { AnnotationStore(ctx) }
    val edits = remember(book.id) { AnnotationEditSession() }
    var generation by remember(book.id) { mutableIntStateOf(0) }
    var afterLeave by remember { mutableStateOf<(() -> Unit)?>(null) }
    var leaveWhileSaving by remember { mutableStateOf<(() -> Unit)?>(null) }
    var confirmCancelInput by remember { mutableStateOf(false) }
    var input by remember { mutableStateOf("") }
    val history = remember { PdfPageNavigation() }
    var page by rememberSaveable { mutableIntStateOf(book.page) }; var returnPage by remember { mutableStateOf<Int?>(null) }
    var pdf by remember { mutableStateOf<PdfView?>(null) }; var crop by remember { mutableStateOf(PdfRegion.FULL) }
    var bookmarks by remember { mutableStateOf(emptyList<Int>()) }; var revision by remember { mutableIntStateOf(0) }
    var persisted by remember { mutableStateOf(emptyList<TextAnnotation>()) }; var legacy by remember { mutableStateOf(emptyList<PdfMark>()) }
    var status by remember { mutableStateOf<String?>(null) }; var tool by remember { mutableStateOf("") }; var menu by remember { mutableStateOf(false) }
    var url by remember { mutableStateOf<String?>(null) }; var permissions by remember { mutableStateOf<ContentPermissions?>(null) }
    var parsed by remember { mutableStateOf<ContentPage?>(null) }; var selected by remember { mutableStateOf<ContentSelection?>(null) }
    var preview by remember { mutableStateOf<ContentSelection?>(null) }; var draft by remember { mutableStateOf<Draft?>(null) }; var saving by remember { mutableStateOf(false) }
    var editorViewport by remember { mutableStateOf<ReaderViewport?>(null) }; var viewportSize by remember { mutableStateOf(IntSize.Zero) }
    var bounds by remember { mutableStateOf<RectF?>(null) }; var interaction by remember { mutableStateOf<Job?>(null) }
    var activeMark by remember { mutableStateOf<TextAnnotation?>(null) }
    var palette by remember { mutableStateOf(false) }; var confirmDelete by remember { mutableStateOf(false) }
    val prefs = remember { ctx.getSharedPreferences("reader_ink", Context.MODE_PRIVATE) }
    var recent by remember { mutableIntStateOf(prefs.getInt("recent",InkColors.common.first().second)) }
    val snack = remember { SnackbarHostState() }
    var loading by remember { mutableStateOf(false) }
    var visible by remember { mutableStateOf(page..page) }
    val annotations = remember(persisted,visible,generation) { visible.flatMap { edits.page(it,persisted) } }
    val dirty = remember(generation) { edits.isDirty }
    val inputDirty = draft?.let { input != it.body } == true
    var selectionMarks by remember { mutableStateOf(emptyList<TextAnnotation>()) }
    var ambiguous by remember { mutableStateOf(false) }
    var dragging by remember { mutableStateOf(false) }
    fun clear() { ambiguous=false; dragging=false; loading = false; activeMark = null; palette = false; confirmDelete = false; editorViewport?.let { pdf?.restoreViewport(it) }; editorViewport = null; interaction?.cancel(); selected = null; draft = null; bounds = null; pdf?.setSelection(null,null) }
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
    LaunchedEffect(book.id,revision) { try { bookmarks = marks.bookmarks(book.id) } catch(e: CancellationException){throw e} catch(_:Exception){ status = "无法读取书签" } }
    LaunchedEffect(book.id,visible,revision) { try {
        val rows = mutableListOf<TextAnnotation>(); val old = mutableListOf<PdfMark>()
        for(p in visible) { rows += store.page(book.id,p); old += oldMarks.page(book.id,p).map { PdfMark(p,PdfRegion(it.left,it.top,it.right,it.bottom)) } }
        persisted = rows; legacy = old
    } catch(e: CancellationException){throw e} catch(_:Exception){status="无法读取阅读标记"} }
    val overlay = remember(annotations,legacy,preview) { legacy + annotations.flatMap { a -> a.rects.map { r -> PdfMark(a.page,PdfRegion(r.left,r.top,r.right,r.bottom),InkColors.overlay(a.color,a.body != null)) } } + preview?.let { s -> s.rects.map { PdfMark(s.page,PdfRegion(it.left,it.top,it.right,it.bottom),0x6637B5FF) } }.orEmpty() }
    fun resolve(content: ContentPage, s: ContentSelection?, snap: Boolean, tapped: TextAnnotation? = null) {
        val hits = s?.let { intersectingMarks(it,selectionMarks) }.orEmpty()
        val mark = tapped ?: hits.singleOrNull()?.takeIf { s != null && s.start >= it.start && s.end <= it.end }
        val whole = mark?.let { content.select(it.start,it.end) }?.takeIf { it.text == mark.quote }
        activeMark = if (whole != null && permissions?.annotate == true) mark else null
        ambiguous = activeMark == null && hits.isNotEmpty()
        selected = if (snap && whole != null) whole else s
        pdf?.setSelection(content,selected); bounds=pdf?.selectionBounds()
    }
    fun interact(p:Int,x:Float,y:Float,long:Boolean) {
        if (saving || draft != null || palette || confirmDelete || afterLeave != null) return
        // Undo belongs to the just-created highlight, not a later edited annotation.
        snack.currentSnackbarData?.dismiss()
        if (!long && selected != null) { clear(); return }
        clear(); preview = null
        loading = long && parsed?.page != p
        interaction = scope.launch { try {
            val perm = permissions ?: session.permissions().also { permissions = it }
            val content = parsed?.takeIf { it.page == p } ?: session.page(p).also { parsed = it }
            selectionMarks = edits.page(p,store.page(book.id,p))
            if(long) {
                loading = false
                val selection = if (perm.extract) pdf?.selectAtTouch(content,x,y) else null
                resolve(content,selection,true)
                if(selection == null) Toast.makeText(ctx,when { !perm.extract -> "文档不允许提取文字"; content.text.isBlank() -> "本页没有文字层，仍可阅读原页"; else -> "请长按文字" },Toast.LENGTH_SHORT).show()
                else ui.motion()
            } else {
                val glyph = content.selectAt(x,y)
                val mark = glyph?.let { intersectingMarks(it,selectionMarks).lastOrNull() }
                val link = content.links.firstOrNull { it.rect.contains(x,y) }?.target
                when {
                    mark != null && perm.extract && perm.annotate -> {
                        val s = content.select(mark.start,mark.end)
                        if (s != null && s.text == mark.quote) { resolve(content,s,true,mark); ui.motion() }
                        else status = "批注位置与当前文字层不一致"
                    }
                    legacy.any { it.page==p && x in it.bounds.left..it.bounds.right && y in it.bounds.top..it.bounds.bottom } ->
                        status = "这是旧版矩形高亮，不支持单条修改或删除。"
                    link is ContentTarget.Page -> jump(link.page)
                    link is ContentTarget.Web -> url = link.url
                    else -> ui.tap()
                }
            }
        } catch(e:CancellationException){throw e} catch(_:Exception){ loading = false; if(long) status="无法读取本页文字" else ui.tap() } }
    }
    fun stage(s: ContentSelection, body: String?, mark: TextAnnotation? = null, color: Int? = null) {
        if (saving || permissions?.annotate != true || permissions?.extract != true) return
        val created = if(mark == null) edits.add(s.page,s.start,s.end,s.text,s.rects.map { RectF(it.left,it.top,it.right,it.bottom) },body,color) else {
            if(color != null) edits.setColor(mark,color) else edits.setBody(mark,body); null
        }
        color?.let { recent=it; prefs.edit().putInt("recent",it).apply() }
        generation++; clear()
        if(created != null && body == null) scope.launch {
            if(snack.showSnackbar("已添加高亮（未保存）","撤销",duration=SnackbarDuration.Short)==SnackbarResult.ActionPerformed && !saving) {
                edits.remove(created); generation++
            }
        }
    }
    fun finishInput(): Boolean {
        val d=draft ?: return true
        if(input != d.body && input.isBlank()) { status="批注内容不能为空。请继续编辑，或选择放弃修改。"; return false }
        if(input != d.body) stage(d.selection,input.trim(),activeMark) else clear()
        return true
    }
    fun save(then: (() -> Unit)? = null) {
        if(saving || !finishInput()) return
        snack.currentSnackbarData?.dismiss()
        if(!edits.isDirty) { then?.invoke(); return }
        interaction?.cancel()
        val batch=edits.diff(); saving=true
        scope.launch {
            try {
                store.commit(book.id,batch)
                persisted=visible.flatMap { edits.page(it,persisted) }
                edits.clear(); generation++; revision++; clear()
                val destination = leaveWhileSaving ?: then
                leaveWhileSaving=null; destination?.invoke()
                if(destination==null) Toast.makeText(ctx,"已保存到阅构，源 PDF 未修改",Toast.LENGTH_SHORT).show()
            } catch(e:CancellationException){throw e} catch(e:Exception){status="保存失败，修改仍保留：${e.localizedMessage}"} finally { saving=false; leaveWhileSaving=null }
        }
    }
    fun requestLeave(next: () -> Unit) {
        if(saving) { leaveWhileSaving=next; return }
        if(edits.isDirty || draft?.let { input != it.body } == true) afterLeave=next else next()
    }
    val guard by rememberUpdatedState<(() -> Unit) -> Unit> { requestLeave(it) }
    DisposableEffect(registerLeaveGuard) { registerLeaveGuard { next -> guard(next) }; onDispose { registerLeaveGuard(null) } }
    BackHandler { if (!saving) when {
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
        val nav: @Composable () -> Unit = { ReaderPages(book,library,page,bookmarks,password,session,ui::close,{ jump(it); ui.picked(wide) },{
            val current = page; val add = current !in bookmarks
            scope.launch { try { marks.setBookmark(book.id,current,add); revision++ } catch(e:CancellationException){throw e} catch(_:Exception){status="书签保存失败"} }
        }, { url = it }) }
        Row(Modifier.fillMaxSize()) {
            // A fixed slot keeps the AndroidView alive when the wide sidebar opens or closes.
            if (wide && chrome.navigation) Surface(Modifier.width(244.dp).fillMaxHeight(), tonalElevation=2.dp) { nav() }
            Column(Modifier.weight(1f).fillMaxHeight()) {
                if(chrome.bars || draft!=null) Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                    TextButton(onClick={requestLeave(back)}){Text("返回书架")}; Text(book.name,Modifier.weight(1f),maxLines=1,overflow=TextOverflow.Ellipsis,style=MaterialTheme.typography.titleMedium)
                    TextButton(enabled=!saving && (dirty || inputDirty),onClick={save()}){Text("保存")}
                    TextButton(enabled=draft==null,onClick={tool="search"}){Text("搜索")}
                }
                Box(Modifier.weight(1f).fillMaxWidth().background(MaterialTheme.colorScheme.surfaceVariant).padding(horizontal=8.dp,vertical=6.dp)) {
                    AndroidView(factory={ context -> PdfView(context).also { v ->
                        pdf=v
                        val opener:(()->ParcelFileDescriptor)? = if(book.encrypted) ({library.openReader(file,password)}) else null
                        v.open(file,page,opener){ p -> page=p; library.progress(book.id,p) }
                    } },modifier=Modifier.fillMaxSize().onSizeChanged {viewportSize=it}.semantics { contentDescription="PDF 原页，点按显示阅读工具，长按选择文字" },onRelease={ it.dispose() },update={ v ->
                        v.setCrop(crop); v.setMarks(overlay); v.setSelection(parsed,selected)
                        v.onPageTap={p,x,y->interact(p,x,y,false)};v.onPageLongPress={p,x,y->interact(p,x,y,true)}
                        v.onSelectionChanged={ raw -> if(draft==null && !saving) { dragging=true;parsed?.let {resolve(it,raw,false)} } else v.setSelection(parsed,selected) }
                        v.setOnTouchListener { _,event ->
                            if(dragging && event.actionMasked in listOf(android.view.MotionEvent.ACTION_UP,android.view.MotionEvent.ACTION_CANCEL)) {
                                dragging=false; v.post { if(draft==null && !saving) parsed?.let {resolve(it,selected,true)} }
                            }; false
                        }
                        v.onReaderMotion={interaction?.cancel();ui.motion();if(draft==null) clear()}
                    })
                    // Refresh bounds on layout/viewport changes, without a perpetual frame polling loop.
                    DisposableEffect(pdf) { val v=pdf
                        val listener=android.view.ViewTreeObserver.OnPreDrawListener {
                            if(v!=null && v.width>0 && v.height>0 && v.pageCount>0) {
                                val first=v.captureViewport()?.page ?: page
                                val bottom=v.screenToPage(v.width/2f,v.height-1f)?.page ?: (first+1).coerceAtMost(book.pages)
                                visible=first..bottom.coerceAtLeast(first)
                                if(selected!=null) bounds=v.selectionBounds()
                            };true
                        };v?.viewTreeObserver?.addOnPreDrawListener(listener)
                        onDispose { if(v?.viewTreeObserver?.isAlive==true) v.viewTreeObserver.removeOnPreDrawListener(listener) }
                    }
                    if (loading) Surface(Modifier.align(Alignment.TopCenter), shape=MaterialTheme.shapes.medium) { Text("正在读取本页文字…",Modifier.padding(8.dp)) }
                    val s=selected; val area=bounds
                    if(s!=null && area!=null && draft==null) {
                        var h by remember { mutableIntStateOf(with(density){48.dp.roundToPx()}) }
                        Surface(Modifier.align(Alignment.TopCenter).offset { IntOffset(0,toolbarTop(area.top.toInt(),area.bottom.toInt(),pdf?.height ?: 0,h,with(density){16.dp.roundToPx()})) }.onSizeChanged {h=it.height},shape=MaterialTheme.shapes.large,shadowElevation=4.dp){
                            Row(Modifier.horizontalScroll(rememberScrollState())) {
                                val mark = activeMark
                                if (ambiguous && permissions?.annotate==true) Text("选区与已有标记相交",Modifier.align(Alignment.CenterVertically).padding(start=10.dp),style=MaterialTheme.typography.labelMedium)
                                if (mark == null) {
                                TextButton(enabled=permissions?.extract==true,onClick={ctx.getSystemService(android.content.ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("PDF",s.text));clear()}){Text("复制")}
                                TextButton(enabled=!ambiguous && permissions?.annotate==true,onClick={edit(Draft(s))}){Text("添加批注")}
                                TextButton(enabled=!ambiguous && permissions?.annotate==true && !saving,onClick={stage(s,null,color=recent)}){Text("高亮")}
                                } else {
                                    TextButton(enabled=!saving,onClick={edit(Draft(s,mark.id,mark.body.orEmpty()))}) { Text(if(mark.body==null) "添加批注" else "编辑批注") }
                                    TextButton(enabled=!saving,onClick={if(mark.body==null) { edits.remove(mark); generation++; clear() } else confirmDelete=true}) { Text(if(mark.body==null) "取消高亮" else "删除批注") }
                                }
                                InkDot(mark?.let { InkColors.overlay(it.color,it.body != null) } ?: recent, if(mark==null) "选择高亮颜色，最近使用${InkColors.name(recent)}" else "更改标记颜色", !ambiguous && permissions?.annotate==true && !saving) {palette=true}
                            }
                        }
                    }
                }
                draft?.let { d -> key(d.id,d.selection.start,d.selection.page) { AnnotationEditor(d,input,{input=it},saving,{if(inputDirty) confirmCancelInput=true else clear()},{finishInput()}) } }
                if(chrome.bars && draft==null) Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),verticalAlignment=Alignment.CenterVertically) {
                    TextButton(onClick={tool="page"}){Text("$page / ${book.pages}")}; TextButton(onClick={if(chrome.navigation) ui.close() else ui.navigate()}){Text("导航")}
                    TextButton(onClick={pdf?.fit()}){Text("适合宽度")}
                    Box { TextButton(onClick={menu=true}){Text("更多")};DropdownMenu(menu,{menu=false}){
                        DropdownMenuItem({Text("适合整页")},{menu=false;pdf?.fitPage()})
                        DropdownMenuItem({Text("手动裁边")},{menu=false;tool="crop"})
                        DropdownMenuItem({Text("分享、导出与打印")},{menu=false;tool="file"})
                    } };returnPage?.let { p -> TextButton(onClick={clear();history.takeReturnPage()?.let {pdf?.jump(it)};returnPage=null}){Text("返回第 $p 页")} }
                }
            }
        }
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
    if (confirmDelete) activeMark?.let { mark ->
        AlertDialog(onDismissRequest={confirmDelete=false},title={Text(if(mark.body==null) "删除这条高亮？" else "删除这条批注？")},
            text={Text(if(mark.body==null) "仅移除所选高亮，PDF 原文不变。" else "将同时删除此标记及批注内容，PDF 原文不变。")},
            confirmButton={TextButton(enabled=!saving,onClick={
                edits.remove(mark); generation++; clear()
            }){Text("确认删除")}},dismissButton={TextButton(onClick={confirmDelete=false}){Text("取消")}})
    }
    if(confirmCancelInput) AlertDialog(onDismissRequest={confirmCancelInput=false},title={Text("放弃正在输入的批注？")},confirmButton={TextButton(onClick={confirmCancelInput=false; clear()}){Text("放弃输入")}},dismissButton={TextButton(onClick={confirmCancelInput=false}){Text("继续编辑")}})
    afterLeave?.let { next -> AlertDialog(onDismissRequest={afterLeave=null}, title={Text("这份文档有未保存的高亮或批注")},text={Text("保存到阅构，不会改写源 PDF。")}, confirmButton={TextButton(onClick={afterLeave=null;save(next)}){Text("保存并离开")}},dismissButton={Row { TextButton(onClick={afterLeave=null;snack.currentSnackbarData?.dismiss();edits.clear();generation++;clear();next()}){Text("放弃修改")};TextButton(onClick={afterLeave=null}){Text("继续阅读")} }}) }
    when(tool){
        "search" -> Dialog(onDismissRequest={tool=""}) {Surface(shape=MaterialTheme.shapes.large){Column(Modifier.fillMaxWidth().heightIn(max=560.dp).padding(16.dp)){
            Text("文内搜索",style=MaterialTheme.typography.titleLarge);SearchTools(session){ s -> tool="";crop=PdfRegion.FULL;pdf?.setCrop(crop);pdf?.fitPage();jump(s.page);preview=s };TextButton(onClick={tool=""}){Text("关闭")}
        }}}
        "crop" -> ReaderCropDialog(crop,onClose={tool=""},onApply={crop=it;tool=""})
        "file" -> FileTools(library,book,onDismiss={tool=""})
        "page" -> { var input by remember { mutableStateOf("") };val target=input.trim().toIntOrNull()
            AlertDialog(onDismissRequest={tool=""},title={Text("跳到指定页")},text={OutlinedTextField(input,{input=it},label={Text("页码（1 至 ${book.pages}）")},singleLine=true,keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Number))},confirmButton={TextButton(enabled=target!=null && target in 1..book.pages,onClick={target?.let(::jump);tool=""}){Text("跳转")}},dismissButton={TextButton(onClick={tool=""}){Text("取消")}})
        }
    }
    url?.let { target -> AlertDialog(onDismissRequest={url=null},title={Text("打开外部网站？")},text={Text(target)},confirmButton={TextButton(onClick={url=null;try {val uri=Uri.parse(target);require(uri.scheme?.lowercase() in setOf("http","https") && !uri.host.isNullOrBlank() && uri.userInfo==null);ctx.startActivity(Intent(Intent.ACTION_VIEW,uri).addCategory(Intent.CATEGORY_BROWSABLE))}catch(_:Exception){status="无法打开此链接"}}){Text("打开")}},dismissButton={TextButton(onClick={url=null}){Text("取消")}}) }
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
private fun AnnotationEditor(draft:Draft,value:String,change:(String)->Unit,saving:Boolean,cancel:()->Unit,save:()->Unit) {
    val focus=remember {FocusRequester()};val ime=LocalSoftwareKeyboardController.current
    Surface(tonalElevation=4.dp) { Column(Modifier.fillMaxWidth().padding(horizontal=12.dp)) {
        Text("第 ${draft.selection.page} 页 · ${draft.selection.text}",maxLines=1,overflow=TextOverflow.Ellipsis,style=MaterialTheme.typography.labelMedium)
        OutlinedTextField(value,change,Modifier.fillMaxWidth().focusRequester(focus),label={Text("批注内容")},maxLines=3,enabled=!saving)
        Row {TextButton(onClick=cancel,enabled=!saving){Text("取消")};TextButton(onClick=save,enabled=!saving && value.isNotBlank()){Text("完成")} }
    } };LaunchedEffect(Unit){focus.requestFocus();ime?.show()}
}
