package cn.yuegou.app

import android.content.Context
import androidx.compose.runtime.*
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cn.yuegou.engine.*
import cn.yuegou.storage.*
import kotlinx.coroutines.*

internal data class Draft(val selection: ContentSelection, val id: String? = null, val body: String = "")

/** Back-stack entry owns edits. Neither document content nor draft strings enter a Bundle. */
internal class PdfReadingState(private val library: Library, private val book: Book, initial: PersonalNote?) : ViewModel() {
    var workspace by mutableStateOf<PdfWorkspace?>(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    val reference = mutableStateOf(initial)
    val editor = mutableStateOf<PersonalNote?>(null)
    val searchOrigin = mutableStateOf<Pair<PdfRegion, ReaderViewport>?>(null)
    var referenceOrigin: Pair<PdfRegion, ReaderViewport>? = null
    var resumePage = book.page
    val ui = ReaderUi()
    val workshopInput = mutableStateOf<WorkshopDraft?>(null)
    val draft = mutableStateOf<Draft?>(null)
    val input = mutableStateOf("")
    val threadId = mutableStateOf<String?>(null)
    val replyText = mutableStateOf("")
    val editMessage = mutableStateOf<NativeMark?>(null)
    val editValue = mutableStateOf("")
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
    private val id = book.id
    private var opened = false
    private var pending: Job? = null

    private var opening = false
    fun open(context: Context) {
        if (opening) return
        opening = true
        viewModelScope.launch {
            try { workspace = PdfWorkspace.open(context.applicationContext, book) }
            catch (cancel: CancellationException) { throw cancel }
            catch (failure: Exception) { error = failure.localizedMessage ?: "打开工作版本失败" }
        }
    }

    fun progress() {
        val work = workspace ?: return
        if (!painted || saving.value || work.source.readOnlyOriginal || reference.value != null || searchOrigin.value != null) return
        val position = work.previous.getOrNull(page.intValue - 1) ?: return
        val last = pending
        pending = viewModelScope.launch {
            last?.cancelAndJoin()
            try {
                if (!opened) {
                    withContext(Dispatchers.IO) { library.markOpened(id) }
                    opened = true
                }
                delay(160)
                withContext(Dispatchers.IO) { library.progress(id, position) }
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { status.value = "阅读进度未保存" }
        }
    }

    suspend fun flush() { pending?.join() }
    override fun onCleared() { workspace?.close() }
}
