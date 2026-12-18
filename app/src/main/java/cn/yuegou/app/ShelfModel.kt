package cn.yuegou.app

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import cn.yuegou.storage.Book
import cn.yuegou.storage.PersonalNote
import java.text.Collator
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue

internal enum class ShelfSort(val label: String) { RECENT("最近阅读"), ADDED("最近加入"), MODIFIED("修改时间"), NAME_ASC("名称升序"), NAME_DESC("名称降序") }
internal enum class ShelfSection(val label: String) { RECENT("全部"), ALL("未分类"), STARS("收藏") }
internal enum class NoteKind(val label: String) { ALL("全部类型"), NOTE("个人笔记"), HIGHLIGHT("仅高亮") }

internal data class NoteFilter(
    val topicId: String? = null,
    val bookId: String? = null,
    val kind: NoteKind = NoteKind.ALL
) {
    fun accepts(book: Book, note: PersonalNote) =
        (topicId == null || topicId in book.topicIds) && (bookId == null || bookId == book.id) &&
            (kind == NoteKind.ALL || note.highlight == (kind == NoteKind.HIGHLIGHT))

    fun source(topicName: String?, bookName: String?): String? = when {
        topicId != null -> "分类 · " + (topicName ?: "已移除")
        bookId != null -> "资料 · " + (bookName ?: "已移除")
        else -> null
    }

    fun range(topicName: String?, bookName: String?, term: String) = listOfNotNull(
        source(topicName, bookName), kind.label.takeIf { kind != NoteKind.ALL },
        term.takeIf(String::isNotEmpty)?.let { "搜索：" + it }
    ).joinToString(" / ").ifEmpty { "所有笔记" }
}

// The IME size is not available before its first appearance. Reserve a keyboard,
// a single-line field, filter row and at least the start of the first result.
internal fun canFocusShelfSearch(heightDp: Int, frontDp: Int, fontScale: Float): Boolean =
    heightDp - frontDp >= maxOf(280f, heightDp * .4f) + 180f * fontScale.coerceAtLeast(1f)

internal class ShelfModel(private val state: SavedStateHandle) : ViewModel() {
    val section = state.getStateFlow("section", ShelfSection.RECENT)
    private val searches = List(3) { kotlinx.coroutines.flow.MutableStateFlow("") }
    var tab by androidx.compose.runtime.mutableIntStateOf(0)
    var topicId by androidx.compose.runtime.mutableStateOf<String?>(null)
    var topicNotes by androidx.compose.runtime.mutableStateOf(false)
    var searchOpen by androidx.compose.runtime.mutableStateOf(emptySet<Int>())
    var noteFilter by androidx.compose.runtime.mutableStateOf(NoteFilter())
    var groupByBook by androidx.compose.runtime.mutableStateOf(false)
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
