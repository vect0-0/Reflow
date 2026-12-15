package cn.yuegou.app

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

internal data class ReaderUiState(val bars: Boolean = false, val navigation: Boolean = false)

internal class ReaderUi {
    private val interactions = MutableStateFlow(0)
    val activity = interactions.asStateFlow()
    fun touch() = interactions.update { it + 1 }
    private val state = MutableStateFlow(ReaderUiState())
    val flow = state.asStateFlow()
    fun tap() = state.update { if (it.navigation) it.copy(navigation = false) else it.copy(bars = !it.bars) }
    fun motion() = state.update { it.copy(bars = false) }
    fun navigate() = state.update { it.copy(navigation = true) }
    fun close() = state.update { it.copy(navigation = false) }
    fun picked(wide: Boolean) { if (!wide) close() }
}

/** Store RGB as an ARGB highlight, never as an opaque rectangle over the passage. */
internal object InkColors {
    val common = listOf("金黄" to 0x66FFCA28, "草绿" to 0x668BC34A, "天蓝" to 0x6642A5F5,
        "粉红" to 0x66F06292, "淡紫" to 0x66AB80EE, "橙色" to 0x66FF963F)
    private val hex = Regex("[0-9a-fA-F]{6}")
    fun custom(input: String): Int? = input.trim().removePrefix("#").takeIf(hex::matches)?.toInt(16)?.or(0x66000000)
    fun rgb(color: Int) = "%06X".format(color and 0xffffff)
    fun name(color: Int) = common.firstOrNull { (it.second and 0xffffff) == (color and 0xffffff) }?.first ?: "#${rgb(color)}"
    fun overlay(color: Int?, note: Boolean): Int = color?.let { (it and 0xffffff) or 0x66000000 }
        ?: if (note) 0x777F90EC else common.first().second
}

/** Prefer above the selection, then below; otherwise use the edge with more room. View pixels. */
internal fun toolbarTop(top: Int, bottom: Int, height: Int, bar: Int, gap: Int): Int {
    val above = top - gap - bar
    val below = bottom + gap
    return when { above >= 0 -> above; below + bar <= height -> below; top >= height - bottom -> 0; else -> height - bar }.coerceIn(0, (height - bar).coerceAtLeast(0))
}
