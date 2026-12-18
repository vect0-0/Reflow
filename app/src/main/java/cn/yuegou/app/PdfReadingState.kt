package cn.yuegou.app

import android.content.Context
import androidx.compose.runtime.*
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cn.yuegou.engine.*
import cn.yuegou.storage.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal data class Draft(val selection: ContentSelection, val id: String? = null, val body: String = "")

/** Back-stack entry owns edits. Neither document content nor draft strings enter a Bundle. */
internal class PreparedPdf(val workspace: PdfWorkspace, val position: PdfPosition?)

internal class PdfReadingState(private val library: Library, private val book: Book, initial: PersonalNote?,
                               prepared: PreparedPdf? = null, val initialTool: String = "") : ViewModel() {
    val toolsOnly get() = initialTool.isNotBlank()
    var openingTool by mutableStateOf(toolsOnly)
    var searchTerm by mutableStateOf("")
    var resumeOutput by mutableStateOf<String?>(null)
    var workspace by mutableStateOf<PdfWorkspace?>(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    val reference = mutableStateOf(initial)
    var resolvedReference by mutableStateOf<String?>(null)
    var searchStartHighlight: ContentSelection? = null
    val preview = mutableStateOf<ContentSelection?>(null)
    val editor = mutableStateOf<PersonalNote?>(null)
    val searchOrigin = mutableStateOf<Pair<PdfRegion, ReaderViewport>?>(null)
    var referenceOrigin: Pair<PdfRegion, ReaderViewport>? = null
    var resumePage = book.page
    /** Jump history for this reading session (survives configuration changes). */
    val history = PdfPageNavigation()
    /** Page to return to after an ordinary jump (TOC/slider); non-null holds the reading point. */
    var returnPage by mutableStateOf<Int?>(null)
    val ui = ReaderUi()
    val workshopInput = mutableStateOf<WorkshopDraft?>(null)
    val draft = mutableStateOf<Draft?>(null)
    val input = mutableStateOf("")
    val markOrigin = mutableStateOf<Pair<PdfRegion, ReaderViewport>?>(null)
    val located = mutableStateOf<NativeMark?>(null)
    val searchHits = mutableStateOf(emptyList<ContentSelection>())
    val searchIndex = mutableIntStateOf(-1)
    val selected = mutableStateOf<ContentSelection?>(null)
    val parsed = mutableStateOf<ContentPage?>(null)
    val activeMark = mutableStateOf<NativeMark?>(null)
    val saving = mutableStateOf(false)
    val crop = mutableStateOf(PdfRegion.FULL)
    val tool = mutableStateOf("")
    val status = mutableStateOf<String?>(null)
    val page = mutableIntStateOf(initial?.page?.takeIf { !book.readOnlyOriginal && it in 1..book.pages } ?: book.page)
    val editorViewport = mutableStateOf<ReaderViewport?>(null)
    var viewport: ReaderViewport? = null
    var painted = false
    private val writer = Mutex()
    private var delayed: Job? = null
    private var latest: Pair<Book, PdfPosition>? = null
    @Volatile private var opened = false


    private var opening = false
    init {
        if (prepared != null && prepared.workspace.source == book) {
            opening = true
            if (initial == null) prepared.position?.let(::restore)
            workspace = prepared.workspace
        }
    }
    private fun restore(position: PdfPosition) {
        crop.value = PdfRegion(position.left, position.top, position.right, position.bottom)
        viewport = position.toViewport()
        page.intValue = position.page
    }

    fun open(context: Context) {
        if (opening) return
        opening = true
        viewModelScope.launch {
            try {
                if (!book.readOnlyOriginal && reference.value == null) {
                    val position = withContext(Dispatchers.IO) { library.pdfPosition(book) }
                    position?.let(::restore)
                }
                workspace = PdfWorkspace.open(context.applicationContext, book)
            }
            catch (cancel: CancellationException) { throw cancel }
            catch (failure: Exception) { error = failure.localizedMessage ?: "打开工作版本失败" }
        }
    }

    fun progress() {
        if (toolsOnly) return
        val work = workspace ?: return
        val view = viewport ?: return
        if (!painted || saving.value || work.source.readOnlyOriginal || work.preview != null ||
            reference.value != null || searchOrigin.value != null || markOrigin.value != null ||
            editorViewport.value != null || editor.value != null || returnPage != null ||
            view.page !in 1..work.pages) return
        val current = book.copy(revision = work.saved.revision, pages = work.pages, digest = work.saved.digest.ifEmpty { book.digest })
        val position = view.toPosition(crop.value)
        if (latest == (current to position)) return
        latest = current to position
        delayed?.cancel()
        delayed = viewModelScope.launch {
            if (opened) delay(160)
            persist()
        }
    }

    private suspend fun persist() = writer.withLock {
        val entry = latest ?: return@withLock
        try {
            withContext(NonCancellable + Dispatchers.IO) {
                if (!opened) {
                    library.markOpened(entry.first)
                    opened = true
                }
                library.progress(entry.first, entry.second)
            }
            if (entry == latest) latest = null
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { status.value = "阅读进度未保存" }
    }

    suspend fun flush() {
        delayed?.cancelAndJoin()
        persist()
    }

    override fun onCleared() { workspace?.close() }
}

internal fun ReaderViewport.toPosition(crop: PdfRegion) = PdfPosition(page, zoom.toFloat(), x, y,
    crop.left, crop.top, crop.right, crop.bottom, when {
        fitWholePage -> "whole"
        fitWidth -> "width"
        else -> "free"
    }, gapAfterPagePx.toFloat())

internal fun PdfPosition.toViewport() = ReaderViewport(page, x, y, zoom.toDouble(),
    mode == "whole", gapAfterPagePx.toDouble(), fitWidth = mode == "width")
