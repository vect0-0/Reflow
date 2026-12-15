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
/** The parent shares its origin and bounds with the AndroidView. */
@Composable internal fun DiscussionPins(view: PdfView?, crop: PdfRegion, marks: List<NativeMark>, open: (List<String>)->Unit) {
    val byPage = remember(marks) { marks.filter { it.isThread() }.groupBy { it.page } }
    val byId = remember(byPage) { byPage.values.flatten().associateBy { it.id } }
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
        val count = pin.ids.size
        key(first.id) {
            Box(Modifier.align(Alignment.TopEnd).offset { IntOffset(0,pin.top) }.sizeIn(minWidth=48.dp,minHeight=48.dp)
                .clickable { open(pin.ids) }.semantics {
                    contentDescription=if(count>1) "查看${direction}${count}条批注" else "查看${first.byline()}的批注，${direction}第${first.page}页"
                },contentAlignment=Alignment.CenterEnd) {
                Surface(shape=MaterialTheme.shapes.small,color=MaterialTheme.colorScheme.secondaryContainer) {
                    Text(badge + if (count>1 || direction.isNotEmpty()) count.toString() else "",
                        Modifier.padding(horizontal=6.dp,vertical=3.dp), style=MaterialTheme.typography.labelMedium,maxLines=1)
                }
            }
        }
    } }
}
