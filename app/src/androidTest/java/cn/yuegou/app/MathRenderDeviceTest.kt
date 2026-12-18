package cn.yuegou.app

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.*
import androidx.compose.ui.unit.sp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.yuegou.engine.InlineMark
import cn.yuegou.engine.ReaderMemory
import cn.yuegou.engine.TextDocument
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Diagnostic probe for the bundled Markdown math pipeline (whitelist + \tag preprocessing +
 * JLaTeXMath). It only reads a test asset and never touches the user's library data.
 */
@RunWith(AndroidJUnit4::class)
class MathRenderDeviceTest {
    @Test fun everyDemoFormulaRendersThroughTheAppPipeline() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val text = inst.context.assets.open("md-demo.md").bufferedReader().readText()
        val lines = text.split('\n')
        val blocks = mutableListOf<String>()
        val inline = mutableListOf<String>()
        var i = 0
        var fence = false
        while (i < lines.size) {
            val line = lines[i]
            val trimmed = line.trim()
            if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) {
                fence = !fence
                i++
                continue
            }
            if (fence) { i++; continue }
            if (trimmed == "$$") {
                val parts = mutableListOf<String>()
                parts += line
                i++
                while (i < lines.size && lines[i].trim() != "$$") { parts += lines[i]; i++ }
                if (i < lines.size) { parts += lines[i]; i++ }
                blocks += parts.joinToString(" ").trim().trim('$')
                continue
            }
            val row = TextDocument.markdown(line)
            for (mark in row.marks) if (mark.kind == InlineMark.Kind.MATH)
                inline += row.text.substring(mark.start, mark.end).trim().trim('$')
            i++
        }
        val style = TextStyle(color = Color.Black, fontSize = 18.sp)
        val cache = FormulaCache()
        val failures = mutableListOf<String>()
        fun probe(kind: String, index: Int, formula: String) {
            val bitmap = cache.render(FormulaKey(formula, 54f, 360, style), ReaderMemory.FORMULA_BYTES)
            if (bitmap == null || bitmap.width <= 0 || bitmap.height <= 0) failures += "$kind${index + 1}: $formula"
        }
        blocks.forEachIndexed { index, formula -> probe("B", index, formula) }
        inline.forEachIndexed { index, formula -> probe("I", index, formula) }
        // 30sp and 200% font scale equivalent pixel sizes: big formulas must shrink to the
        // memory budget instead of dropping back to source.
        val large = mutableListOf<String>()
        for (px in listOf(90f, 108f)) {
            blocks.forEachIndexed { index, formula ->
                if (cache.render(FormulaKey(formula, px, 360, style), ReaderMemory.FORMULA_BYTES) == null)
                    large += "px=$px B${index + 1}: $formula"
            }
        }
        val tag = "e^{i\\pi}+1=0 \\tag{1}"
        assertTrue(prepareFormula(tag).contains("(1)"))
        assertTrue(cache.render(FormulaKey(tag, 54f, 360, style), ReaderMemory.FORMULA_BYTES) != null)

        val report = buildString {
            append("blocks=${blocks.size} inline=${inline.size} failures=${failures.size} largeFailures=${large.size}\n")
            failures.forEach { append("FAIL ").append(it).append('\n') }
            large.forEach { append("LARGE ").append(it).append('\n') }
            append("tag=").append(prepareFormula(tag)).append('\n')
        }
        File(inst.targetContext.filesDir, "math-probe.txt").writeText(report)
        assertEquals("block count", 43, blocks.size)
        assertEquals("inline count", 34, inline.size)
        assertTrue(report, failures.isEmpty())
        assertTrue(report, large.isEmpty())
    }
}
