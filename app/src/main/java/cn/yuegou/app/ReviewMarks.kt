package cn.yuegou.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import cn.yuegou.engine.*

internal fun NativeMark.anchor(content: ContentPage): ContentSelection? {
    if (kind !in setOf("highlight","discussion") || page != content.page) return null
    return content.selectionUnder(rects)
}

@Composable internal fun ReviewMarks(marks: List<NativeMark>, close: () -> Unit, jump: (NativeMark) -> Unit,
    editable: (NativeMark) -> Boolean, update: (NativeMark, NativeMark?) -> Unit) {
    var removing by remember { mutableStateOf<NativeMark?>(null) }
    Dialog(onDismissRequest=close) { Surface(shape=MaterialTheme.shapes.large) {
        Column(Modifier.fillMaxWidth().heightIn(max=580.dp).padding(16.dp)) {
            Text("全部批注",style=MaterialTheme.typography.titleLarge)
            if(marks.isEmpty()) Text("暂无批注",Modifier.padding(12.dp))
            LazyColumn(Modifier.weight(1f,false)) { items(marks.sortedBy { it.page }, key={ it.id }) { m ->
                val kind = when(m.kind) { "note" -> "整页批注"; "ink" -> "手绘笔迹"; "discussion" -> "选文评论"; else -> "高亮" }
                TextButton(onClick={jump(m)}) { Text("第 ${m.page} 页 · $kind ${if(m.isThread()) m.byline() else ""} ${m.body.orEmpty()}") }
                if(editable(m) && !m.isThread()) Row { TextButton(onClick={removing=m}) { Text("删除") } }
                HorizontalDivider()
            } }
            TextButton(onClick=close) { Text("关闭") }
        }
    } }
    removing?.let { mark -> AlertDialog(onDismissRequest={removing=null}, title={Text("删除这条批注？")},
        confirmButton={TextButton(onClick={update(mark,null);removing=null}){Text("确认删除")}},dismissButton={TextButton(onClick={removing=null}){Text("取消")}}) }
}
