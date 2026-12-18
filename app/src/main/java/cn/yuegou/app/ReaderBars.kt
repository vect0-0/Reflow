package cn.yuegou.app

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/** Both surfaces are siblings of the document, never part of its measured content. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BoxScope.ReaderBars(
    title: String, position: String, bookmarked: Boolean,
    onBack: () -> Unit, onSearch: () -> Unit, onMore: () -> Unit,
    onNavigate: () -> Unit, onBookmark: () -> Unit, onNotes: () -> Unit, onSettings: () -> Unit,
    canBookmark: Boolean = true, canNote: Boolean = true, backLabel: String = "返回书架",
    bookmarkLabel: String = if (bookmarked) "取消书签" else "添加书签",
    settingsLabel: String = "阅读设置", onNewNote: (() -> Unit)? = null,
    canSearch: Boolean = true, current: Int = 1, total: Int = 1,
    onSeek: ((Int) -> Unit)? = null, onSeeking: (Boolean) -> Unit = {},
    extra: @Composable ColumnScope.() -> Unit = {}
) {
    val offset = remember { Animatable(6f) }
    LaunchedEffect(Unit) { offset.animateTo(0f, tween(150)) }
    val bar = Modifier.fillMaxWidth()
    Surface(bar.align(Alignment.TopCenter).graphicsLayer { translationY = -offset.value }, shadowElevation = 2.dp) {
        Row(Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top))
            .padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            ReaderIcon(R.drawable.lc_arrow_left, backLabel, onBack)
            Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            ReaderIcon(R.drawable.lc_search, "搜索", onSearch, canSearch)
            ReaderIcon(R.drawable.lc_ellipsis_vertical, "更多", onMore)
        }
    }
    Surface(bar.align(Alignment.BottomCenter).graphicsLayer { translationY = offset.value }, shadowElevation = 3.dp) {
        Column(Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))) {
            extra()
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                var drag by remember(current, total) { mutableStateOf<Float?>(null) }
                val source = remember { MutableInteractionSource() }
                val dragging by source.collectIsDraggedAsState()
                val pressing by source.collectIsPressedAsState()
                val report by rememberUpdatedState(onSeeking)
                DisposableEffect(dragging || pressing) {
                    report(dragging || pressing)
                    onDispose { report(false) }
                }
                TextButton(onClick = onNavigate, modifier = Modifier.widthIn(min = 48.dp, max = 92.dp)
                    .semantics { contentDescription = position }, contentPadding = PaddingValues(4.dp)) {
                    Text((drag?.roundToInt() ?: current).toString(), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Slider(
                    value = drag ?: current.toFloat(), enabled = total > 1 && onSeek != null,
                    onValueChange = { drag = it }, onValueChangeFinished = {
                        drag?.roundToInt()?.takeIf { it != current }?.let { onSeek?.invoke(it) }
                        drag = null
                    }, modifier = Modifier.weight(1f), interactionSource = source,
                    valueRange = 1f..total.coerceAtLeast(2).toFloat(),
                    thumb = {
                        Box(Modifier.size(if (dragging || pressing) 16.dp else 13.dp)
                            .background(MaterialTheme.colorScheme.primary, CircleShape))
                    },
                    track = { slider ->
                        val progress = ((slider.value - 1f) / (total - 1).coerceAtLeast(1)).coerceIn(0f,1f)
                        Box(Modifier.fillMaxWidth().height(3.dp).background(
                            MaterialTheme.colorScheme.primary.copy(alpha = .16f), CircleShape)) {
                            Box(Modifier.fillMaxWidth(progress).fillMaxHeight()
                                .background(MaterialTheme.colorScheme.primary, CircleShape))
                        }
                    }
                )
                Text(total.toString(), style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier.widthIn(max = 96.dp).padding(horizontal = 12.dp),
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (onNewNote != null) {
                    ReaderIcon(R.drawable.lc_pencil_line, "记笔记", onNewNote, canNote)
                }
            }
            Row(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                ReaderTool(R.drawable.lc_book_open, "目录", "目录与位置", onNavigate)
                ReaderTool(R.drawable.lc_bookmark, "书签", bookmarkLabel, onBookmark, canBookmark, bookmarked)
                ReaderTool(R.drawable.lc_notebook_pen, "笔记", "本书笔记", onNotes, canNote)
                ReaderTool(R.drawable.lc_settings_2, "设置", settingsLabel, onSettings)
            }
        }
    }
}

@Composable
internal fun SelectionActions(copy: (() -> Unit)?, highlight: (() -> Unit)?, note: (() -> Unit)?,
                              more: @Composable () -> Unit) {
    val icons = LocalDensity.current.fontScale < 1.35f
    Surface(shape = RoundedCornerShape(8.dp), color = Color(0xff39332e), contentColor = Color.White,
        shadowElevation = 5.dp) {
        Row(Modifier.widthIn(max = 336.dp), verticalAlignment = Alignment.CenterVertically) {
            fun Modifier.item() = weight(1f).heightIn(min = 48.dp)
            @Composable fun action(label: String, icon: Int, click: (() -> Unit)?) {
                if (click == null) return
                Row(Modifier.item().clickable(role = Role.Button, onClick = click),
                    horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                    if (icons) { Glyph(icon); Spacer(Modifier.width(4.dp)) }
                    Text(label, style = MaterialTheme.typography.labelLarge)
                }
                VerticalDivider(Modifier.height(16.dp), color = Color.White.copy(alpha=.24f))
            }
            action("复制", R.drawable.lc_copy, copy)
            action("高亮", R.drawable.lc_highlighter, highlight)
            action("记笔记", R.drawable.lc_pencil_line, note)
            more()
        }
    }
}

@Composable
internal fun SearchPosition(query: String, index: Int, total: Int, previous: () -> Unit, next: () -> Unit,
                            edit: () -> Unit, close: () -> Unit, backLabel: String, resume: () -> Unit,
                            canResume: Boolean, more: (() -> Unit)? = null) {
    Column {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            IconButton(previous, Modifier.rotate(180f), enabled = index > 0) {
                Glyph(R.drawable.lc_chevron_right, "上一处")
            }
            Text("${index + 1}/$total", style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.widthIn(max = 106.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
            IconButton(more ?: next, enabled = index < total - 1 || more != null) {
                Glyph(R.drawable.lc_chevron_right, if (more == null) "下一处" else "更多结果")
            }
            Box(Modifier.weight(1f).heightIn(min = 48.dp).semantics { contentDescription = "修改搜索" }
                .clickable(role = Role.Button, onClick = edit), contentAlignment = Alignment.CenterEnd) {
                Text(query, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            }
            ReaderIcon(R.drawable.lc_x, "关闭搜索", close)
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).heightIn(min = 48.dp).clickable(role = Role.Button, onClick = close)
                .padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Glyph(R.drawable.lc_arrow_left)
                Spacer(Modifier.width(6.dp))
                Text(backLabel, style = MaterialTheme.typography.labelLarge)
            }
            TextButton(resume, Modifier.weight(1f), enabled = canResume) { Text("从这里继续读") }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ReaderIcon(icon: Int, label: String, onClick: () -> Unit, enabled: Boolean = true) {
    TooltipBox(positionProvider = TooltipDefaults.rememberPlainTooltipPositionProvider(),
        tooltip = { PlainTooltip { Text(label) } }, state = rememberTooltipState()) {
        IconButton(onClick, enabled = enabled) { Glyph(icon, label) }
    }
}

@Composable
private fun RowScope.ReaderTool(icon: Int, label: String, action: String, click: () -> Unit,
                               enabled: Boolean = true, active: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    val tint = when {
        !enabled -> colors.onSurface.copy(alpha = .38f)
        active -> colors.onPrimaryContainer
        else -> colors.onSurface
    }
    Column(Modifier.weight(1f).heightIn(min = 52.dp)
        .semantics { contentDescription = action; if (active) selected = true }
        .clickable(enabled = enabled, role = Role.Button, onClick = click),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        CompositionLocalProvider(LocalContentColor provides tint) {
            Box(Modifier.background(if (active) colors.primaryContainer else colors.surface, CircleShape)
                .padding(horizontal = 12.dp, vertical = 3.dp)) { Glyph(icon) }
            Text(label, style = MaterialTheme.typography.labelMedium)
        }
    }
}
