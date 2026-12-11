package cn.yuegou.engine

import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PdfPageTonesTest {
    @Test fun mapsNeutralEndpointsPreservesAlphaAndKeepsChartPrimariesDistinct() {
        val modes = listOf(PdfPageTones(0xff333839.toInt(), 0xffeeede4.toInt()),
            PdfPageTones(0xff293948.toInt(), 0xffedf1f3.toInt()))
        for (mode in modes) {
            val matrix = mode.matrix()
            fun map(r: Int, g: Int, b: Int, a: Int = 255): List<Int> = (0..3).map { row ->
                val i = 5 * row
                (matrix[i] * r + matrix[i+1] * g + matrix[i+2] * b + matrix[i+3] * a + matrix[i+4])
                    .roundToInt().coerceIn(0, 255)
            }
            fun channels(argb: Int) = listOf(16, 8, 0, 24).map { (argb ushr it) and 255 }
            assertEquals(channels(mode.paper), map(255, 255, 255))
            assertEquals(channels(mode.ink), map(0, 0, 0))
            assertEquals(77, map(128, 128, 128, 77).last())
            val primaries = listOf(map(255, 0, 0), map(0, 255, 0), map(0, 0, 255))
            for ((primary, rgba) in primaries.withIndex()) {
                for (other in 0..2) if (other != primary) assertTrue(rgba[primary] - rgba[other] > 48)
            }
        }
    }
}
