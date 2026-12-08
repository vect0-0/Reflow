package cn.yuegou.app

import android.os.ParcelFileDescriptor
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import cn.yuegou.engine.*
import java.io.File

/** 副区只拥有局部导航状态，不接触书库续读写入。 */
internal class SpreadPages(initialReference: Int, val primaryChanged: (Int) -> Unit) {
    var reference by mutableIntStateOf(initialReference)
        private set
    var referenceCount by mutableIntStateOf(0)
        private set
    fun referenceChanged(page: Int, count: Int) { reference = page; referenceCount = count }
}

/** 两个独立视口查看同一文件。initial* 只在打开时读取，外部跳页通过 onPrimaryReady。 */
@Composable
fun SpreadReader(
    file: File,
    initialPrimaryPage: Int,
    initialReferencePage: Int,
    onPrimaryPage: (Int) -> Unit,
    modifier: Modifier = Modifier,
    crop: PdfRegion = PdfRegion.FULL,
    marks: List<PdfMark> = emptyList(),
    onPrimaryReady: (PdfView?) -> Unit = {},
    onPrimaryTap: (Int, Float, Float) -> Unit = { _, _, _ -> },
    fdOpener: (() -> ParcelFileDescriptor)? = null,
) = key(file) {
    val budgets = remember { PdfRenderBudget.spread() }
    val primaryChanged by rememberUpdatedState(onPrimaryPage)
    val ready by rememberUpdatedState(onPrimaryReady)
    val tapped by rememberUpdatedState(onPrimaryTap)
    val pages = remember { SpreadPages(initialReferencePage) { primaryChanged(it) } }
    var referenceView by remember { mutableStateOf<PdfView?>(null) }
    Row(modifier) {
        AndroidView(factory = { context -> PdfView(context, budgets.first).also { view ->
            view.setCrop(crop)
            view.open(file, initialPrimaryPage, fdOpener, pages.primaryChanged)
            view.onPageTap = { p, x, y -> tapped(p, x, y) }
            ready(view)
        } }, modifier = Modifier.weight(1f).fillMaxHeight(), update = { it.setCrop(crop); it.setMarks(marks) },
            onRelease = { it.dispose(); ready(null) })
        Column(Modifier.weight(1f).fillMaxHeight()) {
            Row {
                TextButton(onClick = { referenceView?.jump(pages.reference - 1) }, enabled = pages.reference > 1) { Text("上一页") }
                Text("对照 ${pages.reference}")
                TextButton(onClick = { referenceView?.jump(pages.reference + 1) }, enabled = pages.reference < pages.referenceCount) { Text("下一页") }
            }
            AndroidView(factory = { context -> PdfView(context, budgets.second).also { view ->
                referenceView = view
                view.setCrop(crop); view.fitPage()
                view.open(file, initialReferencePage, fdOpener) { pages.referenceChanged(it, view.pageCount) }
            } }, modifier = Modifier.weight(1f).fillMaxWidth(), update = { it.setCrop(crop); it.setMarks(marks) },
                onRelease = { it.dispose() })
        }
    }
}
