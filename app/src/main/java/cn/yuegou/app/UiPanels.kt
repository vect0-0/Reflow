package cn.yuegou.app

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun UiSheet(
    title: String, close: () -> Unit, closeLabel: String = "关闭", done: Boolean = false,
    scroll: Boolean = true, footer: (@Composable () -> Unit)? = null,
    dismissible: Boolean = true,
    content: @Composable ColumnScope.() -> Unit
) {
    val canDismiss = rememberUpdatedState(dismissible)
    ModalBottomSheet(
        onDismissRequest = { if (dismissible) close() },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true,
            confirmValueChange = { it != SheetValue.Hidden || canDismiss.value }),
        containerColor = MaterialTheme.colorScheme.surface, tonalElevation = 0.dp,
        shape = RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp),
        dragHandle = {
            Box(Modifier.padding(vertical = 12.dp).size(38.dp, 4.dp)
                .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = .28f), RoundedCornerShape(2.dp)))
        }
    ) {
        BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 20.dp)) {
            // With the IME open in landscape, avoid pinning away the last usable row.
            val compact = maxHeight < 260.dp && scroll
            val overflow = Modifier.verticalScroll(rememberScrollState())
            Column(if (compact) overflow else Modifier) {
                Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(title, Modifier.weight(1f), fontSize = 20.sp, lineHeight = 27.sp,
                        fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (done) TextButton(close, enabled = dismissible) { Text("完成", fontWeight = FontWeight.Bold) }
                    else IconButton(close, enabled = dismissible) { Glyph(R.drawable.lc_x, closeLabel) }
                }
                val body = if (compact) Modifier else Modifier.weight(1f, fill = false)
                Column(body.fillMaxWidth().then(if (scroll && !compact) overflow else Modifier)
                    .padding(bottom = 12.dp), content = content)
                if (footer != null) Box(Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 16.dp)) { footer() }
            }
        }
    }
}

@Composable
internal fun UiSegments(labels: List<String>, selected: Int, choose: (Int) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().selectableGroup().height(IntrinsicSize.Min)
        .background(colors.onSurface.copy(alpha = .065f), RoundedCornerShape(8.dp)).padding(3.dp)) {
        labels.forEachIndexed { index, label ->
            val active = selected == index
            Box(Modifier.weight(1f).fillMaxHeight().heightIn(min = 48.dp).clip(RoundedCornerShape(6.dp))
                .background(if (active) colors.surface else Color.Transparent)
                .selectable(active, role = Role.RadioButton) { choose(index) }
                .padding(4.dp), contentAlignment = Alignment.Center) {
                Text(label, textAlign = TextAlign.Center, fontSize = 14.sp, lineHeight = 20.sp,
                    fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
                    color = if (active) colors.primary else colors.onSurfaceVariant)
            }
        }
    }
}

@Composable
internal fun UiActionRow(
    icon: Int, label: String, detail: String? = null, chevron: Boolean = false,
    danger: Boolean = false, enabled: Boolean = true, click: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val ink = when {
        !enabled -> colors.onSurface.copy(alpha = .38f)
        danger -> colors.error
        else -> colors.onSurface
    }
    Row(Modifier.fillMaxWidth().heightIn(min = 54.dp).clickable(enabled, role = Role.Button, onClick = click)
        .padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        CompositionLocalProvider(LocalContentColor provides if (danger || !enabled) ink else colors.primary) {
            Glyph(icon)
        }
        Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
            Text(label, color = ink, fontWeight = FontWeight.Medium)
            if (!detail.isNullOrEmpty()) Text(detail, color = colors.onSurfaceVariant, fontSize = 13.sp, lineHeight = 19.sp)
        }
        if (chevron) CompositionLocalProvider(LocalContentColor provides colors.onSurfaceVariant) {
            Glyph(R.drawable.lc_chevron_right)
        }
    }
}
