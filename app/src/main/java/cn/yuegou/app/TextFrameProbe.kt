package cn.yuegou.app

import android.view.View
import androidx.compose.ui.layout.LayoutCoordinates
import kotlin.math.ceil

/** Only installed by an in-process synthetic test, on the UI thread. */
internal object TextFrameProbe {
    var observer: ((ReadingText, Int, View, LayoutCoordinates) -> Unit)? = null
}

internal fun firstWindowLines(heightDp: Int, scale: Float): Int =
    (ceil((heightDp - 96).coerceAtLeast(0) / (18f * 1.6f * scale.coerceAtLeast(.5f))).toInt() + 2)
        .coerceIn(4, 96)
