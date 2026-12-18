package cn.yuegou.app

import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cn.yuegou.engine.TextDocument
import cn.yuegou.engine.TextLocation
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel

/** One scan per query. The outer reference and its viewport survive query replacement. */
internal class TextSearch(val start: TextLocation, val outer: TextLocation?, val query: String = "") {
    val hits = mutableStateListOf<TextLocation>()
    var selected by mutableStateOf<Int?>(null)
    var editing by mutableStateOf(true)
    var complete by mutableStateOf(false)
    var failed by mutableStateOf(false)
    var limited by mutableStateOf(false)
    var scanned by mutableIntStateOf(0)
    private val next = Channel<Unit>(1)

    fun more() {
        if (limited) {
            limited = false
            next.trySend(Unit)
        }
    }

    suspend fun scan(s: ReadingText) {
        delay(80)
        withContext(Dispatchers.IO) {
            val job = currentCoroutineContext()
            s.source.cursor().use { cursor ->
                val document = TextDocument(cursor.size) { page ->
                    job.ensureActive()
                    if (page % 4096 == 0 || page == 2) scanned = page - 1
                    cursor[page].project(s.book.format)
                }
                val results = ArrayList<TextLocation>(100)
                var count = 0
                suspend fun publish(done: Boolean = false, more: Boolean = false) {
                    withContext(Dispatchers.Main) {
                        if (s.search !== this@TextSearch) throw CancellationException()
                        hits.addAll(results)
                        results.clear()
                        limited = more
                        complete = done
                    }
                }
                // Suspension retains the KMP cursor even for matches spanning multiple blocks.
                for (hit in document.matches(query) { job.ensureActive() }) {
                    if (count > 0 && count % 1000 == 0) {
                        publish(more = true)
                        next.receive()
                    }
                    results.add(hit)
                    count++
                    if (count <= 10 || count % 100 == 0) publish()
                }
                runInterruptible { cursor.awaitComplete() }
                publish(done = true)
            }
        }
    }
}

@Composable
internal fun BoxScope.SearchText(s: ReadingText, search: TextSearch) {
    val focus = LocalFocusManager.current
    val index = search.selected
    if (!search.editing && index != null) {
        Surface(Modifier.align(Alignment.BottomCenter).imePadding(), tonalElevation = 4.dp) {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                if (search.failed) RetryScan(s, search)
                else if (!search.complete) Text("部分结果", style = MaterialTheme.typography.bodySmall)
                SearchPosition(
                    query = search.query, index = index, total = search.hits.size,
                    previous = { s.pickHit(index - 1) }, next = { s.pickHit(index + 1) },
                    edit = { search.editing = true }, close = s::endSearch,
                    backLabel = "回到第 ${search.start.page} 段", resume = s::resume, canResume = s.canResume,
                    more = if (search.limited && index == search.hits.lastIndex) search::more else null
                )
            }
        }
        return
    }

    val config = LocalConfiguration.current
    val requester = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        if (config.screenHeightDp >= 520 && config.fontScale <= 1.5f) requester.requestFocus()
    }
    Surface(Modifier.fillMaxSize().imePadding()) {
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(value = search.query, onValueChange = s::changeQuery,
                    placeholder = { Text("书内搜索") }, maxLines = 2,
                    leadingIcon = { Glyph(R.drawable.lc_search) },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
                    trailingIcon = if (search.query.isEmpty()) null else {
                        { Action(R.drawable.lc_x, "清除搜索") { s.changeQuery("") } }
                    },
                    modifier = Modifier.weight(1f).focusRequester(requester))
                TextButton(onClick = s::endSearch) { Text("关闭") }
            }
            if (search.query.isNotEmpty()) {
                if (search.failed) RetryScan(s, search)
                else Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(when {
                    search.complete && search.hits.isEmpty() -> "无匹配"
                    search.complete -> "找到 ${search.hits.size} 处"
                    search.hits.isEmpty() -> "搜索中"
                    else -> "${search.hits.size} 处 · 部分结果"
                } + if (!search.complete && search.scanned > 0) " · 已扫描至第 ${search.scanned} 段" else "",
                    style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    Text(s.book.name, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f, fill = false),
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                HorizontalDivider()
                key(search) {
                    LazyColumn(Modifier.weight(1f, fill = false)) {
                        items(search.hits.size) { index ->
                            val hit = search.hits[index]
                            SearchContext(s, hit, index, search.selected == index) {
                                focus.clearFocus()
                                s.pickHit(index)
                            }
                        }
                        if (search.limited) item {
                            TextButton(onClick = search::more) { Text("更多结果") }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RetryScan(s: ReadingText, search: TextSearch) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(if (search.hits.isEmpty()) "搜索失败" else "搜索中断，结果不完整",
            style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f, fill = false))
        TextButton(onClick = { s.changeQuery(search.query) }) { Text("重试") }
    }
}

@Composable
private fun SearchContext(s: ReadingText, hit: TextLocation, index: Int, selected: Boolean, select: () -> Unit) {
    val source by produceState(s.pages.cached(hit.page)?.line, hit) {
        if (value == null) s.attempt { value = withContext(Dispatchers.IO) { s.document?.get(hit.page) } }
    }
    val line = source
    val highlight = if (LocalReadAppearance.current.theme.dark) Color(0xff634d22) else Color(0xffffe39b)
    val text = buildAnnotatedString {
        if (line != null) {
            val start = line.display(hit.start)
            val end = if (hit.endPage == hit.page) line.display(hit.end) else line.text.length
            val left = (start - 12).coerceAtLeast(0)
            val right = minOf(line.text.length, start + 72)
            val prefix = length
            append(line.text.substring(left, right))
            addStyle(SpanStyle(background = highlight), prefix + start - left, prefix + minOf(end,right) - left)
        }
    }
    Column(Modifier.fillMaxWidth()
        .background(if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent)
        .clickable(onClick = select)
        .semantics { contentDescription = "第 ${hit.page} 段，第 ${index + 1} 处" }
        .heightIn(min = 48.dp).padding(horizontal = 20.dp, vertical = 14.dp)) {
        Text("第 ${hit.page} 段 · 第 ${index+1} 处", color = MaterialTheme.colorScheme.primary,
            style = MaterialTheme.typography.labelMedium)
        Spacer(Modifier.height(5.dp))
        Text(text, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
    HorizontalDivider()
}
