package cn.yuegou.app

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import cn.yuegou.engine.PdfRegion
import kotlin.math.roundToInt

@Composable
internal fun ReaderCropDialog(initial: PdfRegion, onClose: () -> Unit, onApply: (PdfRegion) -> Unit) {
    val margins = remember(initial) { mutableStateListOf(initial.left, initial.top, 1f-initial.right, 1f-initial.bottom) }
    AlertDialog(onDismissRequest = onClose, title = { Text("手动裁边") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            Text("调整所有页面的显示范围，不修改原件。")
            listOf("左", "上", "右", "下").forEachIndexed { i, label ->
                Text("$label：${(100*margins[i]).roundToInt()}%")
                Slider(value = margins[i], onValueChange = { margins[i] = it }, valueRange = 0f..0.49f)
            }
            TextButton(onClick = { margins.indices.forEach { margins[it] = 0f } }) { Text("重置为原页") }
        }
    }, confirmButton = { TextButton(onClick = { onApply(PdfRegion(margins[0], margins[1], 1f-margins[2], 1f-margins[3])) }) { Text("应用") } },
        dismissButton = { TextButton(onClick = onClose) { Text("取消") } })
}
