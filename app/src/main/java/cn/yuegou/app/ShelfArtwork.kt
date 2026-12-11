package cn.yuegou.app

import androidx.compose.foundation.Canvas
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.unit.dp
import kotlin.math.sin

@Composable internal fun reviewPageLabel(page: Int): String = when (LocalReadAppearance.current.theme) {
    ReadTheme.PROOF -> "校样 · 第 $page 页"
    ReadTheme.QUEST -> "地标 · 第 $page 页"
    ReadTheme.PIXEL -> "存档 · 第 $page 页"
    else -> "第 $page 页"
}

@Composable internal fun Modifier.replyRail(): Modifier {
    val theme = LocalReadAppearance.current.theme
    val color = MaterialTheme.colorScheme.primary
    return drawBehind {
        val x = 4.dp.toPx()
        val y = 14.dp.toPx()
        val node = 3.dp.toPx()
        drawLine(color.copy(alpha = .55f), Offset(x, 0f), Offset(x, size.height), 1.dp.toPx())
        when (theme) {
            ReadTheme.QUEST -> withTransform({ rotate(45f, Offset(x, y)) }) { drawRect(color, Offset(x-node,y-node), Size(2*node,2*node)) }
            ReadTheme.PIXEL -> drawRect(color, Offset(x-node,y-node), Size(2*node,2*node))
            ReadTheme.PROOF -> drawLine(color, Offset(x, y), Offset(2*x, y-x), 2.dp.toPx())
            else -> Unit
        }
    }
}

/** Small cover stamp in normalized coordinates, kept away from the real thumbnail and filename. */
@Composable internal fun ShelfArtwork(modifier: Modifier) {
    val theme = LocalReadAppearance.current.theme
    val ink = androidx.compose.material3.LocalContentColor.current
    Canvas(modifier) {
        withTransform({ scale(size.width / 120f, size.height / 48f, Offset.Zero) }) {
            when (theme) {
                ReadTheme.QUEST -> {
                    repeat(10) { i ->
                        val contour = Path().apply {
                            for (y in 0..48 step 2) {
                                val x = 6 + i*11f + 4f*sin(i*.2f+y/10f) + 2f*sin(y/5f)
                                if (y == 0) moveTo(x,0f) else lineTo(x,y.toFloat())
                            }
                        }
                        drawPath(contour, ink.copy(alpha=.35f), style = Stroke(1f))
                    }
                    val route = Path().apply { moveTo(22f,40f); lineTo(36f,26f); lineTo(60f,33f); lineTo(77f,16f); lineTo(90f,12f) }
                    drawPath(route, ink, style = Stroke(1.8f))
                    withTransform({rotate(45f,Offset(90f,12f))}) { drawRect(ink,Offset(87f,9f),Size(6f,6f)) }
                }
                ReadTheme.PIXEL -> {
                    for (col in 0 until 30) {
                        val ridge = minOf(8, 2 + kotlin.math.abs(col - 9), 1 + kotlin.math.abs(col - 22))
                        drawRect(ink.copy(alpha=.55f), Offset(col*4f,ridge*4f), Size(4f,36f-ridge*4f))
                        drawRect(ink, Offset(col*4f,36f), Size(4f,4f))
                        if (col%6 < 4) drawRect(ink.copy(alpha=.55f), Offset(col*4f,if(col%12<6) 42f else 44f), Size(4f,2f))
                    }
                    drawRect(ink,Offset(58f,4f),Size(10f,8f))
                }
                ReadTheme.PROOF -> {
                    repeat(3) { i -> drawLine(ink.copy(alpha=.4f), Offset(4f,12f+i*11f),Offset(100f-i*10,12f+i*11f),1.4f) }
                    val check = Path().apply { moveTo(58f,25f); lineTo(66f,31f); lineTo(88f,5f) }
                    drawPath(check, ink, style = Stroke(2.5f))
                }
                else -> repeat(11) { i -> drawLine(ink.copy(alpha=.4f),Offset(6f+i*9f,43f),Offset(22f+i*9f,6f),1.2f) }
            }
        }
    }
}
