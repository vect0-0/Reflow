package cn.yuegou.app

import androidx.compose.foundation.clickable
import android.view.ViewTreeObserver
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import cn.yuegou.engine.NativeMark
import cn.yuegou.engine.PdfView
import cn.yuegou.engine.PdfRegion
import java.text.DateFormat
import java.util.Date
import kotlin.math.roundToInt

internal fun NativeMark.isThread() = kind == "discussion" || kind == "note" || kind == "ink" && !body.isNullOrBlank()
internal fun NativeMark.byline() = author?.takeIf { it.isNotBlank() } ?: "未署名"
internal fun threadReplies(root: NativeMark, all: List<NativeMark>): List<NativeMark> {
    val children=all.filter { it.kind=="reply" }.groupBy { it.parentId }
    val seen=mutableSetOf(root.id)
    val queue=ArrayDeque<String>().apply { add(root.id) }
    val result=mutableListOf<NativeMark>()
    while(queue.isNotEmpty()) for(item in children[queue.removeFirst()].orEmpty()) {
        if(seen.add(item.id)) { result+=item;queue.addLast(item.id) }
    }
    return result.sortedWith(compareBy({ it.createdAt ?: Long.MIN_VALUE },{ it.id }))
}

/** The parent shares its origin and bounds with the AndroidView. */
@Composable internal fun DiscussionPins(view: PdfView?, crop: PdfRegion, marks: List<NativeMark>, open: (List<String>)->Unit) {
    val byPage = remember(marks) { marks.filter { it.isThread() }.groupBy { it.page } }
    val byId = remember(byPage) { byPage.values.flatten().associateBy { it.id } }
    val replyCounts = remember(marks) { reviewReplyCounts(byId.values.toList(),marks.filter { it.kind=="reply" }) }
    val hitSize = with(LocalDensity.current) { 48.dp.roundToPx() }
    var pins by remember(view) { mutableStateOf(emptyList<DiscussionPin>()) }
    DisposableEffect(view,crop,byPage,hitSize) {
        var version = Long.MIN_VALUE
        val listener = ViewTreeObserver.OnPreDrawListener {
            if (view != null && view.projectionVersion != version) {
                version = view.projectionVersion
                pins = projectDiscussionPins(view.visiblePageNumbers(),byPage,crop,view.height,hitSize,hitSize) { page,y ->
                    view.pageToScreen(page,crop.left,y)?.y ?: 0f
                }
            }
            true
        }
        view?.viewTreeObserver?.addOnPreDrawListener(listener)
        onDispose { if(view?.viewTreeObserver?.isAlive==true) view.viewTreeObserver.removeOnPreDrawListener(listener) }
    }
    val theme = LocalReadAppearance.current.theme
    Box(Modifier.fillMaxSize()) { pins.forEach { pin ->
        val first = byId[pin.ids.first()] ?: return@forEach
        val direction = when(pin.edge) { PinEdge.ABOVE -> "上方"; PinEdge.BELOW -> "下方"; PinEdge.PAGE -> "整页"; else -> "" }
        val badge = when(pin.edge) {
            PinEdge.ABOVE -> "↑"; PinEdge.BELOW -> "↓"; PinEdge.PAGE -> "页"
            else -> when(theme) { ReadTheme.QUEST -> "◇"; ReadTheme.PIXEL -> "▣"; ReadTheme.PROOF -> "⌁"; else -> "▤" }
        }
        val replyCount = replyCounts[first.id] ?: 0
        val count = pin.ids.size
        key(first.id) {
            Box(Modifier.align(Alignment.TopEnd).offset { IntOffset(0,pin.top) }.sizeIn(minWidth=48.dp,minHeight=48.dp)
                .clickable { open(pin.ids) }.semantics {
                    contentDescription=if(count>1) "查看${direction}${count}条批注" else "查看${first.byline()}的批注，${replyCount}条回复，${direction}第${first.page}页"
                },contentAlignment=Alignment.CenterEnd) {
                Surface(shape=MaterialTheme.shapes.small,color=MaterialTheme.colorScheme.secondaryContainer) {
                    Text(badge + if (count>1 || direction.isNotEmpty()) count.toString() else "",
                        Modifier.padding(horizontal=6.dp,vertical=3.dp), style=MaterialTheme.typography.labelMedium,maxLines=1)
                }
            }
        }
    } }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun DiscussionSheet(root: NativeMark, replies: List<NativeMark>, quote: String?, canReply: Boolean,
    canEdit: (NativeMark)->Boolean, message: String, setMessage:(String)->Unit, author: String, setAuthor:(String)->Unit,
    send:()->Unit, edit:(NativeMark)->Unit, remove:(NativeMark)->Unit, close:()->Unit,
    locate:()->Unit, wide:Boolean) {
    var composing by remember(root.id) { mutableStateOf(message.isNotEmpty()) }
    var editingAuthor by remember(root.id) { mutableStateOf(false) }
    var expandedQuote by remember(root.id) { mutableStateOf(false) }
    var confirm by remember(root.id) { mutableStateOf<NativeMark?>(null) }
    val messages = rememberLazyListState()
    // First item contains the heading and quote, then the root and its replies.
    var sentAtCount by remember(root.id) { mutableStateOf<Int?>(null) }
    LaunchedEffect(composing, replies.size) {
        if (composing) messages.scrollToItem(2 + replies.size)
        else if (sentAtCount?.let { replies.size > it } == true) {
            messages.scrollToItem(1 + replies.size)
            sentAtCount = null
        }
    }
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val panel: @Composable () -> Unit = {
        Column(Modifier.fillMaxWidth().then(if (wide) Modifier.fillMaxHeight() else Modifier.heightIn(max = 600.dp))
            .imePadding().padding(horizontal = 18.dp)) {
            LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = wide), state = messages) {
                item {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("第 ${root.page} 页 · ${if (root.kind == "note") "整页批注" else "讨论"}",
                            Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                        TextButton(onClick = locate) { Text(if (root.kind == "discussion") "定位原句" else "定位页面") }
                    }
                    if (!quote.isNullOrBlank()) {
                        val line = MaterialTheme.colorScheme.primary
                        Text(quote, Modifier.fillMaxWidth().clickable(onClickLabel = if (expandedQuote) "收起原句" else "展开原句") { expandedQuote = !expandedQuote }
                            .drawBehind { drawLine(line, Offset.Zero, Offset(0f, size.height), 4.dp.toPx()) }
                            .padding(horizontal = 12.dp, vertical = 8.dp), color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = if (expandedQuote) Int.MAX_VALUE else 2, overflow = TextOverflow.Ellipsis)
                    }
                }
                item(key = "root:${root.id}") {
                    DiscussionMessage(root, false, canEdit(root), { edit(root) }, { confirm = root })
                    Text("${replies.size} 条回复", color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 6.dp), style = MaterialTheme.typography.labelMedium)
                }
                items(replies, key = { "reply:${it.id}" }) { mark ->
                    DiscussionMessage(mark, true, canEdit(mark), { edit(mark) }, { confirm = mark })
                }
                if (canReply && composing) item {
                    Column(Modifier.padding(vertical = 8.dp)) {
                        if (editingAuthor) OutlinedTextField(author, setAuthor, label = { Text("我的署名（可留空）") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                        else TextButton(onClick = { editingAuthor = true }) { Text("更改署名"); Text(" · ${author.ifBlank { "未署名" }}", maxLines = 1, overflow = TextOverflow.Ellipsis) }
                        OutlinedTextField(message, setMessage, label = { Text("回复内容") }, maxLines = 4, modifier = Modifier.fillMaxWidth())
                    }
                }
            }
            HorizontalDivider()
            Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(onClick = close) { Text("关闭") }
                if (canReply && !composing) Button(onClick = { composing = true }) { Text("写回复") }
                if (canReply && composing) Button(onClick = {
                    keyboard?.hide(); focus.clearFocus(); sentAtCount = replies.size
                    send(); composing = false; editingAuthor = false
                }, enabled = message.isNotBlank()) { Text("回复") }
            }
        }
    }
    if (wide) Surface(modifier = Modifier.fillMaxSize(), tonalElevation = 1.dp) { panel() }
    else ModalBottomSheet(onDismissRequest = close, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surface) { panel() }
    confirm?.let { target -> AlertDialog(onDismissRequest={confirm=null},title={Text(if(target.id==root.id) "删除这条讨论？" else "删除回复？")},
        text={Text(if(target.id==root.id) "将同时删除 ${replies.size} 条回复。原句上的独立高亮会保留。" else "将删除这条回复及其下的回复。")},
        confirmButton={TextButton(onClick={confirm=null;remove(target)}){Text("确认删除")}},dismissButton={TextButton(onClick={confirm=null}){Text("取消")}}) }
}

@Composable private fun DiscussionMessage(mark: NativeMark, reply: Boolean, editable: Boolean, edit: () -> Unit, remove: () -> Unit) {
    var menu by remember(mark.id) { mutableStateOf(false) }
    val rail = if (reply) Modifier.replyRail() else Modifier
    Column(Modifier.fillMaxWidth().then(rail).padding(start = if (reply) 20.dp else 0.dp, bottom = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(vertical = 6.dp)) {
                Text(mark.byline(), style = MaterialTheme.typography.titleSmall, fontSize = 14.sp, color = MaterialTheme.colorScheme.primary)
                mark.createdAt?.let { timestamp ->
                    Text(DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(timestamp)),
                        style = MaterialTheme.typography.bodySmall, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (editable) Box {
                IconButton(onClick = { menu = true }, modifier = Modifier.semantics { contentDescription = "批注操作" }) { Text("⋯") }
                DropdownMenu(menu, { menu = false }) {
                    DropdownMenuItem(text = { Text("编辑") }, onClick = { menu = false; edit() })
                    DropdownMenuItem(text = { Text("删除") }, onClick = { menu = false; remove() })
                }
            }
        }
        Text(mark.body.orEmpty(), style = MaterialTheme.typography.bodyLarge, fontSize = 16.sp, lineHeight = 24.sp)
    }
}
