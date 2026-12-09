package cn.yuegou.app

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import cn.yuegou.storage.Book
import cn.yuegou.storage.IndexedPdf
import java.text.Collator

internal enum class ShelfSort(val label: String) { RECENT("最近阅读"), NAME_ASC("名称 ↑"), NAME_DESC("名称 ↓"), MODIFIED("修改时间") }
internal enum class ShelfSection(val label: String) { RECENT("最近阅读"), ALL("全部文档"), STARS("收藏"), FOLDERS("文件夹") }
internal class ShelfModel(private val state: SavedStateHandle) : ViewModel() {
    val section = state.getStateFlow("section", ShelfSection.RECENT)
    val root = state.getStateFlow<String?>("root", null)
    val path = state.getStateFlow("path", "")
    val query = state.getStateFlow("query", "")
    val hidden = state.getStateFlow("hidden", false)
    fun search(value: String) { state["query"] = value }
    fun showHidden(value: Boolean) { state["hidden"] = value }
    fun visit(section: ShelfSection, root: String? = null, path: String = "") {
        state["section"] = section; state["root"] = root; state["path"] = path; search("")
    }
    fun back() = when {
        query.value.isNotBlank() -> search("")
        path.value.isNotEmpty() -> visit(ShelfSection.FOLDERS, root.value, path.value.substringBeforeLast('/', ""))
        root.value != null -> visit(ShelfSection.FOLDERS)
        else -> visit(ShelfSection.RECENT)
    }
}

internal data class ShelfDocument(val key: String, val book: Book?, val sources: List<IndexedPdf>, val fallbackModified: Long? = null) {
    val name get() = sources.firstOrNull()?.name ?: requireNotNull(book).name
    val modified get() = sources.mapNotNull { it.modifiedAt }.maxOrNull() ?: book?.modifiedAt ?: fallbackModified
    fun matches(term: String) = book?.name?.contains(term, true) == true || book?.sources?.any { it.name.contains(term, true) || it.id.contains(term, true) } == true || sources.any {
        it.name.contains(term, true) || "${it.rootName}/${it.folder}".contains(term, true)
    }
}

// LinkedHashMap preserves Library.list()'s successful-open order. A display name is never an identity.
internal fun shelfDocuments(books: List<Book>, sources: List<IndexedPdf>, linkedId: (IndexedPdf) -> String?, showHidden: Boolean): List<ShelfDocument> {
    val grouped = sources.filter { showHidden || !it.hidden }.groupBy { linkedId(it) ?: it.id }.toMutableMap()
    return buildList {
        for (book in books) add(ShelfDocument(book.id, book, grouped.remove(book.id).orEmpty()))
        grouped.forEach { (key, group) -> add(ShelfDocument(key, null, group)) }
    }
}
internal fun subfolders(paths: List<String>, parent: String): Map<String, Int> {
    val prefix = if (parent.isEmpty()) "" else "$parent/"
    return paths.asSequence().filter { it.startsWith(prefix) && it != parent }.map { it.removePrefix(prefix).substringBefore('/') }.filter { it.isNotEmpty() }.groupingBy { it }.eachCount()
}
internal fun orderDocuments(rows: List<ShelfDocument>, sort: ShelfSort): List<ShelfDocument> {
    val collator = Collator.getInstance().apply { strength = Collator.SECONDARY }
    val name = Comparator<ShelfDocument> { a, b -> collator.compare(a.name, b.name) }.thenBy { it.key }
    return when (sort) {
        ShelfSort.RECENT -> rows
        ShelfSort.NAME_ASC -> rows.sortedWith(name)
        ShelfSort.NAME_DESC -> rows.sortedWith(name.reversed())
        ShelfSort.MODIFIED -> rows.sortedWith(compareByDescending<ShelfDocument> { it.modified }.then(name))
    }
}
