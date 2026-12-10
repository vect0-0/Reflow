package cn.yuegou.storage

import android.graphics.RectF
import java.util.UUID

/** One net change. A missing before/after means insert/delete respectively. */
class AnnotationChange internal constructor(val before: TextAnnotation?, val after: TextAnnotation?) {
    internal val key = requireNotNull(before ?: after).id
    internal fun snapshot() = AnnotationChange(before?.snapshot(), after?.snapshot())
}

// RectF is mutable. Neither callers nor a subsequent edit may change a captured baseline or batch.
private fun TextAnnotation.snapshot() = copy(rects = rects.map { RectF(it) })

/** In-memory, single-owner session for ONE book. Reads only the requested persisted page;
 * never caches unmodified rows. clear() discards changes; commit itself does not alter this session. */
class AnnotationEditSession {
    private val changes = linkedMapOf<String, AnnotationChange>()
    val isDirty: Boolean get() = changes.isNotEmpty()
    fun clear() = changes.clear()
    fun diff(): List<AnnotationChange> = changes.values.map { it.snapshot() }

    fun page(page: Int, persisted: List<TextAnnotation>): List<TextAnnotation> = buildList {
        addAll(persisted.filter { it.page == page && it.id !in changes })
        changes.values.forEach { change -> change.after?.takeIf { it.page == page }?.let { add(it.snapshot()) } }
    }.sortedWith(compareBy({ it.createdAt }, { it.id }))

    fun add(page: Int, start: Int, end: Int, quote: String, rects: List<RectF>, body: String? = null, color: Int? = null,
            author: String? = null, parentId: String? = null): TextAnnotation {
        val now = System.currentTimeMillis()
        val kind = when { parentId != null -> "reply"; body == null -> "highlight"; else -> "discussion" }
        require(kind == "highlight" || !body.isNullOrBlank())
        val item = TextAnnotation(UUID.randomUUID().toString(), page, start, end, quote, rects, body, now, now, color, kind, author, parentId)
        changes[item.id] = AnnotationChange(null, item.snapshot())
        return item
    }

    fun setColor(item: TextAnnotation, color: Int?) = edit(item) { it.copy(color = color) }
    fun setBody(item: TextAnnotation, body: String?) = edit(item) {
        require(it.kind in setOf("discussion", "note", "reply") && !body.isNullOrBlank()) { "高亮与讨论分别保存" }
        it.copy(body = body)
    }
    fun remove(item: TextAnnotation) = edit(item) { null }

    private fun edit(item: TextAnnotation, transform: (TextAnnotation) -> TextAnnotation?) {
        val pending = changes[item.id]
        val original = if (pending == null) item.snapshot() else pending.before
        val current = if (pending == null) original!! else pending.after ?: return
        val next = transform(current)
        if (current == next) return
        // Only body/color are editable: timestamps are metadata, not user-visible differences.
        if (next == null && original == null || next != null && original != null && next.body == original.body && next.color == original.color) {
            changes.remove(item.id)
        } else {
            changes[item.id] = AnnotationChange(original, next?.copy(updatedAt = System.currentTimeMillis()))
        }
    }
}
