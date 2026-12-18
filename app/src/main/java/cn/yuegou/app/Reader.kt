package cn.yuegou.app

import android.app.Activity
import android.content.*
import android.graphics.RectF
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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

@Composable
internal fun Reader(book: Book, library: Library, password: CharArray?, registerLeaveGuard: (((() -> Unit) -> Unit)?) -> Unit = {}, reference: PersonalNote? = null, prepared: PreparedPdf? = null, protectedSession: ProtectedPdfSession? = null, initialTool: String = "", back: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val state = viewModel(key = book.id) { PdfReadingState(library, book, reference, prepared, initialTool) }
    if (book.encrypted) {
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        val activity = androidx.activity.compose.LocalActivity.current
        var locked by remember(protectedSession) { mutableStateOf(false) }
        DisposableEffect(activity) {
            val window = activity?.window
            val flag = WindowManager.LayoutParams.FLAG_SECURE
            val added = window != null && window.attributes.flags and flag == 0
            if (added) window?.addFlags(flag)
            onDispose { if (added) window?.clearFlags(flag) }
        }
        DisposableEffect(lifecycle, protectedSession) {
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_STOP && activity?.isChangingConfigurations != true && !locked) {
                    locked = true
                    protectedSession?.close()
                    password?.fill('\u0000')
                    state.viewModelScope.launch { state.flush(); back() }
                }
            }
            lifecycle.addObserver(observer)
            onDispose { lifecycle.removeObserver(observer) }
        }
        if (locked) return
    }
    LaunchedEffect(state) { state.open(context) }
    val work = state.workspace
    val error = state.error
    if (work != null) WorkingReader(state, work, library, password, protectedSession, registerLeaveGuard, back)
    else if(error!=null) AlertDialog(onDismissRequest=back,text={Text(error.orEmpty())},confirmButton={TextButton(onClick=back){Text("返回书架")}})
    else CircularProgressIndicator()
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WorkingReader(state: PdfReadingState, work: PdfWorkspace, library: Library, password: CharArray?, protectedSession: ProtectedPdfSession?, registerLeaveGuard: (LeaveGuard?) -> Unit, back: () -> Unit) {
    val book = work.source.copy(pages=work.pages, revision=work.saved.revision, digest=work.saved.digest.ifEmpty { work.source.digest })
    val ctx = LocalContext.current
    val leaveCancelled = LocalLeaveCancelled.current
    var reference by state.reference
    var editor by state.editor
    var searchOrigin by state.searchOrigin
    val scope = rememberCoroutineScope()
    val ui = state.ui; val chrome by ui.flow.collectAsState()
    val file = work.file
    var paper by remember(file) { mutableStateOf<java.io.File?>(file) }
    val disk = remember(file) {
        PdfDiskCache.forReading(ctx.cacheDir, book.id, book.revision, book.digest,
            book.encrypted, work.preview != null || book.readOnlyOriginal)
    }
    val session = remember(file, protectedSession) {
        if (book.encrypted) {
            val owner = requireNotNull(protectedSession)
            PdfContentSession(ctx, file, protected = ProtectedContent(
                { owner.canExtract(book.id) }, { library.openReader(book, file, protectedSession = owner) }
            ))
        } else PdfContentSession(ctx, file, cache = disk)
    }
    DisposableEffect(session) { onDispose { session.close() } }
    val marks = remember(ctx) { ReadingMarks(ctx) }
    var workshopLeave by remember { mutableStateOf<LeaveGuard?>(null) }
    var workshopInput by state.workshopInput
    var afterLeave by remember { mutableStateOf<(() -> Unit)?>(null) }
    var leaveWhileSaving by remember { mutableStateOf<(() -> Unit)?>(null) }
    var confirmCancelInput by remember { mutableStateOf(false) }
    var input by state.input
    var markCandidates by remember { mutableStateOf<List<String>?>(null) }
    val history = state.history
    var page by state.page; val returnPage = state.returnPage
    var pdf by remember { mutableStateOf<PdfView?>(null) }; var crop by state.crop
    var bookmarks by remember(book.id, work.saved.revision) { mutableStateOf(emptyList<Int>()) }
    var bookmarksReady by remember(book.id, work.saved.revision) { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }
    var status by state.status; var tool by state.tool
    var seeking by remember { mutableStateOf(false) }
    var url by remember { mutableStateOf<String?>(null) }; var permissions by remember { mutableStateOf<ContentPermissions?>(null) }
    var parsed by state.parsed; var selected by state.selected
    var preview by state.preview; var draft by state.draft; var saving by state.saving
    var editorViewport by state.editorViewport; var viewportSize by remember { mutableStateOf(IntSize.Zero) }
    var bounds by remember { mutableStateOf<RectF?>(null) }; var interaction by remember { mutableStateOf<Job?>(null) }
    var activeMark by state.activeMark
    var palette by remember { mutableStateOf(false) }
    val prefs = remember { ctx.getSharedPreferences("reader_ink", Context.MODE_PRIVATE) }
    var recent by remember { mutableIntStateOf(prefs.getInt("recent",InkColors.common.first().second)) }
    val snack = remember { SnackbarHostState() }
    var loading by remember { mutableStateOf(false) }
    val canEditPdf = !book.readOnlyOriginal && !book.encrypted && reference == null && searchOrigin == null && state.markOrigin.value == null &&
        !saving && permissions?.annotate == true && permissions?.extract == true
    val canNote = !book.readOnlyOriginal && !book.encrypted && work.preview == null && !saving
    var refreshNotes by remember { mutableIntStateOf(0) }
    val personal by produceState(emptyList<PersonalNote>(), file, refreshNotes) {
        value = emptyList()
        if (!book.encrypted && !book.readOnlyOriginal && work.preview == null) try {
            value = withContext(Dispatchers.IO) { library.notes(book.id).filter { it.highlight && it.revision == book.revision } }
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { status = "无法读取本书高亮" }
    }
    val personalByPage = remember(personal) { personal.groupBy { it.page } }
    val personalMarks by produceState(emptyList<PdfMark>(), personal, page, session, permissions) {
        value = emptyList()
        if (permissions?.extract == true && personal.isNotEmpty() && !book.encrypted && work.preview == null) {
            value = buildList {
                for (index in (page - 1)..(page + 2)) {
                    val notes = personalByPage[index] ?: continue
                    val content = try { session.page(index) }
                        catch (cancel: CancellationException) { throw cancel }
                        catch (_: Exception) { continue }
                    for (note in notes) for (r in note.selection(content)?.bands.orEmpty()) {
                        add(PdfMark(index,PdfRegion(r.left,r.top,r.right,r.bottom),0x66ffc94a))
                    }
                }
            }
        }
    }
    val visible by remember(work) { derivedStateOf { work.visible() } }
    val annotations = if (!book.encrypted || permissions?.extract == true) visible else emptyList()
    val ink = remember(annotations) { annotations.filter { it.kind == "ink" } }
    var searchHits by state.searchHits
    var searchIndex by state.searchIndex
    val dirty = work.dirty
    val inputDirty = draft?.let { input != it.body } == true
    val appearance = LocalReadAppearance.current
    var discussionOrigin by state.markOrigin
    var located by state.located
    var pendingLocate by remember(file) { mutableStateOf<NativeMark?>(null) }
    fun locateMark(mark: NativeMark) {
        if (discussionOrigin == null) discussionOrigin = pdf?.captureViewport()?.let { crop to it }
        located = mark; pendingLocate = mark; markCandidates = null; tool = ""
    }
    fun returnToReading() {
        val origin=discussionOrigin ?: return
        crop=origin.first; pdf?.setCrop(crop); pdf?.restoreViewport(origin.second)
        located=null; pendingLocate=null; discussionOrigin=null
        if (state.initialTool == "tools") tool = "tools"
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
    fun reveal(page: Int, hit: ContentSelection?) {
        if (hit?.rects?.any { it.left<crop.left || it.right>crop.right || it.top<crop.top || it.bottom>crop.bottom } == true) {
            crop = PdfRegion.FULL
            pdf?.setCrop(crop)
        }
        pdf?.reveal(page, hit?.rects?.firstOrNull())
        preview = hit
    }
    fun endSearch() {
        preview = state.searchStartHighlight
        state.searchStartHighlight = null
        searchHits = emptyList()
        searchIndex = -1
        searchOrigin?.let { (region, view) ->
            crop = region; pdf?.setCrop(region); pdf?.restoreViewport(view)
        }
        searchOrigin = null
    }
    fun closeReference() {
        val origin = state.referenceOrigin
        if (origin == null) { back(); return }
        preview = null
        crop = origin.first
        pdf?.setCrop(crop)
        pdf?.restoreViewport(origin.second)
        state.referenceOrigin = null
        reference = null
        state.resolvedReference = null
    }
    var firstPaint by remember(file) { mutableStateOf(false) }
    // Selecting the same note again is a new request even when its contents are equal.
    var referenceRequest by remember(file) { mutableIntStateOf(0) }
    val request = referenceRequest
    LaunchedEffect(firstPaint, reference, permissions, file, request) {
        val note = reference ?: return@LaunchedEffect
        if (!firstPaint || permissions == null) return@LaunchedEffect
        val target = note.page
        if (!canNote || target == null || target !in 1..book.pages || note.revision != book.revision || note.bookId != book.id) {
            status = "原文位置已失效，笔记仍保留"
            return@LaunchedEffect
        }
        try {
            if (state.resolvedReference == note.id && state.viewport != null) return@LaunchedEffect
            val hit = if (note.start != null && permissions?.extract == true) note.selection(session.page(target)) else null
            if (request != referenceRequest || reference != note) return@LaunchedEffect
            if (note.start != null && hit == null) status = "无法精确定位引文，已转到原页"
            reveal(target,hit)
            if (note.start == null || hit != null) state.resolvedReference = note.id
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) {
            if (request != referenceRequest || reference != note) return@LaunchedEffect
            status = "无法定位原文"
            pdf?.jump(target)
        }
    }
    fun newNote(s: ContentSelection? = null) = PersonalNote(book.id, s?.page ?: page, work.saved.revision,
        quote = s?.text.orEmpty(), start = s?.start, end = s?.end)
    fun highlight(s: ContentSelection) {
        if (!canNote || permissions?.extract != true) return
        val note = newNote(s).copy(highlight=true)
        clear()
        state.viewModelScope.launch {
            try {
                val saved = withContext(Dispatchers.IO) { library.saveNote(note) }
                refreshNotes++
                if (snack.showSnackbar("高亮已存本机","撤销",duration=SnackbarDuration.Short)==SnackbarResult.ActionPerformed) {
                    withContext(Dispatchers.IO) { library.deleteNote(saved) }
                    refreshNotes++
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { status = "高亮更新失败，请重试" }
        }
    }
    fun jump(to: Int) {
        if (draft != null || saving || to !in 1..book.pages) return
        clear()
        preview = null
        if (reference != null || searchOrigin != null || discussionOrigin != null) pdf?.jump(to)
        else history.jump(page,to,book.pages)?.let { state.returnPage = history.returnPage; pdf?.jump(it) }
    }
    fun locateSearch(index: Int) {
        val hit=searchHits.getOrNull(index) ?: return
        if (searchOrigin == null) {
            val start = pdf?.captureViewport() ?: return
            state.searchStartHighlight = preview
            searchOrigin = crop to start
        }
        ui.motion()
        clear(); reveal(hit.page,hit); searchIndex=index
    }
    LaunchedEffect(book.id,revision,work.saved) {
        bookmarksReady = false
        if (!book.readOnlyOriginal) try {
            bookmarks = marks.bookmarks(book.id)
            bookmarksReady = true
        } catch(e: CancellationException) { throw e }
        catch(_: Exception) {
            if (snack.showSnackbar("无法读取书签","重试",duration=SnackbarDuration.Short) == SnackbarResult.ActionPerformed) revision++
        }
    }
    // Keep PDFBox off the first-render path. Permissions still gate selection and editing.
    LaunchedEffect(session, firstPaint) {
        if (!firstPaint) return@LaunchedEffect
        try {
            val policy=session.permissions()
            permissions=if (book.readOnlyOriginal) policy.copy(annotate=false) else policy
            if (book.encrypted) {
                work.loaded(session.protectedMarks())
                return@LaunchedEffect
            }
            val tmp = work.newPaper()
            val (readMarks,displayFile) = withContext(Dispatchers.IO) {
                val job = currentCoroutineContext()
                PdfAnnotations.reviewPaper(ctx,file,password?.concatToString().orEmpty(),tmp) { job.ensureActive() }
            }
            if (displayFile != paper && paper != null) state.viewport=pdf?.captureViewport()
            work.loaded(readMarks); paper=displayFile
        } catch(e:CancellationException){throw e} catch(e:Exception){paper=file;status="无法读取批注：${e.localizedMessage}"}
    }
    val overlay = remember(annotations) { annotations.filter { it.kind=="highlight" || it.kind=="discussion" }.flatMap { a -> a.rects.mapNotNull { r ->
        if(r.right<=r.left || r.bottom<=r.top) null else PdfMark(a.page,PdfRegion(r.left,r.top,r.right,r.bottom),if(a.kind=="discussion") 0xff405a86.toInt() else InkColors.overlay(a.color,false), underline=a.kind=="discussion")
    } } }
    val focusId = located?.id
    val displayMarks = remember(annotations, preview, focusId, personalMarks) {
        val focusMark = focusId?.let { id -> annotations.find { it.id == id } }
        val focusBands = focusMark?.takeUnless { it.kind == "note" }?.let { m -> m.rects.mapNotNull { r ->
            if (r.right>r.left && r.bottom>r.top) PdfMark(m.page,PdfRegion(r.left,r.top,r.right,r.bottom),0x6637B5FF) else null
        } }.orEmpty()
        overlay + preview?.let { s -> s.rects.map { PdfMark(s.page,PdfRegion(it.left,it.top,it.right,it.bottom),0x6637B5FF) } }.orEmpty() + focusBands + personalMarks
    }
    fun resolve(content: ContentPage, s: ContentSelection?, snap: Boolean, tapped: NativeMark? = null) {
        val hits = if(s==null) emptyList() else annotations.filter { m -> m.kind=="highlight" && m.page==s.page && m.rects.any { r -> s.rects.any { g -> r.contains((g.left+g.right)/2,(g.top+g.bottom)/2) } } }
        val mark = tapped ?: hits.singleOrNull()
        val whole = mark?.anchor(content)
        activeMark = mark?.takeIf { whole!=null && permissions?.annotate==true && work.editable(it) }
        ambiguous = hits.size>1
        selected = (if (snap && whole!=null && whole.rects.all {
            it.left < crop.right && it.right > crop.left && it.top < crop.bottom && it.bottom > crop.top
        }) whole else s)
        pdf?.setSelection(content,selected);bounds=pdf?.selectionBounds()
    }
    fun interact(p:Int,x:Float,y:Float,long:Boolean) {
        if (saving || draft != null || palette || afterLeave != null || tool.isNotEmpty()) return
        // Undo belongs to the just-created highlight, not a later edited annotation.
        snack.currentSnackbarData?.dismiss()
        if (!long && selected != null) { clear(); return }
        clear()
        if (reference == null && searchOrigin == null) preview = null
        loading = long && parsed?.page != p
        interaction = scope.launch { try {
            val perm = permissions ?: session.permissions().let { if (book.readOnlyOriginal) it.copy(annotate=false) else it }.also { permissions = it }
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
                    hits.size>1 -> {markCandidates=hits.map { it.id };tool="marks"}
                    mark?.isThread()==true -> { markCandidates = listOf(mark.id); tool="marks" }
                    mark!=null && mark.anchor(content)!=null && perm.annotate && work.editable(mark) -> {resolve(content,pdf?.selectAtTouch(content,x,y),true,mark);ui.motion()}
                    mark!=null -> status=mark.body ?: if(mark.kind=="ink") "手绘笔迹" else "高亮"
                    link is ContentTarget.Page -> jump(link.page)
                    link is ContentTarget.Web -> url = link.url
                    else -> ui.tap()
                }
            }
        } catch(e:CancellationException){throw e} catch(_:Exception){ loading = false; if(long) status="无法读取本页文字" else ui.tap() } }
    }
    fun stage(s: ContentSelection, body: String?, mark: NativeMark? = null, color: Int? = null) {
        if (!canEditPdf) return
        val created=when {
            body!=null -> work.annotate(s,body)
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
        if (inputDirty && !canEditPdf) {
            status = "批注暂不可写，已保留输入，请稍后重试"
            return false
        }
        val d=draft ?: return true
        if(input != d.body && input.isBlank()) { status="批注内容不能为空。请继续编辑，或选择放弃修改。"; return false }
        if(input != d.body) stage(d.selection,input.trim(),activeMark) else clear()
        return true
    }
    fun save(then: (() -> Unit)? = null) {
        if(saving || !finishInput()) { leaveCancelled(); return }
        snack.currentSnackbarData?.dismiss()
        if(!work.dirty && !work.needsLocalEmbedding) { then?.invoke(); return }
        interaction?.cancel()
        saving=true
        state.viewModelScope.launch {
            try {
                state.flush()
                val staged = work.preview != null
                work.save(if (!state.toolsOnly && reference == null && searchOrigin == null && discussionOrigin == null && !staged) page else null)
                if (staged) {
                    state.painted = false
                    state.viewport = null
                    val published = withContext(Dispatchers.IO) { library.reopen(book.id) }
                    val position = withContext(Dispatchers.IO) { library.pdfPosition(published) }
                    page = published.page
                    crop = position?.let { PdfRegion(it.left, it.top, it.right, it.bottom) } ?: PdfRegion.FULL
                    state.viewport = position?.toViewport()
                    state.resumePage = published.page
                    state.preview.value = null
                }
                revision++; clear()
                val destination = leaveWhileSaving ?: then
                leaveWhileSaving=null; destination?.invoke()
                if(destination==null) Toast.makeText(ctx,"已保存到阅构，源 PDF 未修改",Toast.LENGTH_SHORT).show()
            } catch(e:CancellationException){throw e} catch(e:Exception){leaveCancelled();status="保存失败，修改仍保留：${e.localizedMessage}"} finally { saving=false; leaveWhileSaving=null }
        }
    }
    fun requestLeave(next: () -> Unit) {
        if(saving) { leaveWhileSaving=next; return }
        if (workshopLeave != null || work.dirty || inputDirty) afterLeave = next
        else state.viewModelScope.launch { state.flush(); next() }
    }
    val guard by rememberUpdatedState<(() -> Unit) -> Unit> { requestLeave(it) }
    DisposableEffect(registerLeaveGuard) { registerLeaveGuard { next -> guard(next) }; onDispose { registerLeaveGuard(null) } }
    fun goBack() { if (!saving) when {
        chrome.navigation && draft==null -> ui.close()
        tool.isEmpty() && located!=null && draft==null && selected==null -> returnToReading()
        tool.isEmpty() && draft==null && selected==null && searchOrigin!=null -> endSearch()
        tool.isEmpty() && draft==null && selected==null && reference!=null -> closeReference()
        draft != null && !inputDirty -> clear()
        draft == null && selected != null -> clear()
        else -> requestLeave(back)
    } }
    BackHandler { goBack() }
    val canContinue = firstPaint && !state.toolsOnly && work.preview == null && !saving && !book.readOnlyOriginal && pendingLocate == null &&
        (located != null || searchOrigin != null || returnPage != null || (reference != null && state.resolvedReference == reference?.id))
    fun continueHere() {
        if (!canContinue) return
        val view = pdf?.captureViewport() ?: return
        if (!state.painted || book.readOnlyOriginal || pendingLocate != null) return
        state.viewport = view
        searchOrigin = null
        searchHits = emptyList()
        searchIndex = -1
        state.searchStartHighlight = null
        reference = null
        state.referenceOrigin = null
        state.resolvedReference = null
        preview = null
        located = null
        discussionOrigin = null
        state.returnPage = null
        history.clear()
        state.progress()
        ui.motion()
    }
    var bookmarkBusy by remember { mutableStateOf(false) }
    fun toggleBookmark() {
        val target = page
        val current = work.previous.getOrNull(target - 1)
        ui.touch()
        if (book.readOnlyOriginal) { status = "当前仅可阅读原件"; return }
        if (saving || bookmarkBusy) return
        if (!bookmarksReady) { revision++; return }
        val added = if (current == null) target !in work.stagedBookmarks else current !in bookmarks
        val originalFile = work.file
        snack.currentSnackbarData?.dismiss()
        scope.launch {
            suspend fun update(enabled: Boolean): Boolean {
                if (saving || work.file != originalFile || bookmarkBusy) return false
                bookmarkBusy = true
                try {
                    if (current == null) {
                        if ((target in work.stagedBookmarks) != enabled) work.toggleStagedBookmark(target)
                    } else {
                        marks.setBookmark(book.id, current, enabled)
                        bookmarks = marks.bookmarks(book.id)
                    }
                    return true
                } catch(e: CancellationException) { throw e }
                catch(_: Exception) { revision++; status = "书签保存失败"; return false }
                finally { bookmarkBusy = false; ui.touch() }
            }
            if (update(added)) {
                val action = if (added) "已加入书签" else "已移出书签"
                if (snack.showSnackbar("第 $target 页$action", "撤销", duration = SnackbarDuration.Short) == SnackbarResult.ActionPerformed) {
                    update(!added)
                }
            }
        }
    }
    val window = (ctx as? Activity)?.window
    DisposableEffect(window) {
        onDispose { window?.let { WindowCompat.getInsetsController(it,it.decorView).show(WindowInsetsCompat.Type.systemBars()) } }
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, state, session) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) state.viewModelScope.launch { state.flush() }
            if (book.encrypted && event == Lifecycle.Event.ON_STOP && (ctx as? Activity)?.isChangingConfigurations != true) {
                // Composition may be suspended while stopped. Revoke the visible renderer immediately.
                pdf?.visibility = android.view.View.INVISIBLE
                pdf?.dispose()
                session.close()
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val accessibility = remember(ctx) { ctx.getSystemService(android.view.accessibility.AccessibilityManager::class.java) }
    var exploring by remember { mutableStateOf(accessibility.isTouchExplorationEnabled) }
    DisposableEffect(accessibility) {
        val listener = android.view.accessibility.AccessibilityManager.TouchExplorationStateChangeListener { exploring = it }
        accessibility.addTouchExplorationStateChangeListener(listener)
        onDispose { accessibility.removeTouchExplorationStateChangeListener(listener) }
    }
    val holdTools = exploring || draft != null || selected != null || editor != null ||
        seeking || tool.isNotEmpty() || saving || afterLeave != null || status != null || WindowInsets.isImeVisible
    LaunchedEffect(chrome, holdTools, ui.activity.collectAsState().value) {
        if (chrome.bars && !chrome.navigation && !holdTools) {
            delay(3000)
            if (!accessibility.isTouchExplorationEnabled) ui.motion()
        }
    }
    LaunchedEffect(chrome,draft != null,tool,window) { window?.let {
        val c = WindowCompat.getInsetsController(it,it.decorView); c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (draft != null || tool.isNotEmpty()) c.show(WindowInsetsCompat.Type.systemBars()) else c.hide(WindowInsetsCompat.Type.systemBars())
    } }
    val density = LocalDensity.current
    Box(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxSize()) {
            paper?.takeUnless { saving && work.preview == null && state.viewport == null }?.let { displayFile -> key(displayFile) { AndroidView(factory={ context -> PdfView(context).also { v ->
                pdf=v
                val opener: (() -> ParcelFileDescriptor)? =
                    if (displayFile == work.saved.file && !book.readOnlyOriginal) ({ library.openReader(book, file, password, protectedSession) })
                    else null
                v.setCrop(crop)
                state.painted = false
                v.onViewportChanged = { anchor, region ->
                    if (pdf === v && work.file == file && region == state.crop.value) {
                        state.viewport = anchor
                        state.progress()
                    }
                }
                v.isFocusable = true
                v.isClickable = true
                v.onFirstPaint = { if (pdf === v && work.file == file) { state.painted = true; firstPaint = true; state.progress() } }
                v.onShowTools = { if (draft == null && !saving) ui.tap() }
                v.open(displayFile, page, opener, if (displayFile == file) disk else null, book.pages) { p -> page = p }
                state.viewport?.let(v::restoreViewport)
            } },modifier=Modifier.fillMaxSize().onSizeChanged {viewportSize=it}.semantics { contentDescription="PDF 原页，点按显示阅读工具，长按选择文字" },onRelease={ if (pdf === it && work.file == file) it.captureViewport()?.let { anchor -> state.viewport = anchor }; it.dispose() },update={ v ->
                appearance.applyTo(v); v.setCrop(crop); v.setMarks(displayMarks); v.setInk(ink); v.setSelection(parsed,selected)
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
                    clear(); markCandidates=ids; tool="marks"
                }
                if(located!=null && !chrome.bars) Surface(Modifier.align(Alignment.BottomStart),shape=MaterialTheme.shapes.medium) {
                    Row(Modifier.horizontalScroll(rememberScrollState())) {
                        TextButton(onClick=::returnToReading){Text("返回阅读位置")}
                        if (!state.toolsOnly) TextButton(enabled = canContinue, onClick=::continueHere) { Text("从这里继续读") }
                    }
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
            if(searchOrigin!=null && draft==null && selected==null && !chrome.bars && located==null) {
                Surface(Modifier.align(Alignment.BottomCenter).safeDrawingPadding(), tonalElevation = 4.dp) {
                    if (state.toolsOnly) TextButton(::endSearch) { Text("关闭搜索") }
                    else SearchPosition(state.searchTerm, searchIndex, searchHits.size, { locateSearch(searchIndex-1) },
                        { locateSearch(searchIndex+1) }, { tool = "search" }, ::endSearch,
                        if (reference != null) "返回引文" else "回到第 ${searchOrigin?.second?.page} 页",
                        ::continueHere, canContinue)
                }
            }
            if (book.readOnlyOriginal) Text("已保存的修订不可用 · 仅读取原件", Modifier.align(Alignment.TopCenter))
            if (loading) Surface(Modifier.align(Alignment.TopCenter), shape=MaterialTheme.shapes.medium) { Text("正在读取本页文字…",Modifier.padding(8.dp)) }
            val s=selected; val area=bounds
            if(s!=null && area!=null && draft==null) {
                var h by remember { mutableIntStateOf(with(density){48.dp.roundToPx()}) }
                Box(Modifier.align(Alignment.TopCenter).padding(horizontal = 8.dp).offset {
                    IntOffset(0, toolbarTop(area.top.toInt(), area.bottom.toInt(), pdf?.height ?: 0, h, with(density){16.dp.roundToPx()}))
                }.onSizeChanged { h = it.height }) {
                    val readable = permissions?.extract == true
                    SelectionActions(
                        copy = if (!readable) null else ({
                            ctx.getSystemService(android.content.ClipboardManager::class.java)
                                .setPrimaryClip(ClipData.newPlainText("PDF",s.text))
                            clear()
                        }),
                        highlight = if (canNote && readable) ({ highlight(s) }) else null,
                        note = if (canNote && readable) ({ editor=newNote(s);clear() }) else null
                    ) {
                        if (canEditPdf) Box {
                            val mark = activeMark
                            var expanded by remember(s) { mutableStateOf(false) }
                            ReaderIcon(R.drawable.lc_ellipsis_vertical, "PDF 标记", { expanded = true })
                            DropdownMenu(expanded,{expanded=false}) {
                                if (ambiguous) DropdownMenuItem({Text("选择标记")}, { expanded=false; tool="marks" })
                                else if (mark == null) DropdownMenuItem({ Text("PDF 高亮") }, { expanded=false; stage(s,null,color=recent) })
                                else {
                                    DropdownMenuItem({ Text("更改标记颜色") }, { expanded=false; palette=true },
                                        leadingIcon = { Box(Modifier.size(18.dp).background(androidx.compose.ui.graphics.Color((mark.color ?: recent) or 0xff000000.toInt()),androidx.compose.foundation.shape.CircleShape)) })
                                    DropdownMenuItem({Text("取消 PDF 高亮")}, { expanded=false; work.update(mark,null); clear() })
                                }
                                DropdownMenuItem({Text("写 PDF 批注")}, { expanded=false; edit(Draft(s)) })
                            }
                        }
                    }
                }
            }
            if (selected == null && draft == null) {
                val inSearch = searchOrigin != null
                val temporary = reference != null || inSearch || located != null
                if (chrome.bars) {
                    val marked = work.previous.getOrNull(page-1) in bookmarks || page in work.stagedBookmarks
                    key(marked) {
                    ReaderBars(
                        title = book.name, position = "$page / ${book.pages}", bookmarked = marked,
                        onBack = ::goBack, onSearch = { tool = "search" }, onMore = { tool = "tools" },
                        current = page, total = book.pages, onSeek = ::jump,
                        onSeeking = { seeking = it; if (!it) ui.touch() },
                        onNavigate = ui::navigate, onBookmark = ::toggleBookmark, onNotes = { tool = "notes" },
                        onSettings = { tool = "settings" }, canSearch = located == null && !state.toolsOnly,
                        canBookmark = bookmarksReady && !bookmarkBusy && !book.readOnlyOriginal && !saving,
                        canNote = canNote && !inSearch && located == null && !state.toolsOnly,
                        backLabel = when {
                            inSearch || located != null || state.referenceOrigin != null -> "返回阅读位置"
                            reference != null -> "返回"
                            else -> "返回书架"
                        },
                        bookmarkLabel = if (marked) "取消第 $page 页书签" else "添加第 $page 页书签",
                        onNewNote = if (canNote) ({ editor = newNote() }) else null
                    ) {
                        if (dirty || temporary || returnPage != null) FlowRow {
                            if (dirty && !temporary) TextButton(enabled = !saving, onClick = { save() }) { Text("保存副本") }
                            returnPage?.let { p ->
                                TextButton(onClick = {
                                    state.returnPage = null
                                    val target = history.takeReturnPage()
                                    clear()
                                    target?.let { pdf?.jump(it) }
                                }) {
                                    Text("返回第 $p 页")
                                }
                            }
                            if ((temporary || returnPage != null) && !state.toolsOnly) TextButton(enabled = canContinue, onClick = ::continueHere) { Text("从这里继续读") }
                        }
                    }
                    }
                } else if (reference != null && !inSearch && located == null) {
                    Surface(Modifier.align(Alignment.BottomCenter).safeDrawingPadding(), tonalElevation = 4.dp) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            TextButton(onClick = ::closeReference) { Text("返回") }
                            Text("临时查阅 · 续读仍在第 ${state.resumePage} 页", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                            if (!state.toolsOnly) TextButton(enabled = canContinue, onClick = ::continueHere) { Text("从这里继续读") }
                        }
                    }
                } else if (dirty && !temporary) {
                    Surface(Modifier.align(Alignment.TopCenter).safeDrawingPadding()) {
                        Row(Modifier.fillMaxWidth().padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text("副本有未保存修改", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                            TextButton(enabled = !saving, onClick = { save() }) { Text("保存副本") }
                        }
                    }
                }
            }
            draft?.let { d ->
                Box(Modifier.align(Alignment.BottomCenter).safeDrawingPadding().imePadding()) {
                    key(d.id,d.selection.start,d.selection.page) {
                        AnnotationEditor(d,input,{input=it},saving,{if(inputDirty) confirmCancelInput=true else clear()},{finishInput()})
                    }
                }
            }
        }
        SnackbarHost(snack,Modifier.align(Alignment.BottomCenter).safeDrawingPadding()
            .padding(bottom = if (chrome.bars || searchOrigin != null) 112.dp else 12.dp))
        if (chrome.navigation && tool.isEmpty()) {
            val saved = bookmarks.toHashSet()
            val pages = work.previous.mapIndexedNotNull { index, old ->
                (index + 1).takeIf { old in saved || index + 1 in work.stagedBookmarks }
            }
            ReaderPages(book, file, library, page, pages, protectedSession, session, { tool = "page" }, ui::close,
                { jump(it); ui.close() }, ::toggleBookmark, { url = it })
        }
    }
    if (palette) selected?.let { s ->
        InkPicker(activeMark?.let { InkColors.overlay(it.color,it.body!=null) } ?: recent, { palette=false }) { color ->
            palette=false; stage(s,null,activeMark,color)
        }
    }
    editor?.let { note ->
        NoteEditor(book,library,note) { editor=null; refreshNotes++ }
    }
    val browsing = reference != null || searchOrigin != null || discussionOrigin != null
    val canArrange = permissions?.annotate == true && !book.encrypted && !book.readOnlyOriginal && !browsing && !saving
    // A tools-only visit must never become a normal reading session on sheet dismissal.
    LaunchedEffect(firstPaint, permissions, state.openingTool, status) {
        if (!state.openingTool || !firstPaint) return@LaunchedEffect
        if (permissions == null && status == null && state.initialTool != "file") return@LaunchedEffect
        state.openingTool = false
        tool = when {
            state.initialTool == "workshop" && canArrange -> "workshop"
            state.initialTool == "tools" && !book.encrypted -> "tools"
            state.initialTool == "convert" && !book.encrypted -> "convert"
            state.initialTool == "file" -> "file"
            else -> { status = "此文档不允许改写或已带数字签名"; "" }
        }
    }
    LaunchedEffect(state.openingTool, tool, status, saving, dirty, browsing) {
        if (state.toolsOnly && !state.openingTool && tool.isEmpty() && status == null && !saving && !dirty && !browsing)
            back()
    }
    fun dismissTool() {
        tool = if (state.initialTool == "tools") "tools" else ""
    }
    when(tool){
        "tools" -> UiSheet("文档工具", { tool = "" }, dismissible = !saving) {
            val version = when {
                book.encrypted -> "受保护"
                book.readOnlyOriginal -> "只读原件"
                dirty -> "有未保存的修改"
                book.revision > 0 -> "已保存副本"
                else -> "导入原件"
            }
            PdfDocumentRow(book, "$version · ${book.pages} 页")
            UiActionRow(R.drawable.lc_file_pen_line, "文件批注", "${annotations.count { it.kind != "reply" }} 条", chevron = true) {
                markCandidates = null
                tool = "marks"
            }
            UiActionRow(R.drawable.lc_folders, "页面整理", chevron = true, enabled = canArrange) {
                tool = "workshop"
            }
            HorizontalDivider()
            UiActionRow(R.drawable.lc_arrow_up_right, "分享或导出", chevron = true) { tool = "file" }
            if (!book.encrypted) UiActionRow(R.drawable.lc_file_code, "格式转换", "图片、TXT、MD", chevron = true) {
                tool = "convert"
            }
        }
        "settings" -> UiSheet("PDF 阅读设置", { tool = ""; ui.touch() }, done = true) {
            var mode by remember(pdf) {
                val at = pdf?.captureViewport()
                mutableIntStateOf(when { at?.fitWidth == true -> 0; at?.fitWholePage == true -> 1; else -> 2 })
            }
            Text("页面适配", Modifier.padding(vertical = 10.dp), style = MaterialTheme.typography.labelLarge)
            UiSegments(listOf("适合宽度", "整页", "自由缩放"), mode) { index ->
                mode = index
                when (index) {
                    0 -> pdf?.fit()
                    1 -> pdf?.fitPage()
                    else -> pdf?.let { view ->
                        view.captureViewport()?.let { view.restoreViewport(it.copy(fitWholePage = false, fitWidth = false,
                            zoom = if (it.fitWidth || it.fitWholePage) 1.5 else it.zoom)) }
                    }
                }
            }
            UiActionRow(R.drawable.lc_settings_2, "手动裁边", if (crop == PdfRegion.FULL) "未裁边" else "已裁边", true) {
                tool = "crop"
            }
            HorizontalDivider()
            PaperOptions(pdf = true)
        }
        "notes" -> BookNotes(book,library,onReference={ note ->
            tool=""; refreshNotes++
            if (reference == null) {
                state.resumePage=page
                state.referenceOrigin=pdf?.captureViewport()?.let { crop to it }
            }
            state.resolvedReference = null
            ui.motion()
            referenceRequest++
            reference=note
        },onClose={tool="";refreshNotes++})
        "search" -> SearchTools(session, book.name, state.searchTerm, searchIndex, {
            if (it != state.searchTerm && searchOrigin != null) endSearch()
            state.searchTerm = it
        }, { tool = "" }) { hits, index ->
            tool = ""
            searchHits = hits
            locateSearch(index)
        }
        "crop" -> ReaderCropDialog(crop,onClose={tool="settings"},onApply={crop=it;tool="settings"})
        "marks" -> ReviewMarks(annotations.filter { it.kind!="reply" && (markCandidates==null || it.id in markCandidates.orEmpty()) },{dismissTool();markCandidates=null},{ m ->
            markCandidates=null
            locateMark(m)
        },{canEditPdf && work.editable(it)},work::update)
        "workshop" -> {
            LaunchedEffect(file) {try { if(workshopInput==null) workshopInput=work.workshopInput(page) } catch(e:CancellationException){throw e}catch(e:Exception){status=e.localizedMessage;dismissTool()} }
            workshopInput?.let { inputFile -> WorkshopDialog(inputFile,book,page,library,{workshopInput=null;dismissTool()},{result,map ->
                page=work.restage(inputFile,result,map,page)
                history.remapReturnPage(map)
                state.returnPage = history.returnPage
                state.viewport=null; parsed=null;preview=null;clear();workshopInput=null;tool=""
            },{status=it},{workshopLeave=it}) }
        }
        "file", "convert" -> FileTools(library, book.copy(pages = work.saved.pages),
            onDismiss = ::dismissTool, edited = work.saved.file,
            preferSaved = work.saved.revision > 0L || work.needsLocalEmbedding,
            prepareSaved = work::savedForDelivery, convert = tool == "convert",
            dirty = dirty && !browsing, saving = saving, saveForOutput = { action ->
                save { state.resumeOutput = action }
            }, resume = state.resumeOutput, consumed = { state.resumeOutput = null })
        "page" -> { var input by remember { mutableStateOf("") };val target=input.trim().toIntOrNull()
            AlertDialog(onDismissRequest={tool=""},title={Text("跳到指定页")},text={OutlinedTextField(input,{input=it},label={Text("页码（1 至 ${book.pages}）")},singleLine=true,keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Number))},confirmButton={TextButton(enabled=target!=null && target in 1..book.pages,onClick={target?.let(::jump);ui.close();tool=""}){Text("跳转")}},dismissButton={TextButton(onClick={tool=""}){Text("取消")}})
        }
    }
    url?.let { target -> AlertDialog(onDismissRequest={url=null},title={Text("打开外部网站？")},text={Text(target)},confirmButton={TextButton(onClick={url=null;try {val uri=Uri.parse(target);require(uri.scheme?.lowercase() in setOf("http","https") && !uri.host.isNullOrBlank() && uri.userInfo==null);ctx.startActivity(Intent(Intent.ACTION_VIEW,uri).addCategory(Intent.CATEGORY_BROWSABLE))}catch(_:Exception){status="无法打开此链接"}}){Text("打开")}},dismissButton={TextButton(onClick={url=null}){Text("取消")}}) }
    if(confirmCancelInput) AlertDialog(onDismissRequest={confirmCancelInput=false},title={Text("放弃正在输入的批注？")},confirmButton={TextButton(onClick={confirmCancelInput=false;clear()}){Text("放弃输入")}},dismissButton={TextButton(onClick={confirmCancelInput=false}){Text("继续编辑")}})
    afterLeave?.let { next -> AlertDialog(onDismissRequest={afterLeave=null;leaveCancelled()}, title={Text("这份文档有未保存的修改")},text={Text("保存到阅构，不会改写源 PDF。")}, confirmButton={TextButton(onClick={afterLeave=null;val apply=workshopLeave;if(apply==null) save(next) else apply { save(next) }}){Text("保存并离开")}},dismissButton={Row { TextButton(onClick={afterLeave=null;snack.currentSnackbarData?.dismiss();clear();state.viewModelScope.launch { state.flush(); next() }}){Text("放弃修改")};TextButton(onClick={afterLeave=null;leaveCancelled()}){Text("继续阅读")} }}) }
    status?.let { AlertDialog(onDismissRequest={status=null},text={Text(it)},confirmButton={TextButton(onClick={status=null}){Text("知道了")}}) }
}

private fun PersonalNote.selection(content: ContentPage): ContentSelection? {
    if (content.page != page) return null
    val selection = content.select(start ?: return null, end ?: return null) ?: return null
    return selection.takeIf { it.text == quote && it.rects.isNotEmpty() }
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
        Row(verticalAlignment=Alignment.CenterVertically) {
            Text("第 ${draft.selection.page} 页 · ${draft.selection.text}",Modifier.weight(1f),maxLines=1,overflow=TextOverflow.Ellipsis,style=MaterialTheme.typography.labelMedium)
            TextButton(onClick=cancel,enabled=!saving){Text("取消")}
            TextButton(onClick={ime?.hide();save()},enabled=!saving && value.isNotBlank()){Text("完成")}
        }
        OutlinedTextField(value,change,Modifier.fillMaxWidth().focusRequester(focus),label={Text("批注内容")},maxLines=3,enabled=!saving)
    } };LaunchedEffect(Unit){focus.requestFocus();ime?.show()}
}
