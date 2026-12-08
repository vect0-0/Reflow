package cn.yuegou.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import cn.yuegou.engine.*
import java.io.File
import kotlinx.coroutines.*

private data class PanelPage(val page: ContentPage, val labels: List<String>, val outline: List<ContentOutline>, val permissions: ContentPermissions)
/** onLocate previews a selection; onHighlight persists it. onWeb receives only confirmed HTTP(S) URLs. */
@Composable
internal fun ContentTools(file: File, page: Int, close: () -> Unit, jump: (Int) -> Unit,
    onLocate: (ContentSelection) -> Unit, onHighlight: (ContentSelection) -> Unit, onWeb: (String) -> Unit,
    password: String = "") {
    val ctx = LocalContext.current
    var data by remember(file,page,password) { mutableStateOf<PanelPage?>(null) }
    var error by remember(file,page,password) { mutableStateOf<String?>(null) }
    var tab by remember { mutableIntStateOf(0) }
    LaunchedEffect(file,page,password,tab == 2) {
        if (tab == 2 || data != null) return@LaunchedEffect
        try { data = withContext(Dispatchers.IO) { PdfBoxContent.open(ctx,file,password).use { PanelPage(it.page(page),it.labels(),it.outline(),it.permissions) } } }
        catch (e: CancellationException) { throw e } catch (e: Exception) { error = "无法解析此文档：${e.localizedMessage.orEmpty()}" }
    }
    var url by remember(file) { mutableStateOf<String?>(null) }
    fun follow(t: ContentTarget?) { when(t) { is ContentTarget.Page -> jump(t.page); is ContentTarget.Web -> url = t.url; null -> Unit } }
    Dialog(onDismissRequest = close) {
        Surface(shape = MaterialTheme.shapes.medium) { Column(Modifier.fillMaxWidth().heightIn(max=620.dp).padding(12.dp)) {
            Text("文档工具",style=MaterialTheme.typography.titleLarge)
            val d = data
            if (d != null) Text("第 $page 页 · 页标签 ${d.labels[page-1]}")
            TabRow(tab) { listOf("目录","链接","搜索","选取").forEachIndexed { i,s -> Tab(selected=i==tab,onClick={tab=i},text={Text(s)}) } }
            if (tab == 2) {
                if (d?.permissions?.extract == false) Text("文档不允许提取文字") else SearchTools(file,password,onLocate)
            } else if (d == null) Text(error ?: "正在读取文档…") else {
                when(tab) {
                    0 -> LazyColumn(Modifier.weight(1f,false)) {
                        if(d.outline.isEmpty()) item { Text("无嵌入目录") }
                        items(d.outline) { n -> TextButton(enabled=n.target!=null,onClick={follow(n.target)},modifier=Modifier.padding(start=(n.depth.coerceAtMost(8)*8).dp)) { Text(n.title.ifBlank { "未命名章节" }) } }
                        item { HorizontalDivider(); Text("按页标签跳转") }
                        items(d.labels.size) { i -> TextButton(onClick={jump(i+1)}) { Text("${d.labels[i]} · 第 ${i+1} 页") } }
                    }
                    1 -> LazyColumn(Modifier.weight(1f,false)) {
                        if(d.page.links.isEmpty()) item { Text("本页无可打开的链接") }
                        items(d.page.links) { l -> TextButton(onClick={follow(l.target)}) { Text(when(val t=l.target){is ContentTarget.Web -> t.url; is ContentTarget.Page -> "文内链接 · 第 ${t.page} 页"}) } }
                    }
                    3 -> if(!d.permissions.extract) Text("文档不允许复制文字") else if(d.page.text.isBlank()) Text("本页没有可选文字") else {
                        var field by remember(d) { mutableStateOf(TextFieldValue(d.page.text)) }
                        val sel = field.selection.let { d.page.select(it.min,it.max) }
                        Text("长按文字并拖动手柄选择范围")
                        OutlinedTextField(field,{field=it},readOnly=true,modifier=Modifier.fillMaxWidth().weight(1f,false),maxLines=9)
                        Row {
                            TextButton(enabled=sel!=null,onClick={sel?.let { (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("PDF",it.text)) }}) {Text("复制")}
                            TextButton(enabled=sel?.rects?.isNotEmpty()==true,onClick={sel?.let(onLocate)}) {Text("定位")}
                            TextButton(enabled=d.permissions.annotate && sel?.rects?.isNotEmpty()==true,onClick={sel?.let(onHighlight)}) {Text("高亮")}
                        }
                        if(!d.permissions.annotate) Text("文档不允许添加批注")
                    }
                }
            }
            TextButton(onClick=close) { Text("关闭") }
        } }
    }
    url?.let { target -> AlertDialog(onDismissRequest={url=null},title={Text("打开外部网站？")},text={Text(target)},confirmButton={TextButton(onClick={url=null;onWeb(target)}){Text("打开")}},dismissButton={TextButton(onClick={url=null}){Text("取消")}}) }
}

@Composable
private fun ColumnScope.SearchTools(file: File,password: String,onLocate: (ContentSelection)->Unit) {
    val ctx=LocalContext.current
    var query by remember(file) { mutableStateOf("") }; var submitted by remember(file) { mutableStateOf("") }
    var hits by remember(file,submitted) { mutableStateOf(emptyList<ContentSelection>()) }
    var status by remember(file,submitted) { mutableStateOf("") }
    LaunchedEffect(file,submitted,password) {
        if(submitted.isBlank()) return@LaunchedEffect
        status="搜索中…"
        try {
            val result = withContext(Dispatchers.IO) {
                PdfBoxContent.open(ctx,file,password).use { pdf -> pdf.search(submitted) { ensureActive() } }
            }
            hits = result.hits
            status = when {
                hits.size == 100 -> "显示前 100 处"
                result.failedPages > 0 -> "已读取页中找到 ${hits.size} 处"
                !result.hasText -> "未找到可搜索的文字层；扫描页不支持 OCR，可继续原页阅读。"
                else -> "找到 ${hits.size} 处"
            } + if (result.failedPages > 0) "；跳过 ${result.failedPages} 个无法读取的页面" else ""
        } catch(e: CancellationException){throw e} catch(e: Exception){status="搜索失败：${e.localizedMessage.orEmpty()}"}
    }
    OutlinedTextField(query,{query=it},label={Text("中文或其他文字")},singleLine=true)
    TextButton(onClick={submitted=query.trim()},enabled=query.isNotBlank()){Text("搜索全文")};Text(status)
    LazyColumn(Modifier.weight(1f,false)) {items(hits){s->TextButton(onClick={onLocate(s)}){Text("第 ${s.page} 页 · ${s.text}")}}}
}
