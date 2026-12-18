package cn.yuegou.app

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/*
 * 离线 Mermaid flowchart 渲染（不联网、不引入依赖、不做位图缓存）。
 *
 * 分层：
 *   1. parseMermaid(source)      纯 Kotlin 解析：flowchart/graph -> MermaidFlow；不支持的语法返回 null。
 *   2. layoutMermaid(...)        纯 Kotlin 几何布局：节点尺寸 + 文本尺寸 -> 节点矩形、边折线、标签框。
 *   3. MermaidDiagram(flow)      Compose：TextMeasurer 测量文字，Canvas 画形状/连线/箭头/文字。
 *
 * 调用方在 parseMermaid 返回 null（或空白/不支持的写法）时应回退为显示源码。
 * 组件内部对超宽图提供 horizontalScroll，高度自适应；颜色全部来自 MaterialTheme.colorScheme。
 */

// ---------------------------------------------------------------------------
// 解析结果
// ---------------------------------------------------------------------------

internal enum class MermaidDirection { TD, LR, RL, BT }

internal enum class MermaidShape {
    RECT, ROUNDED, STADIUM, DIAMOND, CIRCLE, DOUBLE_CIRCLE,
    HEXAGON, SUBROUTINE, CYLINDER, PARALLELOGRAM, PARALLELOGRAM_ALT,
    TRAPEZOID, TRAPEZOID_ALT
}

internal enum class MermaidEdgeKind {
    SOLID_ARROW, SOLID_LINE, DOTTED_ARROW, DOTTED_LINE, THICK_ARROW, THICK_LINE, BIDIRECTIONAL
}

internal data class MermaidNode(
    val id: String,
    val label: String,
    val shape: MermaidShape = MermaidShape.RECT
)

/** [from]/[to] 是 [MermaidFlow.nodes] 的下标。 */
internal data class MermaidEdge(
    val from: Int,
    val to: Int,
    val kind: MermaidEdgeKind = MermaidEdgeKind.SOLID_ARROW,
    val label: String? = null
)

internal data class MermaidFlow(
    val direction: MermaidDirection,
    val nodes: List<MermaidNode>,
    val edges: List<MermaidEdge>
)

// 资源上限：极端/畸形输入直接回退源码，避免解析或布局拖垮阅读器。正常文档流程图远小于这些值。
private const val MERMAID_MAX_SOURCE = 32_000
private const val MERMAID_MAX_NODES = 100
private const val MERMAID_MAX_EDGES = 300
private const val MERMAID_MAX_GRAPH_PRODUCT = 6_000L
private const val MERMAID_MAX_LABEL = 300
private const val MERMAID_MAX_ID = 64
private const val MERMAID_MAX_LAYOUT_NODES = 8_000

/** 解析失败时的内部控制流异常（不生成栈回溯）。 */
private class MermaidAbort : RuntimeException(null, null, false, false)

private val MERMAID_HEADER = Regex("""(?:flowchart|graph)(?:\s+([A-Za-z]+))?""", RegexOption.IGNORE_CASE)
private val MERMAID_BREAK = Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE)
private val MERMAID_ENTITY = Regex("""[#&](#?)([A-Za-z0-9]+);""")

private val MERMAID_RESERVED = setOf(
    "subgraph", "end", "style", "classdef", "class", "click", "linkstyle", "call",
    "direction", "acctitle", "accdescr", "title", "flowchart", "graph"
)

/**
 * 解析 Mermaid flowchart 源码。
 *
 * 支持：`flowchart TD|TB|LR|RL|BT`（TB 归一化为 TD）与 `graph ...`；`%%` 注释；
 * 节点 `A[方框]`、`A(圆角)`、`A{菱形}`、`A([体育场])`、`A((圆))`、`A(((双圆)))`、
 * `A[[子程序]]`、`A[(圆柱)]`、`A{{六边形}}`、`A[/平行四边形/]` 等以及隐式 `A`；
 * 边 `-->`、`---`、`-.->`、`==>`、`-.-`、`===`、`<-->`，`|label|` 标签，
 * `A -- label --> B` 行内标签，`A --> B --> C` 链式，`A & B --> C & D` 多端点，
 * 同行 `;` 分隔；同一节点重复声明时后一次显式形状/文字覆盖前一次。
 *
 * 不支持（返回 null，调用方回退源码）：subgraph / classDef / style / click 等指令，
 * `o--o`、`--x`、`~~~` 等少见边，`A@{...}` 新语法，frontmatter，非 flowchart 图类型，
 * 空图、超过资源上限的图，以及任何无法完整解析的语法。本函数不抛异常。
 */
internal fun parseMermaid(source: String): MermaidFlow? {
    return try {
        parseMermaidOrThrow(source)
    } catch (_: MermaidAbort) {
        null
    } catch (_: IndexOutOfBoundsException) {
        null
    }
}

private fun parseMermaidOrThrow(source: String): MermaidFlow? {
    val text = source.removePrefix("\uFEFF")
    if (text.length > MERMAID_MAX_SOURCE) throw MermaidAbort()
    val cleaned = ArrayList<String>()
    for (raw in text.replace("\r\n", "\n").replace('\r', '\n').split('\n')) {
        val line = stripMermaidComment(raw).trim()
        if (line.isNotEmpty()) cleaned.add(line)
    }
    if (cleaned.isEmpty()) return null

    val firstStatements = splitMermaidStatements(cleaned[0])
    if (firstStatements.isEmpty()) return null
    val header = MERMAID_HEADER.matchEntire(firstStatements[0]) ?: throw MermaidAbort()
    val direction = when (header.groupValues[1].trim().uppercase()) {
        "", "TD", "TB" -> MermaidDirection.TD
        "LR" -> MermaidDirection.LR
        "RL" -> MermaidDirection.RL
        "BT" -> MermaidDirection.BT
        else -> throw MermaidAbort()
    }

    val statements = ArrayList<String>()
    statements.addAll(firstStatements.drop(1))
    for (i in 1 until cleaned.size) statements.addAll(splitMermaidStatements(cleaned[i]))

    val nodes = ArrayList<MermaidNode>()
    val index = HashMap<String, Int>()
    val edges = ArrayList<MermaidEdge>()
    for (statement in statements) parseMermaidStatement(statement, nodes, index, edges)

    // 只有标题、没有节点的空流程图不绘制，让调用方回退到源码（至少能看到原始信息）。
    if (nodes.isEmpty()) return null
    if (nodes.size > MERMAID_MAX_NODES || edges.size > MERMAID_MAX_EDGES) return null
    if (nodes.size.toLong() * edges.size.toLong() > MERMAID_MAX_GRAPH_PRODUCT) return null
    return MermaidFlow(direction, nodes.toList(), edges.toList())
}

/** 去掉行尾 `%%` 注释，但不碰节点/边标签与引号里的内容。 */
private fun stripMermaidComment(line: String): String {
    var depth = 0
    var quote = false
    var pipe = false
    var i = 0
    while (i < line.length) {
        val c = line[i]
        if (quote) {
            if (c == '\\' && i + 1 < line.length) { i += 2; continue }
            if (c == '"') quote = false
            i++
            continue
        }
        if (c == '"') { quote = true; i++; continue }
        if (pipe) {
            if (c == '|') pipe = false
            i++
            continue
        }
        when (c) {
            '[', '(', '{' -> depth++
            ']', ')', '}' -> if (depth > 0) depth--
            '|' -> if (depth == 0) pipe = true
            '%' -> if (depth == 0 && i + 1 < line.length && line[i + 1] == '%') return line.substring(0, i)
        }
        i++
    }
    return line
}

/** 按分号把一行拆成多条语句；括号、引号、`|标签|` 里的分号不拆。 */
private fun splitMermaidStatements(line: String): List<String> {
    val out = ArrayList<String>()
    var depth = 0
    var quote = false
    var pipe = false
    var start = 0
    var i = 0
    while (i < line.length) {
        val c = line[i]
        if (quote) {
            if (c == '\\' && i + 1 < line.length) { i += 2; continue }
            if (c == '"') quote = false
            i++
            continue
        }
        if (c == '"') { quote = true; i++; continue }
        if (pipe) {
            if (c == '|') pipe = false
            i++
            continue
        }
        when (c) {
            '[', '(', '{' -> depth++
            ']', ')', '}' -> if (depth > 0) depth--
            '|' -> if (depth == 0) pipe = true
            ';' -> if (depth == 0) {
                out.add(line.substring(start, i))
                start = i + 1
            }
        }
        i++
    }
    out.add(line.substring(start))
    return out.map { it.trim() }.filter { it.isNotEmpty() }
}

private fun isMermaidIdChar(c: Char): Boolean = c.isLetterOrDigit() || c == '_'

private data class ParsedNodeRef(val id: String, val label: String?, val shape: MermaidShape?, val next: Int)

private data class ParsedShape(val shape: MermaidShape, val label: String?, val next: Int)

private data class ParsedEdge(val kind: MermaidEdgeKind, val label: String?, val next: Int)

private data class MermaidLabelScan(val kind: MermaidEdgeKind, val label: String?, val next: Int)

private fun parseMermaidStatement(
    text: String,
    nodes: MutableList<MermaidNode>,
    index: MutableMap<String, Int>,
    edges: MutableList<MermaidEdge>
) {
    val len = text.length
    var pos = 0

    fun skipSpaces() { while (pos < len && text[pos].isWhitespace()) pos++ }

    fun register(ref: ParsedNodeRef): Int {
        val existing = index[ref.id]
        if (existing != null) {
            if (ref.shape != null) {
                val old = nodes[existing]
                nodes[existing] = old.copy(label = ref.label ?: old.label, shape = ref.shape)
            }
            return existing
        }
        if (nodes.size >= MERMAID_MAX_NODES) throw MermaidAbort()
        val created = nodes.size
        index[ref.id] = created
        nodes.add(MermaidNode(ref.id, ref.label ?: ref.id, ref.shape ?: MermaidShape.RECT))
        return created
    }

    fun readGroup(): List<ParsedNodeRef> {
        val group = ArrayList<ParsedNodeRef>()
        while (true) {
            skipSpaces()
            val ref = parseMermaidNodeRef(text, pos, len)
            group.add(ref)
            pos = ref.next
            skipSpaces()
            if (pos < len && text[pos] == '&') {
                pos++
                continue
            }
            break
        }
        return group
    }

    var current = readGroup()
    while (true) {
        skipSpaces()
        if (pos >= len) {
            for (ref in current) register(ref)
            return
        }
        val edge = parseMermaidEdge(text, pos, len)
        pos = edge.next
        skipSpaces()
        var label = edge.label
        if (pos < len && text[pos] == '|') {
            val close = text.indexOf('|', pos + 1)
            if (close < 0) throw MermaidAbort()
            val pipeLabel = decodeMermaidLabel(text.substring(pos + 1, close))
            pos = close + 1
            if (pipeLabel.isNotEmpty()) label = pipeLabel
        }
        val target = readGroup()
        val fromIds = current.map { register(it) }
        val toIds = target.map { register(it) }
        for (from in fromIds) for (to in toIds) {
            if (edges.size >= MERMAID_MAX_EDGES) throw MermaidAbort()
            edges.add(MermaidEdge(from, to, edge.kind, label))
        }
        current = target
    }
}

private fun parseMermaidNodeRef(text: String, start: Int, end: Int): ParsedNodeRef {
    var i = start
    while (i < end && isMermaidIdChar(text[i])) i++
    if (i == start) throw MermaidAbort()
    val id = text.substring(start, i)
    if (id.length > MERMAID_MAX_ID || id.lowercase() in MERMAID_RESERVED) throw MermaidAbort()
    var j = i
    while (j < end && text[j].isWhitespace()) j++
    if (j < end && (text[j] == '[' || text[j] == '(' || text[j] == '{')) {
        val shape = readMermaidShape(text, j, end)
        return ParsedNodeRef(id, shape.label, shape.shape, shape.next)
    }
    return ParsedNodeRef(id, null, null, i)
}

private fun readMermaidShape(text: String, start: Int, end: Int): ParsedShape {
    fun clean(raw: String): String? = decodeMermaidLabel(raw).ifEmpty { null }

    /** 读取以 [open] 开头、以 [close] 结尾的形状，初始括号深度为 [initial]；引号内的括号不计数。 */
    fun balanced(openAt: Int, open: Char, close: Char, initial: Int): Pair<String, Int> {
        var depth = initial
        var quote = false
        var i = openAt
        while (i < end) {
            val c = text[i]
            if (quote) {
                if (c == '\\' && i + 1 < end) { i += 2; continue }
                if (c == '"') quote = false
                i++
                continue
            }
            when (c) {
                '"' -> quote = true
                open -> depth++
                close -> {
                    depth--
                    if (depth == 0) {
                        val closeStart = i - (initial - 1)
                        if (closeStart < openAt) throw MermaidAbort()
                        for (k in closeStart..i) if (text[k] != close) throw MermaidAbort()
                        return text.substring(openAt, closeStart) to i + 1
                    }
                }
            }
            i++
        }
        throw MermaidAbort()
    }

    fun untilToken(from: Int, token: String): Pair<String, Int> {
        var quote = false
        var i = from
        while (i + token.length <= end) {
            val c = text[i]
            if (quote) {
                if (c == '\\' && i + 1 < end) { i += 2; continue }
                if (c == '"') quote = false
                i++
                continue
            }
            if (c == '"') { quote = true; i++; continue }
            if (text.startsWith(token, i)) return text.substring(from, i) to i + token.length
            i++
        }
        throw MermaidAbort()
    }

    return when {
        text.startsWith("(((", start) -> {
            val r = balanced(start + 3, '(', ')', 3)
            ParsedShape(MermaidShape.DOUBLE_CIRCLE, clean(r.first), r.second)
        }
        text.startsWith("((", start) -> {
            val r = balanced(start + 2, '(', ')', 2)
            ParsedShape(MermaidShape.CIRCLE, clean(r.first), r.second)
        }
        text.startsWith("([", start) -> {
            val r = untilToken(start + 2, "])")
            ParsedShape(MermaidShape.STADIUM, clean(r.first), r.second)
        }
        text.startsWith("[[", start) -> {
            val r = balanced(start + 2, '[', ']', 2)
            ParsedShape(MermaidShape.SUBROUTINE, clean(r.first), r.second)
        }
        text.startsWith("[(", start) -> {
            val r = untilToken(start + 2, ")]")
            ParsedShape(MermaidShape.CYLINDER, clean(r.first), r.second)
        }
        text.startsWith("{{", start) -> {
            val r = balanced(start + 2, '{', '}', 2)
            ParsedShape(MermaidShape.HEXAGON, clean(r.first), r.second)
        }
        text.startsWith("[/", start) || text.startsWith("[\\", start) -> {
            val opening = text[start + 1]
            var quote = false
            var i = start + 2
            while (i < end) {
                val c = text[i]
                if (quote) {
                    if (c == '\\' && i + 1 < end) { i += 2; continue }
                    if (c == '"') quote = false
                    i++
                    continue
                }
                if (c == '"') { quote = true; i++; continue }
                if (c == ']') {
                    if (i == start + 2) throw MermaidAbort()
                    val closing = text[i - 1]
                    if (closing != '/' && closing != '\\') throw MermaidAbort()
                    val shape = when {
                        opening == '/' && closing == '/' -> MermaidShape.PARALLELOGRAM
                        opening == '\\' && closing == '\\' -> MermaidShape.PARALLELOGRAM_ALT
                        opening == '/' && closing == '\\' -> MermaidShape.TRAPEZOID
                        else -> MermaidShape.TRAPEZOID_ALT
                    }
                    return ParsedShape(shape, clean(text.substring(start + 2, i - 1)), i + 1)
                }
                i++
            }
            throw MermaidAbort()
        }
        text[start] == '[' -> {
            val r = balanced(start + 1, '[', ']', 1)
            ParsedShape(MermaidShape.RECT, clean(r.first), r.second)
        }
        text[start] == '(' -> {
            val r = balanced(start + 1, '(', ')', 1)
            ParsedShape(MermaidShape.ROUNDED, clean(r.first), r.second)
        }
        text[start] == '{' -> {
            val r = balanced(start + 1, '{', '}', 1)
            ParsedShape(MermaidShape.DIAMOND, clean(r.first), r.second)
        }
        else -> throw MermaidAbort()
    }
}

private fun parseMermaidEdge(text: String, start: Int, end: Int): ParsedEdge {
    if (text.startsWith("<-->", start)) return ParsedEdge(MermaidEdgeKind.BIDIRECTIONAL, null, start + 4)
    val c = text[start]
    when (c) {
        '-' -> {
            var run = 0
            while (start + run < end && text[start + run] == '-') run++
            val after = start + run
            if (run >= 2 && after < end && text[after] == '>') {
                return ParsedEdge(MermaidEdgeKind.SOLID_ARROW, null, after + 1)
            }
            if (run >= 3) return ParsedEdge(MermaidEdgeKind.SOLID_LINE, null, after)
            if (run == 2) {
                val r = scanMermaidDashLabel(text, start + 2, end)
                return ParsedEdge(r.kind, r.label, r.next)
            }
            if (run == 1 && start + 1 < end && text[start + 1] == '.') {
                if (text.startsWith("-.->", start)) return ParsedEdge(MermaidEdgeKind.DOTTED_ARROW, null, start + 4)
                if (text.startsWith("-.-", start)) return ParsedEdge(MermaidEdgeKind.DOTTED_LINE, null, start + 3)
                val r = scanMermaidDotLabel(text, start + 2, end)
                return ParsedEdge(r.kind, r.label, r.next)
            }
            throw MermaidAbort()
        }
        '=' -> {
            var run = 0
            while (start + run < end && text[start + run] == '=') run++
            val after = start + run
            if (run >= 2 && after < end && text[after] == '>') {
                return ParsedEdge(MermaidEdgeKind.THICK_ARROW, null, after + 1)
            }
            if (run >= 3) return ParsedEdge(MermaidEdgeKind.THICK_LINE, null, after)
            if (run == 2) {
                val r = scanMermaidEqualsLabel(text, start + 2, end)
                return ParsedEdge(r.kind, r.label, r.next)
            }
            throw MermaidAbort()
        }
        else -> throw MermaidAbort()
    }
}

/** 行内标签的实线写法：`A -- text --> B` / `A -- text --- B`。 */
private fun scanMermaidDashLabel(text: String, from: Int, end: Int): MermaidLabelScan {
    var i = from
    while (i < end) {
        if (text[i] == '-') {
            var run = 0
            while (i + run < end && text[i + run] == '-') run++
            val after = i + run
            if (after < end && text[after] == '>') {
                if (run >= 2) {
                    return MermaidLabelScan(MermaidEdgeKind.SOLID_ARROW, decodeMermaidLabel(text.substring(from, i)).ifEmpty { null }, after + 1)
                }
            } else if (run >= 3) {
                return MermaidLabelScan(MermaidEdgeKind.SOLID_LINE, decodeMermaidLabel(text.substring(from, i)).ifEmpty { null }, after)
            }
            i = after
            continue
        }
        i++
    }
    throw MermaidAbort()
}

/** 行内标签的粗线写法：`A == text ==> B` / `A == text === B`。 */
private fun scanMermaidEqualsLabel(text: String, from: Int, end: Int): MermaidLabelScan {
    var i = from
    while (i < end) {
        if (text[i] == '=') {
            var run = 0
            while (i + run < end && text[i + run] == '=') run++
            val after = i + run
            if (after < end && text[after] == '>') {
                if (run >= 2) {
                    return MermaidLabelScan(MermaidEdgeKind.THICK_ARROW, decodeMermaidLabel(text.substring(from, i)).ifEmpty { null }, after + 1)
                }
            } else if (run >= 3) {
                return MermaidLabelScan(MermaidEdgeKind.THICK_LINE, decodeMermaidLabel(text.substring(from, i)).ifEmpty { null }, after)
            }
            i = after
            continue
        }
        i++
    }
    throw MermaidAbort()
}

/** 行内标签的点线写法：`A -. text .-> B` / `A -. text .- B`。 */
private fun scanMermaidDotLabel(text: String, from: Int, end: Int): MermaidLabelScan {
    var i = from
    while (i < end) {
        if (text[i] == '.' && i + 1 < end) {
            if (text.startsWith(".->", i)) {
                return MermaidLabelScan(MermaidEdgeKind.DOTTED_ARROW, decodeMermaidLabel(text.substring(from, i)).ifEmpty { null }, i + 3)
            }
            if (text[i + 1] == '-' && (i + 2 >= end || text[i + 2] != '>')) {
                return MermaidLabelScan(MermaidEdgeKind.DOTTED_LINE, decodeMermaidLabel(text.substring(from, i)).ifEmpty { null }, i + 2)
            }
        }
        i++
    }
    throw MermaidAbort()
}

/** 去掉外层引号、解码 `<br>` 与 Mermaid 实体（`#quot;`、`#35;`、`&amp;` 等）。 */
private fun decodeMermaidLabel(raw: String): String {
    var t = raw.trim()
    if (t.length >= 2 && t.first() == '"' && t.last() == '"') {
        t = t.substring(1, t.length - 1).replace("\\\"", "\"").replace("\\\\", "\\")
    }
    t = t.replace(MERMAID_BREAK, "\n")
    if ('#' in t || '&' in t) {
        t = MERMAID_ENTITY.replace(t) { m ->
            val body = m.groupValues[2]
            val code = when {
                body.startsWith("x", ignoreCase = true) -> body.substring(1).toIntOrNull(16)
                else -> body.toIntOrNull()
            }
            if (code != null) {
                if (code in 32..0xD7FF || code in 0xE000..0x10FFFF) String(Character.toChars(code)) else m.value
            } else when (body.lowercase()) {
                "quot" -> "\""
                "amp" -> "&"
                "lt" -> "<"
                "gt" -> ">"
                "nbsp" -> " "
                "apos" -> "'"
                else -> m.value
            }
        }
    }
    t = t.trim()
    if (t.length > MERMAID_MAX_LABEL) throw MermaidAbort()
    return t
}

// ---------------------------------------------------------------------------
// 几何布局（纯 Kotlin，可在 JVM 单测中直接断言）
// ---------------------------------------------------------------------------

internal data class MermaidPoint(val x: Float, val y: Float)

internal data class MermaidTextSize(val width: Float, val height: Float)

internal data class MermaidNodeSize(val width: Float, val height: Float)

internal data class MermaidRect(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top
    val centerX: Float get() = (left + right) / 2f
    val centerY: Float get() = (top + bottom) / 2f
    fun contains(x: Float, y: Float): Boolean = x >= left && x <= right && y >= top && y <= bottom
    fun overlaps(other: MermaidRect): Boolean =
        right > other.left && other.right > left && bottom > other.top && other.bottom > top
}

internal data class MermaidPlacedNode(val index: Int, val layer: Int, val rect: MermaidRect)

internal data class MermaidLabelBox(
    val centerX: Float,
    val centerY: Float,
    val width: Float,
    val height: Float
) {
    val left: Float get() = centerX - width / 2f
    val top: Float get() = centerY - height / 2f
    val right: Float get() = centerX + width / 2f
    val bottom: Float get() = centerY + height / 2f
    fun bounds(): MermaidRect = MermaidRect(left, top, right, bottom)
}

internal data class MermaidEdgeRoute(
    val edge: Int,
    /** 屏幕坐标折线；首尾点落在源/目标节点边界上，最后一段方向即箭头方向。 */
    val points: List<MermaidPoint>,
    val label: MermaidLabelBox? = null
)

internal data class MermaidLayout(
    val width: Float,
    val height: Float,
    val nodes: List<MermaidPlacedNode>,
    val edges: List<MermaidEdgeRoute>
)

/**
 * 布局间距。默认值按 px 给出（在 mdpi 下等于 dp）；Compose 里用 density 把 dp 换算成 px 后传入。
 */
internal data class MermaidLayoutConfig(
    val layerGap: Float = 46f,
    val nodeGap: Float = 24f,
    val margin: Float = 4f,
    val labelPadding: Float = 4f,
    val selfLoopSize: Float = 18f,
    /** 同一节点同侧有多条边时，端点沿节点宽度铺开的比例上限（0..1）。 */
    val anchorSpread: Float = 0.6f
)

/**
 * 简化 Sugiyama 分层布局：
 *   1. DFS 去掉回边（自环单列）后按最长路径分层；
 *   2. 跨层边插入虚拟节点，层内用重心法（barycenter）排序减少交叉；
 *   3. 交叉轴按节点尺寸排开（同层不重叠），主轴按层居中并留 layerGap；
 *   4. 相邻层直连；跨层/回边经虚拟节点绕行；自环在节点一侧成环；
 *   5. 端点在同节点同侧按目标位置铺开，保证多条边可区分。
 * 方向统一在“主轴/交叉轴”坐标系计算，再映射到 TD/LR/RL/BT 的屏幕矩形。
 *
 * @param nodeSizes 与 flow.nodes 一一对应的节点外框尺寸（由文字测量 + 形状留白得到）。
 * @param labelSizes 边下标 -> 边标签文字尺寸（不含 labelPadding）；未提供的边不画标签。
 */
internal fun layoutMermaid(
    flow: MermaidFlow,
    nodeSizes: List<MermaidNodeSize>,
    labelSizes: Map<Int, MermaidTextSize> = emptyMap(),
    config: MermaidLayoutConfig = MermaidLayoutConfig()
): MermaidLayout {
    require(nodeSizes.size == flow.nodes.size) { "nodeSizes must match flow.nodes" }
    require(labelSizes.keys.all { it in flow.edges.indices }) { "labelSizes index out of range" }

    val n = flow.nodes.size
    val edges = flow.edges
    val m = edges.size
    if (n == 0) return MermaidLayout(0f, 0f, emptyList(), emptyList())

    val horizontal = flow.direction == MermaidDirection.LR || flow.direction == MermaidDirection.RL
    val gap = config.layerGap.coerceAtLeast(0f)
    val margin = config.margin.coerceAtLeast(0f)
    val nodeGap = config.nodeGap.coerceAtLeast(0f)

    // 主轴：TD/BT 上是 y（层向下/向上推进），LR/RL 上是 x。交叉轴是另一方向。
    val mainSize = FloatArray(n) { i ->
        val v = if (horizontal) nodeSizes[i].width else nodeSizes[i].height
        if (v.isFinite() && v > 0f) v else 0f
    }
    val crossSize = FloatArray(n) { i ->
        val v = if (horizontal) nodeSizes[i].height else nodeSizes[i].width
        if (v.isFinite() && v > 0f) v else 0f
    }

    // 1. DFS 找回边；自环单独处理。
    val outEdges = Array(n) { ArrayList<Int>() }
    for (ei in 0 until m) outEdges[edges[ei].from].add(ei)
    val state = IntArray(n)
    val back = BooleanArray(m)
    val self = BooleanArray(m)
    fun dfs(u: Int) {
        state[u] = 1
        for (ei in outEdges[u]) {
            val v = edges[ei].to
            if (v == u) {
                self[ei] = true
                continue
            }
            when (state[v]) {
                0 -> dfs(v)
                1 -> back[ei] = true
                else -> Unit
            }
        }
        state[u] = 2
    }
    for (i in 0 until n) if (state[i] == 0) dfs(i)

    // 2. 去回边后在 DAG 上做最长路径分层。DFS 已保证剩余边无环。
    val indegree = IntArray(n)
    for (ei in 0 until m) if (!back[ei] && !self[ei]) indegree[edges[ei].to]++
    val queue = ArrayDeque<Int>()
    for (i in 0 until n) if (indegree[i] == 0) queue.addLast(i)
    val layer = IntArray(n)
    var visited = 0
    while (queue.isNotEmpty()) {
        val u = queue.removeFirst()
        visited++
        for (ei in outEdges[u]) {
            if (back[ei] || self[ei]) continue
            val v = edges[ei].to
            if (layer[v] < layer[u] + 1) layer[v] = layer[u] + 1
            indegree[v]--
            if (indegree[v] == 0) queue.addLast(v)
        }
    }
    // 理论上不会发生；万一发生，退回按出现顺序分层，保证不崩溃也不死循环。
    if (visited != n) for (i in 0 until n) layer[i] = i

    // 3. 为每条非自环边建立布局链：回边反向（稍后把折线倒过来画），跨层边补虚拟节点。
    data class Chain(val edge: Int, val reversed: Boolean, val ids: IntArray)

    val chainList = ArrayList<Chain>()
    val chainOfEdge = IntArray(m) { -1 }
    val selfLoops = ArrayList<Int>()
    val layoutLayer = ArrayList<Int>()
    val layoutCross = ArrayList<Float>()
    val layoutMain = ArrayList<Float>()
    for (i in 0 until n) {
        layoutLayer.add(layer[i])
        layoutCross.add(crossSize[i])
        layoutMain.add(mainSize[i])
    }
    for (ei in 0 until m) {
        val e = edges[ei]
        if (e.from == e.to) {
            selfLoops.add(ei)
            continue
        }
        val reversed = back[ei]
        val a = if (reversed) e.to else e.from
        val b = if (reversed) e.from else e.to
        val ids = ArrayList<Int>()
        ids.add(a)
        val spans = max(0, layer[b] - layer[a] - 1)
        if (spans > 0 && layoutLayer.size + spans <= MERMAID_MAX_LAYOUT_NODES) {
            for (l in layer[a] + 1 until layer[b]) {
                val dummy = layoutLayer.size
                layoutLayer.add(l)
                layoutCross.add(0f)
                layoutMain.add(0f)
                ids.add(dummy)
            }
        }
        ids.add(b)
        val chain = Chain(ei, reversed, ids.toIntArray())
        chainOfEdge[ei] = chainList.size
        chainList.add(chain)
    }

    val totalLayout = layoutLayer.size
    val layerCount = (0 until totalLayout).maxOf { layoutLayer[it] } + 1
    val layers = List(layerCount) { ArrayList<Int>() }
    for (i in 0 until totalLayout) layers[layoutLayer[i]].add(i)

    // 4. 层内排序：6 轮重心法（前向/后向交替），无邻居时保持原位，保证确定性。
    val adj = Array(totalLayout) { ArrayList<Int>() }
    for (c in chainList) {
        for (k in 0 until c.ids.size - 1) {
            val u = c.ids[k]
            val v = c.ids[k + 1]
            adj[u].add(v)
            adj[v].add(u)
        }
    }
    val pos = IntArray(totalLayout)
    for (li in 0 until layerCount) for ((k, node) in layers[li].withIndex()) pos[node] = k
    fun reorderLayer(li: Int, reference: Int) {
        val list = layers[li]
        if (list.size < 2) return
        val score = HashMap<Int, Float>(list.size * 2)
        for (node in list) {
            var sum = 0f
            var count = 0
            for (other in adj[node]) {
                if (layoutLayer[other] == reference) {
                    sum += pos[other]
                    count++
                }
            }
            score[node] = if (count == 0) pos[node].toFloat() else sum / count
        }
        list.sortWith(compareBy<Int> { score[it] ?: 0f }.thenBy { pos[it] })
        for ((k, node) in list.withIndex()) pos[node] = k
    }
    repeat(6) { sweep ->
        if (sweep % 2 == 0) {
            for (li in 1 until layerCount) reorderLayer(li, li - 1)
        } else {
            for (li in layerCount - 2 downTo 0) reorderLayer(li, li + 1)
        }
    }

    // 5. 交叉轴：每层节点按宽度(D)或高度(LR)排开并整体居中；同层绝不重叠。
    val layerCrossExtent = FloatArray(layerCount)
    for (li in 0 until layerCount) {
        var sum = 0f
        for ((k, node) in layers[li].withIndex()) {
            sum += layoutCross[node]
            if (k > 0) sum += nodeGap
        }
        layerCrossExtent[li] = sum
    }
    var maxCross = 0f
    for (v in layerCrossExtent) if (v > maxCross) maxCross = v
    val crossStart = FloatArray(totalLayout)
    for (li in 0 until layerCount) {
        var c = margin + (maxCross - layerCrossExtent[li]) / 2f
        for (node in layers[li]) {
            crossStart[node] = c
            c += layoutCross[node] + nodeGap
        }
    }

    // 6. 主轴：每层取该层最大节点尺寸（同层节点等高/等宽对齐），层间留 layerGap。
    val layerMainExtent = FloatArray(layerCount)
    for (li in 0 until layerCount) {
        var mx = 0f
        for (node in layers[li]) if (layoutMain[node] > mx) mx = layoutMain[node]
        layerMainExtent[li] = mx
    }
    val layerMainStart = FloatArray(layerCount)
    var cursor = margin
    for (li in 0 until layerCount) {
        layerMainStart[li] = cursor
        cursor += layerMainExtent[li] + gap
    }
    val totalMain = cursor - gap + margin
    val totalCross = maxCross + 2f * margin

    // 主轴/交叉轴坐标 -> 屏幕坐标。
    fun toScreen(main: Float, cross: Float): MermaidPoint = when (flow.direction) {
        MermaidDirection.TD -> MermaidPoint(cross, main)
        MermaidDirection.BT -> MermaidPoint(cross, totalMain - main)
        MermaidDirection.LR -> MermaidPoint(main, cross)
        MermaidDirection.RL -> MermaidPoint(totalMain - main, cross)
    }

    // 各布局节点在“主轴/交叉轴”坐标系里的范围（原始节点占满本层主轴范围，虚拟节点是点）。
    val canonMainStart = FloatArray(totalLayout)
    val canonMainEnd = FloatArray(totalLayout)
    val canonCrossStart = FloatArray(totalLayout)
    val canonCrossEnd = FloatArray(totalLayout)
    for (i in 0 until totalLayout) {
        val l = layoutLayer[i]
        if (i < n) {
            canonMainStart[i] = layerMainStart[l]
            canonMainEnd[i] = layerMainStart[l] + layerMainExtent[l]
            canonCrossStart[i] = crossStart[i]
            canonCrossEnd[i] = crossStart[i] + layoutCross[i]
        } else {
            val mid = layerMainStart[l] + layerMainExtent[l] / 2f
            canonMainStart[i] = mid
            canonMainEnd[i] = mid
            canonCrossStart[i] = crossStart[i]
            canonCrossEnd[i] = crossStart[i]
        }
    }
    fun canonicalCrossCenter(node: Int): Float = (canonCrossStart[node] + canonCrossEnd[node]) / 2f

    // 7. 端点铺开：同一节点同一侧（链首出、链尾入）有多条边时，按远端位置排序后沿节点跨向铺开。
    val exitCross = FloatArray(chainList.size)
    val entryCross = FloatArray(chainList.size)
    val startGroups = HashMap<Int, ArrayList<Int>>()
    val endGroups = HashMap<Int, ArrayList<Int>>()
    for ((ci, c) in chainList.withIndex()) {
        startGroups.getOrPut(c.ids.first()) { ArrayList() }.add(ci)
        endGroups.getOrPut(c.ids.last()) { ArrayList() }.add(ci)
    }
    fun spreadFactor(shape: MermaidShape): Float = when (shape) {
        MermaidShape.DIAMOND, MermaidShape.CIRCLE, MermaidShape.DOUBLE_CIRCLE -> 0f
        MermaidShape.HEXAGON, MermaidShape.TRAPEZOID, MermaidShape.TRAPEZOID_ALT,
        MermaidShape.PARALLELOGRAM, MermaidShape.PARALLELOGRAM_ALT -> 0.5f
        else -> 1f
    }
    for ((node, group) in startGroups) {
        val center = canonicalCrossCenter(node)
        val span = (canonCrossEnd[node] - canonCrossStart[node]) * config.anchorSpread * spreadFactor(flow.nodes[node].shape)
        if (group.size < 2 || span <= 0f) {
            for (ci in group) exitCross[ci] = center
            continue
        }
        val sorted = group.sortedWith(compareBy<Int> { ci -> canonicalCrossCenter(chainList[ci].ids.last()) }.thenBy { it })
        val step = span / (sorted.size - 1)
        for ((k, ci) in sorted.withIndex()) exitCross[ci] = center - span / 2f + step * k
    }
    for ((node, group) in endGroups) {
        val center = canonicalCrossCenter(node)
        val span = (canonCrossEnd[node] - canonCrossStart[node]) * config.anchorSpread * spreadFactor(flow.nodes[node].shape)
        if (group.size < 2 || span <= 0f) {
            for (ci in group) entryCross[ci] = center
            continue
        }
        val sorted = group.sortedWith(compareBy<Int> { ci -> canonicalCrossCenter(chainList[ci].ids.first()) }.thenBy { it })
        val step = span / (sorted.size - 1)
        for ((k, ci) in sorted.withIndex()) entryCross[ci] = center - span / 2f + step * k
    }

    // 8. 节点矩形。
    val placedNodes = ArrayList<MermaidPlacedNode>(n)
    for (i in 0 until n) {
        val w = nodeSizes[i].width.coerceAtLeast(0f)
        val h = nodeSizes[i].height.coerceAtLeast(0f)
        val l = layoutLayer[i]
        val mainStart = layerMainStart[l]
        val mainEnd = mainStart + layerMainExtent[l]
        val crossStartValue = crossStart[i]
        val rect = when (flow.direction) {
            MermaidDirection.TD -> MermaidRect(crossStartValue, mainStart, crossStartValue + w, mainEnd)
            MermaidDirection.BT -> MermaidRect(crossStartValue, totalMain - mainEnd, crossStartValue + w, totalMain - mainStart)
            MermaidDirection.LR -> MermaidRect(mainStart, crossStartValue, mainEnd, crossStartValue + h)
            MermaidDirection.RL -> MermaidRect(totalMain - mainEnd, crossStartValue, totalMain - mainStart, crossStartValue + h)
        }
        placedNodes.add(MermaidPlacedNode(i, l, rect))
    }

    // 9. 折线。
    val chainPoints = Array(chainList.size) { ci ->
        val c = chainList[ci]
        val first = c.ids.first()
        val last = c.ids.last()
        val canon = ArrayList<MermaidPoint>(c.ids.size + 1)
        canon.add(MermaidPoint(canonMainEnd[first], exitCross[ci]))
        for (k in 1 until c.ids.size - 1) {
            val d = c.ids[k]
            canon.add(MermaidPoint(canonMainStart[d], canonicalCrossCenter(d)))
        }
        canon.add(MermaidPoint(canonMainStart[last], entryCross[ci]))
        val screen = canon.map { toScreen(it.x, it.y) }
        if (c.reversed) screen.asReversed().toList() else screen
    }

    fun labelBoxFor(edge: Int, center: MermaidPoint): MermaidLabelBox? {
        val raw = labelSizes[edge] ?: return null
        val w = (if (raw.width.isFinite() && raw.width > 0f) raw.width else 0f) + 2f * config.labelPadding.coerceAtLeast(0f)
        val h = (if (raw.height.isFinite() && raw.height > 0f) raw.height else 0f) + 2f * config.labelPadding.coerceAtLeast(0f)
        return MermaidLabelBox(center.x, center.y, w, h)
    }

    val routes = ArrayList<MermaidEdgeRoute>(m)
    for (ei in 0 until m) {
        if (selfLoops.contains(ei)) continue
        val ci = chainOfEdge[ei]
        if (ci < 0) continue
        val points = chainPoints[ci]
        routes.add(MermaidEdgeRoute(ei, points, labelBoxFor(ei, mermaidPolylineMidpoint(points))))
    }

    // 10. 自环：从节点一侧向外绕一个小回环，箭头回到节点边界；多个自环依次外扩。
    val selfCount = HashMap<Int, Int>()
    for (ei in selfLoops) {
        val node = edges[ei].from
        val ordinal = selfCount.getOrDefault(node, 0)
        selfCount[node] = ordinal + 1
        val mainMid = (canonMainStart[node] + canonMainEnd[node]) / 2f
        val half = min((canonMainEnd[node] - canonMainStart[node]) * 0.25f, config.selfLoopSize.coerceAtLeast(0f) * 0.7f)
        val lane = canonCrossEnd[node] + config.selfLoopSize.coerceAtLeast(0f) * (ordinal + 1) + 4f * ordinal
        val canon = listOf(
            MermaidPoint(mainMid - half, canonCrossEnd[node]),
            MermaidPoint(mainMid - half, lane),
            MermaidPoint(mainMid + half, lane),
            MermaidPoint(mainMid + half, canonCrossEnd[node])
        )
        val points = canon.map { toScreen(it.x, it.y) }
        val raw = labelSizes[ei]
        val label = if (raw != null) {
            val w = (if (raw.width.isFinite() && raw.width > 0f) raw.width else 0f) + 2f * config.labelPadding.coerceAtLeast(0f)
            val h = (if (raw.height.isFinite() && raw.height > 0f) raw.height else 0f) + 2f * config.labelPadding.coerceAtLeast(0f)
            val beyond = if (horizontal) h else w
            val center = toScreen(mainMid, lane + 4f + beyond / 2f)
            MermaidLabelBox(center.x, center.y, w, h)
        } else null
        routes.add(MermaidEdgeRoute(ei, points, label))
    }
    routes.sortBy { it.edge }

    // 11. 包络：自环/标签可能超出按节点算出的画布，按实际元素扩张并在左侧/上方留白时整体平移。
    var minX = Float.POSITIVE_INFINITY
    var minY = Float.POSITIVE_INFINITY
    var maxX = Float.NEGATIVE_INFINITY
    var maxY = Float.NEGATIVE_INFINITY
    fun include(x: Float, y: Float) {
        if (x < minX) minX = x
        if (y < minY) minY = y
        if (x > maxX) maxX = x
        if (y > maxY) maxY = y
    }
    for (p in placedNodes) {
        include(p.rect.left, p.rect.top)
        include(p.rect.right, p.rect.bottom)
    }
    for (r in routes) {
        for (p in r.points) include(p.x, p.y)
        val box = r.label
        if (box != null) {
            include(box.left, box.top)
            include(box.right, box.bottom)
        }
    }
    // 标签/自环超出节点包络时扩张画布；若越过左/上边界，整体平移并保留 margin。
    val shiftX = if (minX < margin) margin - minX else 0f
    val shiftY = if (minY < margin) margin - minY else 0f
    val baseWidth = if (horizontal) totalMain else totalCross
    val baseHeight = if (horizontal) totalCross else totalMain
    val width = max(baseWidth, maxX + margin) + shiftX
    val height = max(baseHeight, maxY + margin) + shiftY

    val finalNodes = if (shiftX == 0f && shiftY == 0f) placedNodes else placedNodes.map { p ->
        val r = p.rect
        MermaidPlacedNode(p.index, p.layer, MermaidRect(r.left + shiftX, r.top + shiftY, r.right + shiftX, r.bottom + shiftY))
    }
    val finalRoutes = if (shiftX == 0f && shiftY == 0f) routes else routes.map { r ->
        MermaidEdgeRoute(
            r.edge,
            r.points.map { MermaidPoint(it.x + shiftX, it.y + shiftY) },
            r.label?.let { it.copy(centerX = it.centerX + shiftX, centerY = it.centerY + shiftY) }
        )
    }
    return MermaidLayout(width, height, finalNodes, finalRoutes)
}

/** 折线按弧长取中点；用于把边标签放在连线中间。 */
internal fun mermaidPolylineMidpoint(points: List<MermaidPoint>): MermaidPoint {
    if (points.isEmpty()) return MermaidPoint(0f, 0f)
    if (points.size == 1) return points[0]
    var total = 0f
    for (i in 1 until points.size) total += mermaidDistance(points[i - 1], points[i])
    if (total <= 0f) return points[0]
    var remaining = total / 2f
    for (i in 1 until points.size) {
        val from = points[i - 1]
        val to = points[i]
        val seg = mermaidDistance(from, to)
        if (seg > 0f && remaining <= seg) {
            val t = remaining / seg
            return MermaidPoint(from.x + (to.x - from.x) * t, from.y + (to.y - from.y) * t)
        }
        remaining -= seg
    }
    return points.last()
}

private fun mermaidDistance(a: MermaidPoint, b: MermaidPoint): Float {
    val dx = a.x - b.x
    val dy = a.y - b.y
    return sqrt(dx * dx + dy * dy)
}

/**
 * 由文字实测尺寸计算节点外框（纯函数，方便单测）。
 * 菱形/圆形/六边形等留出足够空白，保证文字外接矩形落在形状内部。
 */
internal fun nodeBoxForShape(
    shape: MermaidShape,
    textWidth: Float,
    textHeight: Float,
    padH: Float,
    padV: Float
): MermaidNodeSize {
    val tw = if (textWidth.isFinite() && textWidth > 0f) textWidth else 0f
    val th = if (textHeight.isFinite() && textHeight > 0f) textHeight else 0f
    val ph = if (padH.isFinite() && padH > 0f) padH else 0f
    val pv = if (padV.isFinite() && padV > 0f) padV else 0f
    return when (shape) {
        MermaidShape.RECT, MermaidShape.ROUNDED, MermaidShape.STADIUM, MermaidShape.SUBROUTINE ->
            MermaidNodeSize(tw + 2f * ph, th + 2f * pv)
        MermaidShape.DIAMOND ->
            // 文本矩形 (tw,th) 居中时需满足 tw/w + th/h <= 1；1/1.9 + 1/2.3 ≈ 0.961 < 1。
            MermaidNodeSize(tw * 1.9f + 2f * ph, th * 2.3f + 2f * pv)
        MermaidShape.CIRCLE, MermaidShape.DOUBLE_CIRCLE -> {
            val side = hypot(tw, th) + 2f * ph
            MermaidNodeSize(side, side)
        }
        MermaidShape.HEXAGON ->
            MermaidNodeSize(tw + 2f * max(ph, tw * 0.28f), th + 2f * pv)
        MermaidShape.CYLINDER ->
            MermaidNodeSize(tw + 2f * ph, th + 2f * pv + 2f * mermaidCylinderRadius(pv))
        MermaidShape.PARALLELOGRAM, MermaidShape.PARALLELOGRAM_ALT ->
            MermaidNodeSize(tw + 2f * ph + 2f * mermaidParallelogramSkew(ph), th + 2f * pv)
        MermaidShape.TRAPEZOID, MermaidShape.TRAPEZOID_ALT ->
            MermaidNodeSize(tw + 2f * max(ph, tw * 0.35f), th + 2f * pv)
    }
}

internal fun mermaidCylinderRadius(padV: Float): Float = (if (padV.isFinite() && padV > 0f) padV else 0f) * 0.7f

internal fun mermaidParallelogramSkew(padH: Float): Float = (if (padH.isFinite() && padH > 0f) padH else 0f) * 0.75f

// ---------------------------------------------------------------------------
// Compose 绘制
// ---------------------------------------------------------------------------

private const val MERMAID_NODE_PAD_H_DP = 12f
private const val MERMAID_NODE_PAD_V_DP = 8f
private const val MERMAID_NODE_MAX_TEXT_DP = 168f
private const val MERMAID_NODE_MAX_LINES = 4
private const val MERMAID_EDGE_MAX_TEXT_DP = 160f
private const val MERMAID_EDGE_MAX_LINES = 2
private const val MERMAID_LAYER_GAP_DP = 46f
private const val MERMAID_NODE_GAP_DP = 24f
private const val MERMAID_MARGIN_DP = 4f
private const val MERMAID_LABEL_PAD_DP = 4f
private const val MERMAID_SELF_LOOP_DP = 18f

private data class MermaidScene(
    val layout: MermaidLayout,
    val nodeTexts: List<TextLayoutResult>,
    val edgeTexts: Map<Int, TextLayoutResult>
)

/**
 * 绘制一张 Mermaid 流程图。
 *
 * - 只对当前组合块测量/绘制，不做位图缓存；文字用 rememberTextMeasurer，Canvas drawText。
 * - 宽图在组件内部横向滚动（horizontalScroll）；高度随内容自适应。
 * - 颜色全部取自 MaterialTheme.colorScheme（onSurface / surfaceVariant / outline / primary），跟随深色主题。
 * - [flow] 应来自 [parseMermaid]；解析失败由调用方回退到源码显示（本组件不接收 null）。
 */
@Composable
internal fun MermaidDiagram(flow: MermaidFlow, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    val nodeStyle = remember(colors.onSurface) {
        TextStyle(
            color = colors.onSurface,
            fontSize = 14.sp,
            lineHeight = 19.sp,
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.Center
        )
    }
    val edgeStyle = remember(colors.onSurface) {
        TextStyle(
            color = colors.onSurface,
            fontSize = 12.sp,
            lineHeight = 15.sp,
            textAlign = TextAlign.Center
        )
    }
    val scene = remember(flow, nodeStyle, edgeStyle, density, measurer) {
        measureMermaid(flow, measurer, density, nodeStyle, edgeStyle)
    }
    val layout = scene.layout
    if (layout.nodes.isEmpty()) return

    BoxWithConstraints(modifier.fillMaxWidth()) {
        val widthDp = with(density) { layout.width.toDp() }
        val heightDp = with(density) { layout.height.toDp() }
        val viewport = maxWidth
        val side = if (viewport.value.isFinite() && viewport > widthDp) (viewport - widthDp) / 2 else 0.dp
        Box(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
            Canvas(Modifier.padding(start = side).size(widthDp, heightDp)) {
                val outline = colors.outline
                val primary = colors.primary
                val nodeFill = colors.surfaceVariant
                val onSurface = colors.onSurface
                val labelFill = colors.surfaceVariant

                // 先画边，再画节点（节点填充盖住连线端头），最后画文字和边标签。
                for (route in layout.edges) {
                    val kind = flow.edges.getOrNull(route.edge)?.kind ?: continue
                    drawMermaidEdge(kind, route.points, outline, primary)
                }
                for (placed in layout.nodes) {
                    val node = flow.nodes[placed.index]
                    drawMermaidNodeShape(node.shape, placed.rect, nodeFill, outline, 1.25.dp.toPx())
                }
                for (placed in layout.nodes) {
                    val node = flow.nodes[placed.index]
                    val text = scene.nodeTexts[placed.index]
                    val centerY = if (node.shape == MermaidShape.CYLINDER) {
                        placed.rect.centerY + mermaidCylinderRadius(MERMAID_NODE_PAD_V_DP.dp.toPx())
                    } else placed.rect.centerY
                    drawText(
                        textLayoutResult = text,
                        color = onSurface,
                        topLeft = Offset(
                            placed.rect.centerX - text.size.width / 2f,
                            centerY - text.size.height / 2f
                        )
                    )
                }
                for (route in layout.edges) {
                    val label = route.label ?: continue
                    val text = scene.edgeTexts[route.edge] ?: continue
                    drawRoundRect(
                        color = labelFill,
                        topLeft = Offset(label.left, label.top),
                        size = Size(label.width, label.height),
                        cornerRadius = CornerRadius(4.dp.toPx())
                    )
                    drawText(
                        textLayoutResult = text,
                        color = onSurface,
                        topLeft = Offset(
                            label.centerX - text.size.width / 2f,
                            label.centerY - text.size.height / 2f
                        )
                    )
                }
            }
        }
    }
}

private fun measureMermaid(
    flow: MermaidFlow,
    measurer: TextMeasurer,
    density: Density,
    nodeStyle: TextStyle,
    edgeStyle: TextStyle
): MermaidScene {
    val padH = with(density) { MERMAID_NODE_PAD_H_DP.dp.toPx() }
    val padV = with(density) { MERMAID_NODE_PAD_V_DP.dp.toPx() }
    val maxNodeText = with(density) { MERMAID_NODE_MAX_TEXT_DP.dp.roundToPx() }.coerceAtLeast(1)

    val nodeTexts = flow.nodes.map { node ->
        measurer.measure(
            text = AnnotatedString(node.label),
            style = nodeStyle,
            overflow = TextOverflow.Ellipsis,
            softWrap = true,
            maxLines = MERMAID_NODE_MAX_LINES,
            constraints = Constraints(maxWidth = maxNodeText)
        )
    }
    val nodeSizes = flow.nodes.mapIndexed { i, node ->
        val text = nodeTexts[i]
        nodeBoxForShape(node.shape, text.size.width.toFloat(), text.size.height.toFloat(), padH, padV)
    }

    val maxEdgeText = with(density) { MERMAID_EDGE_MAX_TEXT_DP.dp.roundToPx() }.coerceAtLeast(1)
    val edgeTexts = HashMap<Int, TextLayoutResult>()
    val labelSizes = HashMap<Int, MermaidTextSize>()
    for ((i, edge) in flow.edges.withIndex()) {
        val label = edge.label ?: continue
        val text = measurer.measure(
            text = AnnotatedString(label),
            style = edgeStyle,
            overflow = TextOverflow.Ellipsis,
            softWrap = true,
            maxLines = MERMAID_EDGE_MAX_LINES,
            constraints = Constraints(maxWidth = maxEdgeText)
        )
        edgeTexts[i] = text
        labelSizes[i] = MermaidTextSize(text.size.width.toFloat(), text.size.height.toFloat())
    }

    val config = MermaidLayoutConfig(
        layerGap = with(density) { MERMAID_LAYER_GAP_DP.dp.toPx() },
        nodeGap = with(density) { MERMAID_NODE_GAP_DP.dp.toPx() },
        margin = with(density) { MERMAID_MARGIN_DP.dp.toPx() },
        labelPadding = with(density) { MERMAID_LABEL_PAD_DP.dp.toPx() },
        selfLoopSize = with(density) { MERMAID_SELF_LOOP_DP.dp.toPx() }
    )
    val layout = layoutMermaid(flow, nodeSizes, labelSizes, config)
    return MermaidScene(layout, nodeTexts, edgeTexts)
}

private fun DrawScope.drawMermaidNodeShape(
    shape: MermaidShape,
    rect: MermaidRect,
    fill: Color,
    line: Color,
    lineWidth: Float
) {
    val left = rect.left
    val top = rect.top
    val w = rect.width
    val h = rect.height
    if (w <= 0f || h <= 0f) return
    val right = left + w
    val bottom = top + h
    val fillStroke = Stroke(width = lineWidth)

    fun filled(path: Path) {
        drawPath(path, fill)
        drawPath(path, line, style = Stroke(width = lineWidth, join = StrokeJoin.Round))
    }

    fun polygon(vararg xs: Float, ys: FloatArray): Path {
        val path = Path()
        for (i in xs.indices) {
            if (i == 0) path.moveTo(xs[i], ys[i]) else path.lineTo(xs[i], ys[i])
        }
        path.close()
        return path
    }

    when (shape) {
        MermaidShape.RECT -> {
            val r = CornerRadius(3.dp.toPx())
            drawRoundRect(fill, Offset(left, top), Size(w, h), r)
            drawRoundRect(line, Offset(left, top), Size(w, h), r, style = fillStroke)
        }
        MermaidShape.ROUNDED -> {
            val r = CornerRadius(min(h / 2f, 12.dp.toPx()))
            drawRoundRect(fill, Offset(left, top), Size(w, h), r)
            drawRoundRect(line, Offset(left, top), Size(w, h), r, style = fillStroke)
        }
        MermaidShape.STADIUM -> {
            val r = CornerRadius(h / 2f)
            drawRoundRect(fill, Offset(left, top), Size(w, h), r)
            drawRoundRect(line, Offset(left, top), Size(w, h), r, style = fillStroke)
        }
        MermaidShape.DIAMOND -> {
            filled(
                polygon(
                    left + w / 2f, right, left + w / 2f, left,
                    ys = floatArrayOf(top, top + h / 2f, bottom, top + h / 2f)
                )
            )
        }
        MermaidShape.CIRCLE -> {
            drawOval(fill, Offset(left, top), Size(w, h))
            drawOval(line, Offset(left, top), Size(w, h), style = fillStroke)
        }
        MermaidShape.DOUBLE_CIRCLE -> {
            drawOval(fill, Offset(left, top), Size(w, h))
            drawOval(line, Offset(left, top), Size(w, h), style = fillStroke)
            val inset = min(3.dp.toPx(), min(w, h) * 0.08f)
            if (inset > 0f) {
                drawOval(
                    line,
                    Offset(left + inset, top + inset),
                    Size(w - 2f * inset, h - 2f * inset),
                    style = Stroke(width = lineWidth * 0.8f)
                )
            }
        }
        MermaidShape.HEXAGON -> {
            filled(
                polygon(
                    left + w * 0.18f, left + w * 0.82f, right, left + w * 0.82f, left + w * 0.18f, left,
                    ys = floatArrayOf(top, top, top + h / 2f, bottom, bottom, top + h / 2f)
                )
            )
        }
        MermaidShape.SUBROUTINE -> {
            val r = CornerRadius(3.dp.toPx())
            drawRoundRect(fill, Offset(left, top), Size(w, h), r)
            drawRoundRect(line, Offset(left, top), Size(w, h), r, style = fillStroke)
            val inset = min(5.dp.toPx(), w * 0.2f)
            drawLine(line, Offset(left + inset, top), Offset(left + inset, bottom), strokeWidth = lineWidth)
            drawLine(line, Offset(right - inset, top), Offset(right - inset, bottom), strokeWidth = lineWidth)
        }
        MermaidShape.CYLINDER -> {
            val ry = mermaidCylinderRadius(MERMAID_NODE_PAD_V_DP.dp.toPx())
            if (ry > 0f && 2f * ry < h) {
                drawOval(fill, Offset(left, bottom - 2f * ry), Size(w, 2f * ry))
                drawRect(fill, Offset(left, top + ry), Size(w, h - 2f * ry))
                drawOval(fill, Offset(left, top), Size(w, 2f * ry))
                drawOval(line, Offset(left, top), Size(w, 2f * ry), style = fillStroke)
                drawLine(line, Offset(left, top + ry), Offset(left, bottom - ry), strokeWidth = lineWidth)
                drawLine(line, Offset(right, top + ry), Offset(right, bottom - ry), strokeWidth = lineWidth)
                val arc = Path().apply {
                    arcTo(Rect(left, bottom - 2f * ry, right, bottom), 0f, 180f, false)
                }
                drawPath(arc, line, style = fillStroke)
            } else {
                val r = CornerRadius(3.dp.toPx())
                drawRoundRect(fill, Offset(left, top), Size(w, h), r)
                drawRoundRect(line, Offset(left, top), Size(w, h), r, style = fillStroke)
            }
        }
        MermaidShape.PARALLELOGRAM -> {
            val skew = min(h * 0.35f, w * 0.15f)
            filled(
                polygon(
                    left + skew, right, right - skew, left,
                    ys = floatArrayOf(top, top, bottom, bottom)
                )
            )
        }
        MermaidShape.PARALLELOGRAM_ALT -> {
            val skew = min(h * 0.35f, w * 0.15f)
            filled(
                polygon(
                    left, right - skew, right, left + skew,
                    ys = floatArrayOf(top, top, bottom, bottom)
                )
            )
        }
        MermaidShape.TRAPEZOID -> {
            filled(
                polygon(
                    left + w * 0.2f, right - w * 0.2f, right, left,
                    ys = floatArrayOf(top, top, bottom, bottom)
                )
            )
        }
        MermaidShape.TRAPEZOID_ALT -> {
            filled(
                polygon(
                    left, right, right - w * 0.2f, left + w * 0.2f,
                    ys = floatArrayOf(top, top, bottom, bottom)
                )
            )
        }
    }
}

private fun DrawScope.drawMermaidEdge(
    kind: MermaidEdgeKind,
    points: List<MermaidPoint>,
    lineColor: Color,
    arrowColor: Color
) {
    if (points.isEmpty()) return
    val thick = kind == MermaidEdgeKind.THICK_ARROW || kind == MermaidEdgeKind.THICK_LINE
    val dashed = kind == MermaidEdgeKind.DOTTED_ARROW || kind == MermaidEdgeKind.DOTTED_LINE
    val arrowEnd = kind == MermaidEdgeKind.SOLID_ARROW || kind == MermaidEdgeKind.DOTTED_ARROW ||
        kind == MermaidEdgeKind.THICK_ARROW || kind == MermaidEdgeKind.BIDIRECTIONAL
    val arrowStart = kind == MermaidEdgeKind.BIDIRECTIONAL
    val strokeWidth = if (thick) 2.5.dp.toPx() else 1.4.dp.toPx()
    val effect = if (dashed) PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 3.dp.toPx()), 0f) else null
    val offsets = points.map { Offset(it.x, it.y) }
    if (offsets.size >= 2) {
        val path = Path()
        path.moveTo(offsets[0].x, offsets[0].y)
        for (i in 1 until offsets.size) path.lineTo(offsets[i].x, offsets[i].y)
        drawPath(
            path,
            lineColor,
            style = Stroke(width = strokeWidth, cap = StrokeCap.Round, join = StrokeJoin.Round, pathEffect = effect)
        )
    }
    val length = if (thick) 10.dp.toPx() else 8.5.dp.toPx()
    val halfWidth = if (thick) 5.dp.toPx() else 4.2.dp.toPx()
    if (arrowEnd) drawMermaidArrowHead(offsets, atStart = false, color = arrowColor, length = length, halfWidth = halfWidth)
    if (arrowStart) drawMermaidArrowHead(offsets, atStart = true, color = arrowColor, length = length, halfWidth = halfWidth)
}

private fun DrawScope.drawMermaidArrowHead(
    points: List<Offset>,
    atStart: Boolean,
    color: Color,
    length: Float,
    halfWidth: Float
) {
    if (points.size < 2) return
    val tip = if (atStart) points.first() else points.last()
    val from = if (atStart) points[1] else points[points.size - 2]
    var dx = tip.x - from.x
    var dy = tip.y - from.y
    val d = sqrt(dx * dx + dy * dy)
    if (d <= 0.01f) return
    dx /= d
    dy /= d
    val baseX = tip.x - dx * length
    val baseY = tip.y - dy * length
    val px = -dy
    val py = dx
    val path = Path()
    path.moveTo(tip.x, tip.y)
    path.lineTo(baseX + px * halfWidth, baseY + py * halfWidth)
    path.lineTo(baseX - px * halfWidth, baseY - py * halfWidth)
    path.close()
    drawPath(path, color)
}
