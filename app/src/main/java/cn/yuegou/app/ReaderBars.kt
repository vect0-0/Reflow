package cn.yuegou.app

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** Both surfaces are siblings of the document, never part of its measured content. */
@Composable
internal fun BoxScope.ReaderBars(
    title: String, position: String, bookmarked: Boolean,
    onBack: () -> Unit, onSearch: () -> Unit, onMore: () -> Unit,
    onNavigate: () -> Unit, onBookmark: () -> Unit, onNotes: () -> Unit, onSettings: () -> Unit,
    canBookmark: Boolean = true, canNote: Boolean = true, backLabel: String = "返回书架",
    bookmarkLabel: String = if (bookmarked) "取消书签" else "添加书签",
    settingsLabel: String = "阅读设置", onNewNote: (() -> Unit)? = null,
    canSearch: Boolean = true, extra: @Composable ColumnScope.() -> Unit = {}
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
                Box(Modifier.fillMaxWidth()) {
                    TextButton(onClick = onNavigate, modifier = Modifier.align(Alignment.Center).heightIn(min = 48.dp)
                        .padding(horizontal = 48.dp), contentPadding = PaddingValues(horizontal = 4.dp)) {
                        Text(position, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    onNewNote?.let {
                        Box(Modifier.align(Alignment.CenterEnd)) { ReaderIcon(R.drawable.lc_pencil_line, "记笔记", it, canNote) }
                    }
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Row(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                ReaderTool(R.drawable.lc_book_open, "目录", "目录与位置", onNavigate)
                ReaderTool(R.drawable.lc_bookmark, "书签", bookmarkLabel, onBookmark, canBookmark, bookmarked)
                ReaderTool(R.drawable.lc_notebook_pen, "笔记", "本书笔记", onNotes, canNote)
                ReaderTool(R.drawable.lc_settings_2, "设置", settingsLabel, onSettings)
            }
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
