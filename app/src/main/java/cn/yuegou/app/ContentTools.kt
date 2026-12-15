package cn.yuegou.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import cn.yuegou.engine.*
import kotlinx.coroutines.*

@Composable
internal fun ColumnScope.SearchTools(session: PdfContentSession,onLocate: (List<ContentSelection>, Int)->Unit) {
    var query by remember(session) { mutableStateOf("") }; var submitted by remember(session) { mutableStateOf("") }
    var snippets by remember(session,submitted) { mutableStateOf(emptyList<String>()) }
    var hits by remember(session,submitted) { mutableStateOf(emptyList<ContentSelection>()) }
    var status by remember(session,submitted) { mutableStateOf("") }
    LaunchedEffect(session,submitted) {
        if(submitted.isBlank()) return@LaunchedEffect
        status="搜索中…"
        try {
            val scope = this
            val result = session.search(submitted) { partial, count ->
                scope.launch {
                    snippets = partial.snippets
                    hits = partial.hits
                    status = "已搜索 $count 页 · ${hits.size} 处，结果尚未完整"
                }
            }
            ensureActive()
            snippets = result.snippets
            hits = result.hits
            status = when {
                hits.size == 100 -> "显示前 100 处"
                result.failedPages > 0 -> "已读取页中找到 ${hits.size} 处"
                !result.hasText -> "未找到可搜索的文字层；扫描页不支持 OCR，可继续原页阅读。"
                else -> "找到 ${hits.size} 处"
            } + if (result.failedPages > 0) "；跳过 ${result.failedPages} 个无法读取的页面" else ""
        } catch(e: CancellationException){throw e} catch(e: Exception){status="搜索失败：${e.localizedMessage.orEmpty()}"}
    }
    OutlinedTextField(query,{query=it; submitted=""},label={Text("中文或其他文字")},singleLine=true)
    TextButton(onClick={submitted=query.trim()},enabled=query.isNotBlank()){Text("搜索全文")};Text(status)
    LazyColumn(Modifier.weight(1f,false)) {items(hits.size){i -> val s=hits[i]; TextButton(onClick={onLocate(hits,i)}){Text("第 ${s.page} 页 · ${snippets.getOrNull(i) ?: s.text}")}}}
}
