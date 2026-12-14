package cn.yuegou.app

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import cn.yuegou.engine.*

internal fun NativeMark.anchor(content: ContentPage): ContentSelection? {
    if (kind !in setOf("highlight","discussion") || page != content.page) return null
    return content.selectionUnder(rects)
}

internal fun reviewPages(marks: List<NativeMark>): Map<Int, List<NativeMark>> = marks
    .filterNot { it.kind == "reply" }
    .sortedWith(compareBy({ it.page }, { m -> m.rects.minOfOrNull { it.top } ?: Float.MAX_VALUE },
        { m -> m.rects.minWithOrNull(compareBy({ it.top }, { it.left }))?.left ?: Float.MAX_VALUE }, { it.id }))
    .groupBy { it.page }

internal fun reviewReplyCounts(roots: List<NativeMark>, replies: List<NativeMark>): Map<String, Int> {
    val children = replies.groupBy { it.parentId }
    return roots.associate { root ->
        val pending = ArrayDeque<String>().apply { add(root.id) }
        val seen = mutableSetOf(root.id)
        while (pending.isNotEmpty()) {
            children[pending.removeFirst()].orEmpty().forEach { if (seen.add(it.id)) pending.addLast(it.id) }
        }
        root.id to seen.size - 1
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable internal fun ReviewMarks(marks: List<NativeMark>, close: () -> Unit, jump: (NativeMark) -> Unit,
    editable: (NativeMark) -> Boolean, update: (NativeMark, NativeMark?) -> Unit, replies: List<NativeMark> = emptyList()) {
    var removing by remember { mutableStateOf<NativeMark?>(null) }
    val pages = remember(marks) { reviewPages(marks) }
    val counts = remember(marks, replies) { reviewReplyCounts(marks, replies) }
    Dialog(onDismissRequest = close) {
        Surface(shape = MaterialTheme.shapes.large) {
            Column(Modifier.fillMaxWidth().heightIn(max = 660.dp).padding(horizontal = 16.dp, vertical = 8.dp)) {
                Text("全部批注", Modifier.padding(top = 6.dp), style = MaterialTheme.typography.headlineSmall)
                if (marks.isEmpty()) Text("暂无批注", Modifier.padding(vertical = 16.dp))
                else Text("${marks.size} 条批注 · 分布在 ${pages.size} 页", Modifier.padding(vertical = 6.dp),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                LazyColumn(Modifier.weight(1f, false)) {
                    pages.forEach { (page, entries) ->
                        stickyHeader(key = "page:$page") {
                            Surface(color = MaterialTheme.colorScheme.surfaceVariant) {
                                Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Text(reviewPageLabel(page), Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleMedium)
                                    Text("${entries.size} 条批注", style = MaterialTheme.typography.labelMedium)
                                }
                            }
                        }
                        items(entries, key = { "mark:${it.id}" }) { mark ->
                            val kind = when(mark.kind) { "note" -> "整页批注"; "ink" -> "手绘笔迹"; "discussion" -> "选文评论"; else -> "高亮" }
                            Column(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable { jump(mark) }.padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text("第 ${mark.page} 页 · $kind", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                                mark.quote?.takeIf(String::isNotBlank)?.let { Text(it, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium) }
                                mark.body?.takeIf(String::isNotBlank)?.let { Text(it, maxLines = 3, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium) }
                                if (mark.isThread()) Text("${mark.byline()} · ${counts[mark.id] ?: 0} 条回复", style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            if (mark.locked) Text("此批注已锁定", style = MaterialTheme.typography.bodySmall)
                            if (editable(mark) && !mark.isThread()) TextButton(onClick = { removing = mark }) { Text("删除") }
                            HorizontalDivider()
                        }
                    }
                }
                TextButton(onClick = close, modifier = Modifier.align(Alignment.End)) { Text("关闭") }
            }
        }
    }
    removing?.let { mark -> AlertDialog(onDismissRequest={removing=null}, title={Text("删除这条批注？")},
        confirmButton={TextButton(enabled=mark in marks && editable(mark),onClick={if (mark in marks && editable(mark)) update(mark,null);removing=null}){Text("确认删除")}},dismissButton={TextButton(onClick={removing=null}){Text("取消")}}) }
}
