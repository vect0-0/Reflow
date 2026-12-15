package cn.yuegou.app

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import cn.yuegou.storage.Book
import java.text.Collator
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue

internal enum class ShelfSort(val label: String) { RECENT("最近阅读"), NAME_ASC("名称 ↑"), NAME_DESC("名称 ↓"), MODIFIED("修改时间"), ADDED("最近加入") }
internal enum class ShelfSection(val label: String) { RECENT("全部"), ALL("未分类"), STARS("收藏") }
internal class ShelfModel(private val state: SavedStateHandle) : ViewModel() {
    val section = state.getStateFlow("section", ShelfSection.RECENT)
    private val searches = List(3) { kotlinx.coroutines.flow.MutableStateFlow("") }
    var tab by androidx.compose.runtime.mutableIntStateOf(0)
    var topicId by androidx.compose.runtime.mutableStateOf<String?>(null)
    var topicNotes by androidx.compose.runtime.mutableStateOf(false)
    var searchOpen by androidx.compose.runtime.mutableStateOf(emptySet<Int>())
    var noteTopic by androidx.compose.runtime.mutableStateOf<String?>(null)
    var noteBook by androidx.compose.runtime.mutableStateOf<String?>(null)
    var noteKind by androidx.compose.runtime.mutableIntStateOf(0)
    val query get() = searches[tab]
    fun search(value: String) { searches[tab].value = value }
    fun visit(section: ShelfSection) { state["section"] = section }
    fun back() = visit(ShelfSection.RECENT)
}

internal fun visibleBooks(books: List<Book>, recent: List<Book>, section: ShelfSection,
    favorites: Set<String>, term: String, matches: Set<String>, sort: ShelfSort): List<Book> =
    books.filter {
        when {
            section == ShelfSection.STARS && it.id !in favorites -> false
            section == ShelfSection.ALL && it.topicIds.isNotEmpty() -> false
            term.isEmpty() -> section != ShelfSection.RECENT || sort != ShelfSort.RECENT || it !in recent
            else -> it.name.contains(term, true) || it.topicIds.any(matches::contains) ||
                it.sources.any { source -> source.name.contains(term, true) }
        }
    }

internal fun orderDocuments(rows: List<Book>, sort: ShelfSort): List<Book> {
    val collator = Collator.getInstance().apply { strength = Collator.SECONDARY }
    val name = Comparator<Book> { a, b -> collator.compare(a.name, b.name) }.thenBy { it.id }
    return when (sort) {
        ShelfSort.RECENT -> rows
        ShelfSort.ADDED -> rows.sortedByDescending { it.added }
        ShelfSort.NAME_ASC -> rows.sortedWith(name)
        ShelfSort.NAME_DESC -> rows.sortedWith(name.reversed())
        ShelfSort.MODIFIED -> rows.sortedWith(compareByDescending<Book> { it.modifiedAt }.then(name))
    }
}
