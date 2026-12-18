package cn.yuegou.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.Alignment
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import cn.yuegou.engine.*
import kotlinx.coroutines.*

@Composable
internal fun SearchTools(session: PdfContentSession, title: String, term: String, selected: Int,
                         change: (String) -> Unit, close: () -> Unit, onLocate: (List<ContentSelection>, Int) -> Unit) {
    val submitted = term.trim()
    val focus = remember { FocusRequester() }
    val manager = LocalFocusManager.current
    BackHandler(onBack = close)
    val config = LocalConfiguration.current
    LaunchedEffect(Unit) {
        if (config.screenHeightDp >= 320 + 200 * config.fontScale.coerceAtLeast(1f)) focus.requestFocus()
    }
    var snippets by remember(session,submitted) { mutableStateOf(emptyList<String>()) }
    var hits by remember(session,submitted) { mutableStateOf(emptyList<ContentSelection>()) }
    var status by remember(session,submitted) { mutableStateOf("") }
    LaunchedEffect(session,submitted) {
        if(submitted.isBlank()) return@LaunchedEffect
        status = "搜索中…"
        delay(200)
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
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
            Row(Modifier.fillMaxWidth().padding(start = 16.dp, top = 8.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(term, change, Modifier.weight(1f).focusRequester(focus),
                    singleLine = true, placeholder = { Text("书内搜索") },
                    leadingIcon = { Glyph(R.drawable.lc_search) },
                    trailingIcon = {
                        if (term.isNotEmpty()) ReaderIcon(R.drawable.lc_x, "清除搜索", { change("") })
                    },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { manager.clearFocus() }))
                TextButton(close) { Text("取消") }
            }
            Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(status, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary)
                Text(title, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    textAlign = androidx.compose.ui.text.style.TextAlign.End,
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            HorizontalDivider()
            val rows = remember(hits) { hits.groupingBy { it.page }.eachCount() }
            key(submitted) {
                LazyColumn {
                    items(hits.size) { i ->
                        val hit = hits[i]
                        val occurrence = if (rows[hit.page] == 1) "" else
                            "  ·  第 ${i - hits.indexOfFirst { it.page == hit.page } + 1} 处"
                        Column(Modifier.fillMaxWidth().background(if (selected == i) MaterialTheme.colorScheme.secondaryContainer
                            else MaterialTheme.colorScheme.surface).clickable { onLocate(hits,i) }.padding(16.dp)) {
                            Text("第 ${hit.page} 页$occurrence", style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary)
                            val context = snippets.getOrNull(i) ?: hit.text
                            val highlight = MaterialTheme.colorScheme.tertiary.copy(alpha = .24f)
                            Text(buildAnnotatedString {
                                append(context)
                                if (submitted.isNotEmpty()) {
                                    var from = context.indexOf(submitted, ignoreCase = true)
                                    while (from >= 0) {
                                        addStyle(SpanStyle(background = highlight), from, from + submitted.length)
                                        from = context.indexOf(submitted, from + submitted.length, true)
                                    }
                                }
                            }, Modifier.padding(top = 4.dp))
                        }
                        HorizontalDivider()
                    }
                }
            }
        }
    }
}
