package cn.yuegou.app

import android.view.ViewTreeObserver
import androidx.compose.foundation.Canvas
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

private data class Pin(val y: Int, val ids: List<String>)

/** Project into the visible right margin for each frame including fling and pinch. Coordinates
 * are in the AndroidView's local pixels; the Compose overlay occupies exactly the same box. */
@Composable internal fun DiscussionPins(view: PdfView?, crop: PdfRegion, marks: List<NativeMark>, open: (List<String>)->Unit) {
    val roots=remember(marks){marks.filter { it.isThread() }.associateBy { it.id }}
    val replyCounts=remember(marks) { roots.mapValues { threadReplies(it.value,marks).size } }
    val px=with(LocalDensity.current){48.dp.roundToPx()}
    var pins by remember(view){mutableStateOf(emptyList<Pin>())}
    DisposableEffect(view,crop,roots,px) {
        val listener=ViewTreeObserver.OnPreDrawListener {
            if(view!=null && view.height>=px) {
                val items=roots.values.mapNotNull { m ->
                    val rect=m.rects.firstOrNull { it.right>crop.left && it.left<crop.right && it.bottom>crop.top && it.top<crop.bottom } ?: return@mapNotNull null
                    val a=view.pageToScreen(m.page,rect.left,rect.top) ?: return@mapNotNull null
                    val b=view.pageToScreen(m.page,rect.right,rect.bottom) ?: return@mapNotNull null
                    if(b.x < 0 || a.x > view.width || b.y < 0 || a.y > view.height) null else
                        Pin(((a.y+b.y-px)/2).roundToInt().coerceIn(0,view.height-px),listOf(m.id))
                }.sortedBy { it.y }
                val placed=mutableListOf<Pin>()
                for(item in items) {
                    val last=placed.lastOrNull()
                    if(last!=null && item.y-last.y<px) placed[placed.lastIndex]=last.copy(ids=last.ids+item.ids) else placed+=item
                }
                if (pins!=placed) pins=placed
            };true
        }
        view?.viewTreeObserver?.addOnPreDrawListener(listener)
        onDispose { if(view?.viewTreeObserver?.isAlive==true) view.viewTreeObserver.removeOnPreDrawListener(listener) }
    }
    Box(Modifier.fillMaxSize()) { pins.forEach { pin ->
        val first=roots[pin.ids.first()] ?: return@forEach
        val name=first.byline(); val count=replyCounts[first.id] ?: 0
        val label=if(pin.ids.size>1) "${pin.ids.size} 条批注" else name.take(4)+(if(count>0) " · $count" else "")
        key(pin.ids.first()) { Box(Modifier.align(Alignment.TopEnd).offset { IntOffset(0,pin.y) }.height(48.dp),contentAlignment=Alignment.CenterEnd) {
            Surface(onClick={open(pin.ids)},shape=MaterialTheme.shapes.small,tonalElevation=3.dp,shadowElevation=1.dp,
                color=MaterialTheme.colorScheme.secondaryContainer, modifier=Modifier.semantics {
                    contentDescription=if(pin.ids.size>1) "查看${pin.ids.size}条批注" else "查看${name}的批注，${count}条回复"
                }) { Row(Modifier.padding(horizontal=5.dp,vertical=3.dp),verticalAlignment=Alignment.CenterVertically) {
                    val color=MaterialTheme.colorScheme.onSecondaryContainer
                    Canvas(Modifier.size(14.dp)) {
                        drawRoundRect(color,topLeft=Offset(size.width*.08f,size.height*.07f),size=Size(size.width*.85f,size.height*.64f),cornerRadius=CornerRadius(2.dp.toPx()),style=Stroke(1.4.dp.toPx()))
                        drawLine(color,Offset(size.width*.2f,size.height*.88f),Offset(size.width*.4f,size.height*.70f),1.4.dp.toPx())
                    }
                    Text(label,style=MaterialTheme.typography.labelSmall,maxLines=1,overflow=TextOverflow.Ellipsis)
                } }
        } }
    } }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun DiscussionSheet(root: NativeMark, replies: List<NativeMark>, quote: String?, canReply: Boolean,
    canEdit: (NativeMark)->Boolean, message: String, setMessage:(String)->Unit, author: String, setAuthor:(String)->Unit,
    send:()->Unit, edit:(NativeMark)->Unit, remove:(NativeMark)->Unit, close:()->Unit) {
    val sheet=rememberModalBottomSheetState(skipPartiallyExpanded=true)
    var composing by remember(root.id) { mutableStateOf(message.isNotEmpty()) }
    val messages = rememberLazyListState()
    var scrollAfterSend by remember(root.id) { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(replies.size, scrollAfterSend) {
        if (scrollAfterSend && replies.isNotEmpty()) {
            messages.scrollToItem(replies.size)
            scrollAfterSend = false
        }
    }
    var confirm by remember(root.id){mutableStateOf<NativeMark?>(null)}
    ModalBottomSheet(onDismissRequest=close,sheetState=sheet) {
        Column(Modifier.fillMaxWidth().imePadding().padding(horizontal=16.dp)) {
            Text("第 ${root.page} 页 · ${if(root.kind=="note") "整页批注" else "讨论"}",style=MaterialTheme.typography.titleMedium)
            if(!quote.isNullOrBlank()) Text("「$quote」",style=MaterialTheme.typography.bodySmall,maxLines=2,overflow=TextOverflow.Ellipsis,modifier=Modifier.padding(vertical=6.dp))
            LazyColumn(Modifier.fillMaxWidth().weight(1f,false).heightIn(max=420.dp),state=messages) { items(listOf(root)+replies,key={it.id}) { mark ->
                Row(verticalAlignment=Alignment.CenterVertically) {
                    Text(mark.byline(),style=MaterialTheme.typography.labelLarge)
                    mark.createdAt?.let { Text("  "+DateFormat.getDateTimeInstance(DateFormat.SHORT,DateFormat.SHORT).format(Date(it)),style=MaterialTheme.typography.labelSmall) }
                    Spacer(Modifier.weight(1f)); if(canEdit(mark)) {
                        TextButton(onClick={edit(mark)}) { Text("编辑") };TextButton(onClick={confirm=mark}) {Text("删除")}
                    }
                };Text(mark.body.orEmpty(),Modifier.padding(bottom=6.dp));HorizontalDivider()
            } }
            if(canReply && composing) {
                OutlinedTextField(author,setAuthor,label={Text("我的署名（可留空）")},singleLine=true,modifier=Modifier.fillMaxWidth())
                OutlinedTextField(message,setMessage,label={Text("回复内容")},maxLines=3,modifier=Modifier.fillMaxWidth())
            }
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.End) {
                TextButton(onClick=close){Text("关闭")}
                if(canReply && !composing) Button(onClick={composing=true}){Text("写回复")}
                if(canReply && composing) Button(onClick={
                    keyboard?.hide(); focus.clearFocus(); send(); composing=false; scrollAfterSend=true
                }, enabled=message.isNotBlank()){Text("回复")}
            }
        }
    }
    confirm?.let { target -> AlertDialog(onDismissRequest={confirm=null},title={Text(if(target.id==root.id) "删除这条讨论？" else "删除回复？")},
        text={Text(if(target.id==root.id) "将同时删除 ${replies.size} 条回复。原句上的独立高亮会保留。" else "将删除这条回复及其下的回复。")},
        confirmButton={TextButton(onClick={confirm=null;remove(target)}){Text("确认删除")}},dismissButton={TextButton(onClick={confirm=null}){Text("取消")}}) }
}
