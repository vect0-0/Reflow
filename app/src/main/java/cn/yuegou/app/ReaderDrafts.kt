package cn.yuegou.app

import cn.yuegou.engine.ContentSelection
import cn.yuegou.storage.TextAnnotation

/** Offset ranges are half-open. An adjacent range is not an intersection. */
internal fun intersectingMarks(selection: ContentSelection, marks: List<TextAnnotation>) = marks.filter {
    it.page == selection.page && it.start < selection.end && selection.start < it.end
}
