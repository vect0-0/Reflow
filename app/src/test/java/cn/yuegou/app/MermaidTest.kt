package cn.yuegou.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Mermaid 解析/布局的纯 JVM 单测。只断言本文件内的数据类与纯函数，不依赖 Android 类。
 * Compose 绘制部分（TextMeasurer/Canvas）由 :app:compileDebugKotlin 与真机页面验收覆盖。
 */
class MermaidTest {
    private val eps = 0.01f

    private fun demoSource(): String = """
        flowchart TD
            A[Client] --> B[API Gateway]
            B --> C[Request Scheduler]
            C --> D[Inference Engine]
            D --> E[GPU Worker 1]
            D --> F[GPU Worker 2]
            D --> G[KV Cache Manager]
    """.trimIndent()

    private fun demoFlow(): MermaidFlow = requireNotNull(parseMermaid(demoSource())) { "demo flowchart must parse" }

    private fun demoSizes(flow: MermaidFlow): List<MermaidNodeSize> =
        flow.nodes.map { MermaidNodeSize(30f + it.label.length * 7f, 36f) }

    private fun assertOnBoundary(rect: MermaidRect, p: MermaidPoint, context: String) {
        assertTrue(
            "$context: point ($p) is outside rect $rect",
            p.x >= rect.left - eps && p.x <= rect.right + eps && p.y >= rect.top - eps && p.y <= rect.bottom + eps
        )
        val onEdge = abs(p.x - rect.left) <= eps || abs(p.x - rect.right) <= eps ||
            abs(p.y - rect.top) <= eps || abs(p.y - rect.bottom) <= eps
        assertTrue("$context: point ($p) is not on the boundary of $rect", onEdge)
    }

    /** 所有节点、连线端点、标签框都落在画布内（不裁切）。 */
    private fun assertInside(layout: MermaidLayout) {
        for (n in layout.nodes) {
            val r = n.rect
            assertTrue("node ${n.index} left ${r.left}", r.left >= -eps)
            assertTrue("node ${n.index} top ${r.top}", r.top >= -eps)
            assertTrue("node ${n.index} right ${r.right} > ${layout.width}", r.right <= layout.width + eps)
            assertTrue("node ${n.index} bottom ${r.bottom} > ${layout.height}", r.bottom <= layout.height + eps)
        }
        for (route in layout.edges) {
            for (p in route.points) {
                assertTrue("edge ${route.edge} point $p x out of 0..${layout.width}", p.x >= -eps && p.x <= layout.width + eps)
                assertTrue("edge ${route.edge} point $p y out of 0..${layout.height}", p.y >= -eps && p.y <= layout.height + eps)
            }
            val label = route.label
            if (label != null) {
                assertTrue("edge ${route.edge} label left ${label.left}", label.left >= -eps)
                assertTrue("edge ${route.edge} label top ${label.top}", label.top >= -eps)
                assertTrue("edge ${route.edge} label right ${label.right} > ${layout.width}", label.right <= layout.width + eps)
                assertTrue("edge ${route.edge} label bottom ${label.bottom} > ${layout.height}", label.bottom <= layout.height + eps)
            }
        }
    }

    private fun assertValidLayout(flow: MermaidFlow, layout: MermaidLayout) {
        assertEquals(flow.nodes.size, layout.nodes.size)
        assertEquals(flow.edges.size, layout.edges.size)
        assertEquals((0 until flow.nodes.size).toList(), layout.nodes.map { it.index })
        assertEquals((0 until flow.edges.size).toList(), layout.edges.map { it.edge })
        assertTrue("layout width must be positive", layout.width > 0f)
        assertTrue("layout height must be positive", layout.height > 0f)
        for (i in layout.nodes.indices) for (j in i + 1 until layout.nodes.size) {
            assertFalse("nodes $i and $j overlap: ${layout.nodes[i].rect} vs ${layout.nodes[j].rect}",
                layout.nodes[i].rect.overlaps(layout.nodes[j].rect))
        }
        for (route in layout.edges) {
            val edge = flow.edges[route.edge]
            val from = layout.nodes[edge.from].rect
            val to = layout.nodes[edge.to].rect
            assertTrue("edge ${route.edge} must have at least 2 points", route.points.size >= 2)
            assertOnBoundary(from, route.points.first(), "edge ${route.edge} start (from=${edge.from})")
            assertOnBoundary(to, route.points.last(), "edge ${route.edge} end (to=${edge.to})")
        }
        assertInside(layout)
    }

    // -----------------------------------------------------------------------
    // 解析
    // -----------------------------------------------------------------------

    @Test fun demoFlowchartFromMarkdownDemoParsesExactly() {
        val flow = demoFlow()
        assertEquals(MermaidDirection.TD, flow.direction)
        assertEquals(listOf("A", "B", "C", "D", "E", "F", "G"), flow.nodes.map { it.id })
        assertEquals(
            listOf("Client", "API Gateway", "Request Scheduler", "Inference Engine", "GPU Worker 1", "GPU Worker 2", "KV Cache Manager"),
            flow.nodes.map { it.label }
        )
        assertTrue(flow.nodes.all { it.shape == MermaidShape.RECT })
        assertEquals(listOf("A" to "B", "B" to "C", "C" to "D", "D" to "E", "D" to "F", "D" to "G"),
            flow.edges.map { flow.nodes[it.from].id to flow.nodes[it.to].id })
        assertTrue(flow.edges.all { it.kind == MermaidEdgeKind.SOLID_ARROW && it.label == null })
    }

    @Test fun directionsAndGraphKeywordAreSupported() {
        val cases = listOf(
            "flowchart TD" to MermaidDirection.TD,
            "flowchart TB" to MermaidDirection.TD,
            "graph TD" to MermaidDirection.TD,
            "graph TB" to MermaidDirection.TD,
            "flowchart LR" to MermaidDirection.LR,
            "graph LR" to MermaidDirection.LR,
            "flowchart RL" to MermaidDirection.RL,
            "graph RL" to MermaidDirection.RL,
            "flowchart BT" to MermaidDirection.BT,
            "graph BT" to MermaidDirection.BT,
            "FLOWCHART lr" to MermaidDirection.LR
        )
        for ((header, expected) in cases) {
            val flow = parseMermaid("$header\n A --> B")
            assertNotNull("header should parse: $header", flow)
            assertEquals("header: $header", expected, flow!!.direction)
            assertEquals(listOf("A", "B"), flow.nodes.map { it.id })
            assertEquals(1, flow.edges.size)
        }
        assertEquals(MermaidDirection.TD, parseMermaid("flowchart\nA-->B")!!.direction)
        assertEquals(MermaidDirection.TD, parseMermaid("graph\nA-->B")!!.direction)
        assertNull(parseMermaid("flowchart XX\nA-->B"))
        assertNull(parseMermaid("graph sideways\nA-->B"))
        assertNull(parseMermaid("graph TD extra\nA-->B"))
    }

    @Test fun allSupportedNodeShapesAndImplicitNodeParse() {
        val source = """
            flowchart LR
                A[Rect] --> B(Rounded)
                B --> C{Diamond}
                C --> D([Stadium])
                D --> E((Circle))
                E --> F(((Double)))
                F --> G[[Subroutine]]
                G --> H[(Cylinder)]
                H --> I{{Hexagon}}
                I --> J[/Parallelogram/]
                J --> K[\ParallelogramAlt\]
                K --> L[/Trapezoid\]
                L --> M[\TrapezoidAlt/]
                M --> N
        """.trimIndent()
        val flow = requireNotNull(parseMermaid(source))
        assertEquals(listOf("A", "B", "C", "D", "E", "F", "G", "H", "I", "J", "K", "L", "M", "N"), flow.nodes.map { it.id })
        assertEquals(
            listOf(
                MermaidShape.RECT, MermaidShape.ROUNDED, MermaidShape.DIAMOND, MermaidShape.STADIUM,
                MermaidShape.CIRCLE, MermaidShape.DOUBLE_CIRCLE, MermaidShape.SUBROUTINE, MermaidShape.CYLINDER,
                MermaidShape.HEXAGON, MermaidShape.PARALLELOGRAM, MermaidShape.PARALLELOGRAM_ALT,
                MermaidShape.TRAPEZOID, MermaidShape.TRAPEZOID_ALT, MermaidShape.RECT
            ),
            flow.nodes.map { it.shape }
        )
        assertEquals(
            listOf("Rect", "Rounded", "Diamond", "Stadium", "Circle", "Double", "Subroutine", "Cylinder",
                "Hexagon", "Parallelogram", "ParallelogramAlt", "Trapezoid", "TrapezoidAlt", "N"),
            flow.nodes.map { it.label }
        )
        assertEquals(13, flow.edges.size)
        assertTrue(flow.edges.all { it.kind == MermaidEdgeKind.SOLID_ARROW })
    }

    @Test fun bracketsParensAndQuotesInsideLabelsAreHandled() {
        val source = """
            flowchart TD
                X[A (with parens)] --> Y[Outer [inner]]
                Y --> Z["quoted [ ] text"]
                Z --> W{cond (a > b)}
                W --> V((A))
        """.trimIndent()
        val flow = requireNotNull(parseMermaid(source))
        assertEquals(listOf("A (with parens)", "Outer [inner]", "quoted [ ] text", "cond (a > b)", "A"), flow.nodes.map { it.label })
        assertEquals(MermaidShape.DIAMOND, flow.nodes[3].shape)
        assertEquals(MermaidShape.CIRCLE, flow.nodes[4].shape)
    }

    @Test fun edgeKindsAndPipeLabels() {
        val source = """
            flowchart TD
                A --> B
                B --- C
                C -.-> D
                D ==> E
                E -->|yes| F
                F ---|no| G
                G -.->|maybe| H
                H ==>|big| I
                I <--> J
                I -.- J
                J === K
        """.trimIndent()
        val flow = requireNotNull(parseMermaid(source))
        assertEquals(11, flow.edges.size)
        assertEquals(
            listOf(
                MermaidEdgeKind.SOLID_ARROW, MermaidEdgeKind.SOLID_LINE, MermaidEdgeKind.DOTTED_ARROW,
                MermaidEdgeKind.THICK_ARROW, MermaidEdgeKind.SOLID_ARROW, MermaidEdgeKind.SOLID_LINE,
                MermaidEdgeKind.DOTTED_ARROW, MermaidEdgeKind.THICK_ARROW, MermaidEdgeKind.BIDIRECTIONAL,
                MermaidEdgeKind.DOTTED_LINE, MermaidEdgeKind.THICK_LINE
            ),
            flow.edges.map { it.kind }
        )
        assertEquals(listOf(null, null, null, null, "yes", "no", "maybe", "big", null, null, null), flow.edges.map { it.label })
        assertEquals("I" to "J", flow.nodes[flow.edges[8].from].id to flow.nodes[flow.edges[8].to].id)
    }

    @Test fun inlineLabelsChainsGroupsAndSemicolonStatements() {
        val source = """
            flowchart LR
                A -- text --> B
                B -- label --- C
                C -. dot .-> D
                D == thick ==> E
                E --> F --> G
                G --> H & I
                J & K --> L
                M-->N; N-->O
        """.trimIndent()
        val flow = requireNotNull(parseMermaid(source))
        assertEquals((('A'..'O').map { it.toString() }), flow.nodes.map { it.id })
        fun pairs() = flow.edges.map { flow.nodes[it.from].id to flow.nodes[it.to].id }
        assertEquals(
            listOf(
                "A" to "B", "B" to "C", "C" to "D", "D" to "E", "E" to "F", "F" to "G",
                "G" to "H", "G" to "I", "J" to "L", "K" to "L", "M" to "N", "N" to "O"
            ),
            pairs()
        )
        assertEquals(MermaidEdgeKind.SOLID_ARROW, flow.edges[0].kind)
        assertEquals("text", flow.edges[0].label)
        assertEquals(MermaidEdgeKind.SOLID_LINE, flow.edges[1].kind)
        assertEquals("label", flow.edges[1].label)
        assertEquals(MermaidEdgeKind.DOTTED_ARROW, flow.edges[2].kind)
        assertEquals("dot", flow.edges[2].label)
        assertEquals(MermaidEdgeKind.THICK_ARROW, flow.edges[3].kind)
        assertEquals("thick", flow.edges[3].label)
        assertTrue(flow.edges.drop(4).all { it.label == null && it.kind == MermaidEdgeKind.SOLID_ARROW })
    }

    @Test fun commentsBlankLinesAndTrailingCommentsAreIgnored() {
        val source = "\uFEFF%% leading comment\r\n\r\nflowchart TD\r\n    %% inside\r\n    A[One] --> B[Two] %% trailing\r\n    %% another\r\n    B --> C\r\n"
        val flow = requireNotNull(parseMermaid(source))
        assertEquals(listOf("A", "B", "C"), flow.nodes.map { it.id })
        assertEquals(listOf("One", "Two", "C"), flow.nodes.map { it.label })
        assertEquals(2, flow.edges.size)
        // `%%` 在标签内部不是注释。
        val inside = parseMermaid("flowchart TD\n A[100%% done] --> B")!!
        assertEquals("100%% done", inside.nodes[0].label)
        // `%%{init:...}%%` 指令按注释忽略。
        val directive = parseMermaid("%%{init: {'theme': 'dark'}}%%\nflowchart TD\nA-->B")!!
        assertEquals(2, directive.nodes.size)
    }

    @Test fun quotedLabelsEntitiesAndLineBreaksDecode() {
        val source = """
            flowchart TD
                A["He said #quot;hi#quot;"] --> B["a [b] c"]
                B --> C[line1<br/>line2]
                C --> D[AT&amp;T #35;1]
                D --> E["&#x27;x&#x27;"]
        """.trimIndent()
        val flow = requireNotNull(parseMermaid(source))
        assertEquals(
            listOf("He said \"hi\"", "a [b] c", "line1\nline2", "AT&T #1", "'x'"),
            flow.nodes.map { it.label }
        )
    }

    @Test fun explicitNodeDeclarationsUpdateLabelAndShape() {
        val flow = requireNotNull(parseMermaid("""
            flowchart TD
                A --> B[Later]
                B --> C
                A(Updated) --> D
        """.trimIndent()))
        assertEquals(listOf("A", "B", "C", "D"), flow.nodes.map { it.id })
        assertEquals("Updated", flow.nodes[0].label)
        assertEquals(MermaidShape.ROUNDED, flow.nodes[0].shape)
        assertEquals("Later", flow.nodes[1].label)
        assertEquals("C", flow.nodes[2].label)
        assertEquals("D", flow.nodes[3].label)
        assertEquals(MermaidShape.RECT, flow.nodes[2].shape)
        assertEquals(3, flow.edges.size)
        // 同一行多条边；空语句/重复分号被忽略。
        val multi = requireNotNull(parseMermaid("flowchart LR\n A-->B; ; B-->C;"))
        assertEquals(3, multi.nodes.size)
        assertEquals(2, multi.edges.size)
    }

    @Test fun nodeOnlyFlowchartAndSingleNodeSelfLoopParse() {
        val nodesOnly = requireNotNull(parseMermaid("flowchart LR\n A[One]\n B(Two)\n C[Three] & D"))
        assertEquals(4, nodesOnly.nodes.size)
        assertEquals(0, nodesOnly.edges.size)
        val self = requireNotNull(parseMermaid("flowchart TD\n A --> A"))
        assertEquals(1, self.nodes.size)
        assertEquals(1, self.edges.size)
        assertEquals(self.edges[0].from, self.edges[0].to)
        assertNull(parseMermaid("flowchart TD"))
        assertNull(parseMermaid("%% only a comment"))
    }

    @Test fun cyclesAndSelfLoopsParseWithoutHanging() {
        val flow = requireNotNull(parseMermaid("""
            flowchart TD
                A --> B
                B --> C
                C --> A
                C --> C
                A --> A
        """.trimIndent()))
        assertEquals(3, flow.nodes.size)
        assertEquals(5, flow.edges.size)
        val pairs = flow.edges.map { it.from to it.to }
        assertEquals(listOf(0 to 1, 1 to 2, 2 to 0, 2 to 2, 0 to 0), pairs)
        // 解析是确定性的。
        assertEquals(flow, parseMermaid("""
            flowchart TD
                A --> B
                B --> C
                C --> A
                C --> C
                A --> A
        """.trimIndent()))
    }

    @Test fun unsupportedOrMalformedSyntaxReturnsNullInsteadOfThrowing() {
        val invalid = listOf(
            "",
            "   \n\t\n",
            "not mermaid",
            "A --> B",
            "flowchart TD\n%% only a comment",
            "flowchart TD\nA[unclosed",
            "flowchart TD\nA[unclosed --> B",
            "flowchart TD\nA -->",
            "flowchart TD\n--> B",
            "flowchart TD\nA -- B",
            "flowchart TD\nA ==>",
            "flowchart TD\nA -.->",
            "flowchart TD\nA -->|x B",
            "flowchart TD\nA -->|x|",
            "flowchart TD\nA -->|x| B |",
            "flowchart TD\nA[[x] --> B",
            "flowchart TD\nA((x) --> B",
            "flowchart TD\nA[one]\nB[two",
            "flowchart TD\nA[\"unterminated] --> B",
            "flowchart TD\nsubgraph S\nA-->B\nend",
            "flowchart TD\nA --> B\nend",
            "flowchart TD\nclick A callback",
            "flowchart TD\nA --> B\n style A fill:#f00",
            "flowchart TD\nA --> B\n classDef c fill:#f00",
            "flowchart TD\nA[one] ::: c",
            "flowchart TD\nA@{ shape: rect }",
            "flowchart TD\nA --x B",
            "flowchart TD\nA o--o B",
            "flowchart TD\nA ~~~ B",
            "flowchart TD\nA -->> B",
            "flowchart TD\nA & --> B",
            "flowchart TD\nA --> & B",
            "flowchart TD\nA --> B -->",
            "flowchart TD\nA --> B }",
            "flowchart XX\nA --> B",
            "sequenceDiagram\nA->>B: hi",
            "pie\n \"x\": 1"
        )
        for (src in invalid) {
            assertNull("expected null for: ${src.replace("\n", "\\n")}", parseMermaid(src))
        }
        // 不抛异常（上面每个 assertNull 调用本身已覆盖）。
    }

    @Test fun resourceLimitsTurnOversizedGraphsIntoNull() {
        val manyNodes = "flowchart TD\n" + (0 until 101).joinToString("\n") { "N$it[Node $it]" }
        assertNull(parseMermaid(manyNodes))
        val manyEdges = "flowchart TD\n" + (0 until 301).joinToString("\n") { "A --> B" }
        assertNull(parseMermaid(manyEdges))
        val product = "flowchart TD\n" +
            (0 until 79).joinToString("\n") { "N$it --> N${it + 1}" } + "\nN79 --> N0"
        assertNull(parseMermaid(product))
        assertNull(parseMermaid("flowchart TD\nA[" + "x".repeat(301) + "]"))
        assertNull(parseMermaid("flowchart TD\nA --> B\n%%" + "x".repeat(33_000)))
    }

    // -----------------------------------------------------------------------
    // 布局
    // -----------------------------------------------------------------------

    @Test fun demoLayoutIsLayeredCenteredAndEveryEdgeHugsNodeBoundaries() {
        val flow = demoFlow()
        val sizes = demoSizes(flow)
        val layout = layoutMermaid(flow, sizes)

        assertValidLayout(flow, layout)
        assertEquals(listOf(0, 1, 2, 3, 4, 4, 4), layout.nodes.map { it.layer })

        // 节点尺寸：单层节点保持实测外框；最宽一层 418 + 两侧 margin，总高 = 5*36 + 4*46 + 8。
        assertEquals(426f, layout.width, 0.05f)
        assertEquals(372f, layout.height, 0.05f)

        // TD：层自上而下；A→B→C→D→{E,F,G} 每个箭头都从源节点下边缘出发、指向目标节点上边缘。
        val a = layout.nodes[0].rect
        val b = layout.nodes[1].rect
        val c = layout.nodes[2].rect
        val d = layout.nodes[3].rect
        assertEquals(listOf(4f, 40f), listOf(a.top, a.bottom))
        assertEquals(listOf(86f, 122f), listOf(b.top, b.bottom))
        assertEquals(listOf(168f, 204f), listOf(c.top, c.bottom))
        assertEquals(listOf(250f, 286f), listOf(d.top, d.bottom))
        // 所有主干节点的中心线都在图中央 x=213。
        assertEquals(213f, a.centerX, 0.05f)
        assertEquals(213f, b.centerX, 0.05f)
        assertEquals(213f, c.centerX, 0.05f)
        assertEquals(213f, d.centerX, 0.05f)
        // E/F/G 同层：同一顶边、从左到右排开且互不重叠。
        val e = layout.nodes[4].rect
        val f = layout.nodes[5].rect
        val g = layout.nodes[6].rect
        assertEquals(4f, e.left, 0.05f)
        assertEquals(142f, f.left, 0.05f)
        assertEquals(280f, g.left, 0.05f)
        assertEquals(e.top, f.top, 0.01f)
        assertEquals(f.top, g.top, 0.01f)
        assertTrue(e.right <= f.left + eps)
        assertTrue(f.right <= g.left + eps)
        assertEquals(213f, (e.left + g.right) / 2f, 0.05f)

        // 每条边都是两点的直线；首尾落在正确的边界上。
        fun flat(edge: Int) = layout.edges[edge].points.flatMap { listOf(it.x, it.y) }
        assertEquals(listOf(213f, 40f, 213f, 86f), flat(0))
        assertEquals(listOf(213f, 122f, 213f, 168f), flat(1))
        assertEquals(listOf(213f, 204f, 213f, 250f), flat(2))

        // D 的三条出边在 D 下边缘铺开为三个不同起点（170.4 / 213 / 255.6），箭头分别瞄准 E/F/G 中心。
        val starts = listOf(3, 4, 5).map { layout.edges[it].points.first() }
        assertEquals(3, starts.map { it.x }.toSet().size)
        assertEquals(170.4f, starts[0].x, 0.05f)
        assertEquals(213f, starts[1].x, 0.05f)
        assertEquals(255.6f, starts[2].x, 0.05f)
        for (p in starts) assertEquals(286f, p.y, 0.01f)
        assertEquals(61f, layout.edges[3].points.last().x, 0.05f)
        assertEquals(199f, layout.edges[4].points.last().x, 0.05f)
        assertEquals(351f, layout.edges[5].points.last().x, 0.05f)
        for (i in 3..5) assertEquals(332f, layout.edges[i].points.last().y, 0.01f)
        assertTrue(layout.edges.all { it.label == null && it.points.size == 2 })
    }

    @Test fun everyDirectionMapsLayersAndEndpointSidesCorrectly() {
        val sizes = listOf(
            MermaidNodeSize(60f, 36f), MermaidNodeSize(80f, 36f),
            MermaidNodeSize(100f, 50f), MermaidNodeSize(70f, 38f)
        )
        for (dir in listOf("TD", "BT", "LR", "RL")) {
            val flow = requireNotNull(parseMermaid("flowchart $dir\n A --> B\n A --> C\n B --> D"))
            val layout = layoutMermaid(flow, sizes)
            assertValidLayout(flow, layout)
            assertEquals("$dir layers", listOf(0, 1, 1, 2), layout.nodes.map { it.layer })
            val a = layout.nodes[0].rect
            val b = layout.nodes[1].rect
            val c = layout.nodes[2].rect
            val d = layout.nodes[3].rect
            val edges = layout.edges
            when (dir) {
                "TD" -> {
                    assertTrue(a.bottom < b.top && a.bottom < c.top)
                    assertTrue(b.bottom < d.top && c.bottom < d.top)
                    assertEquals(b.top, c.top, eps)
                    // 同层节点统一到该层最大高度（C 高 50），B 也被拉伸到 50，底边对齐。
                    assertEquals(50f, b.height, eps)
                    assertEquals(c.bottom, b.bottom, eps)
                    for (i in edges.indices) {
                        val from = layout.nodes[flow.edges[i].from].rect
                        val to = layout.nodes[flow.edges[i].to].rect
                        assertEquals("$dir edge $i start y", from.bottom, edges[i].points.first().y, eps)
                        assertEquals("$dir edge $i end y", to.top, edges[i].points.last().y, eps)
                    }
                }
                "BT" -> {
                    assertTrue(a.top > b.bottom && a.top > c.bottom)
                    assertTrue(b.top > d.bottom && c.top > d.bottom)
                    assertEquals(b.top, c.top, eps)
                    for (i in edges.indices) {
                        val from = layout.nodes[flow.edges[i].from].rect
                        val to = layout.nodes[flow.edges[i].to].rect
                        assertEquals("$dir edge $i start y", from.top, edges[i].points.first().y, eps)
                        assertEquals("$dir edge $i end y", to.bottom, edges[i].points.last().y, eps)
                    }
                }
                "LR" -> {
                    assertTrue(a.right < b.left && a.right < c.left)
                    assertTrue(b.right < d.left && c.right < d.left)
                    assertEquals(b.left, c.left, eps)
                    // 同层节点统一到该层最大宽度（C 宽 100），B 拉伸到 100，左右对齐。
                    assertEquals(100f, b.width, eps)
                    assertEquals(c.right, b.right, eps)
                    assertTrue(b.bottom < c.top) // 同层沿交叉轴（竖直）排开
                    for (i in edges.indices) {
                        val from = layout.nodes[flow.edges[i].from].rect
                        val to = layout.nodes[flow.edges[i].to].rect
                        assertEquals("$dir edge $i start x", from.right, edges[i].points.first().x, eps)
                        assertEquals("$dir edge $i end x", to.left, edges[i].points.last().x, eps)
                    }
                }
                "RL" -> {
                    assertTrue(a.left > b.right && a.left > c.right)
                    assertTrue(b.left > d.right && c.left > d.right)
                    assertEquals(b.right, c.right, eps)
                    assertEquals(100f, b.width, eps)
                    assertTrue(b.bottom < c.top)
                    for (i in edges.indices) {
                        val from = layout.nodes[flow.edges[i].from].rect
                        val to = layout.nodes[flow.edges[i].to].rect
                        assertEquals("$dir edge $i start x", from.left, edges[i].points.first().x, eps)
                        assertEquals("$dir edge $i end x", to.right, edges[i].points.last().x, eps)
                    }
                }
            }
            // 每个节点外框不小于实测尺寸（只可能沿主轴被同层对齐拉大）。
            for (i in sizes.indices) {
                assertTrue("$dir node $i width", layout.nodes[i].rect.width >= sizes[i].width - eps)
                assertTrue("$dir node $i height", layout.nodes[i].rect.height >= sizes[i].height - eps)
            }
            // 同一份输入布局稳定可复现。
            assertEquals(layout, layoutMermaid(flow, sizes))
        }
    }

    @Test fun twoNodeCycleRoutesSideBySideInsteadOfOverlapping() {
        val flow = requireNotNull(parseMermaid("flowchart TD\n A --> B\n B --> A"))
        val layout = layoutMermaid(flow, listOf(MermaidNodeSize(80f, 36f), MermaidNodeSize(80f, 36f)))
        assertValidLayout(flow, layout)
        val a = layout.nodes[0].rect
        val b = layout.nodes[1].rect
        val forward = layout.edges[0].points
        val backward = layout.edges[1].points
        assertEquals(2, forward.size)
        assertEquals(2, backward.size)
        assertEquals(a.bottom, forward.first().y, eps)
        assertEquals(b.top, forward.last().y, eps)
        assertEquals(b.top, backward.first().y, eps)
        assertEquals(a.bottom, backward.last().y, eps)
        // 锚点铺开：两条方向相反的边在 x 上分开，不重合为一条线。
        assertTrue(abs(forward.first().x - backward.first().x) > 20f)
        assertTrue(abs(forward.last().x - backward.last().x) > 20f)
    }

    @Test fun backEdgeAndSkipEdgeRouteThroughDummyNodesThatAvoidOtherNodes() {
        // A→B→C 加 A→C 跨层边：跨层边经第 1 层的虚拟点绕开 B。
        val skip = requireNotNull(parseMermaid("flowchart TD\n A --> B\n B --> C\n A --> C"))
        val skipLayout = layoutMermaid(skip, List(3) { MermaidNodeSize(80f, 36f) })
        assertValidLayout(skip, skipLayout)
        val skipRoute = skipLayout.edges[2]
        assertEquals(3, skipRoute.points.size)
        val b = skipLayout.nodes[1].rect
        assertEquals(b.centerY, skipRoute.points[1].y, eps)
        assertFalse(b.contains(skipRoute.points[1].x, skipRoute.points[1].y))
        assertEquals(skipLayout.nodes[0].rect.bottom, skipRoute.points.first().y, eps)
        assertEquals(skipLayout.nodes[2].rect.top, skipRoute.points.last().y, eps)

        // A→B→C→A 回边：从 C 顶部出发，经第 1 层虚拟点，箭头从下方指向 A 的底边。
        val cycle = requireNotNull(parseMermaid("flowchart TD\n A --> B\n B --> C\n C --> A\n C --> C\n A --> A"))
        val layout = layoutMermaid(cycle, List(3) { MermaidNodeSize(80f, 36f) })
        assertValidLayout(cycle, layout)
        assertEquals(listOf(0, 1, 2), layout.nodes.map { it.layer })
        val ra = layout.nodes[0].rect
        val rb = layout.nodes[1].rect
        val rc = layout.nodes[2].rect
        val back = layout.edges[2]
        assertEquals(3, back.points.size)
        assertEquals(rc.top, back.points.first().y, eps)
        assertEquals(ra.bottom, back.points.last().y, eps)
        assertEquals(rb.centerY, back.points[1].y, eps)
        assertFalse(rb.contains(back.points[1].x, back.points[1].y))
        // 最后一个点是 A 的底边：箭头由下向上指回 A。
        assertTrue(back.points.last().y < back.points[back.points.size - 2].y)
        assertTrue(back.points.last().y >= ra.bottom - eps)

        // 自环：4 点小回环，首尾都在节点边界上，且整幅图不被裁切。
        val loopC = layout.edges[3]
        val loopA = layout.edges[4]
        assertEquals(4, loopC.points.size)
        assertEquals(4, loopA.points.size)
        for (loop in listOf(loopC, loopA)) {
            val node = layout.nodes[cycle.edges[loop.edge].from].rect
            assertEquals("self loop starts on right side", node.right, loop.points.first().x, eps)
            assertEquals("self loop ends on right side", node.right, loop.points.last().x, eps)
            assertTrue(loop.points[1].x > node.right)
            assertTrue(loop.points[2].x > node.right)
            // 末尾一段由外向内，箭头指向节点。
            assertTrue(loop.points.last().x < loop.points[loop.points.size - 2].x)
        }
        assertTrue(layout.width >= loopC.points[2].x + 4f - eps)
    }

    @Test fun edgeLabelsSitBetweenLayersAndStayInsideCanvas() {
        val flow = requireNotNull(parseMermaid("flowchart TD\n A -->|yes| B\n B -->|no| C"))
        val sizes = List(3) { MermaidNodeSize(60f, 36f) }
        val labelSizes = mapOf(0 to MermaidTextSize(24f, 15f), 1 to MermaidTextSize(18f, 15f))
        val layout = layoutMermaid(flow, sizes, labelSizes)
        assertValidLayout(flow, layout)
        val a = layout.nodes[0].rect
        val b = layout.nodes[1].rect
        val c = layout.nodes[2].rect
        val l0 = requireNotNull(layout.edges[0].label)
        val l1 = requireNotNull(layout.edges[1].label)
        assertEquals(24f + 8f, l0.width, eps)
        assertEquals(15f + 8f, l0.height, eps)
        assertEquals((a.bottom + b.top) / 2f, l0.centerY, eps)
        assertEquals(a.centerX, l0.centerX, eps)
        assertTrue(l0.top > a.bottom && l0.bottom < b.top)
        assertEquals((b.bottom + c.top) / 2f, l1.centerY, eps)
        assertEquals(18f + 8f, l1.width, eps)
        for (label in listOf(l0, l1)) {
            for (n in layout.nodes) assertFalse("label overlaps node ${n.index}", n.rect.overlaps(label.bounds()))
        }
        // 不提供标签尺寸时就没有标签框。
        val plain = layoutMermaid(flow, sizes)
        assertTrue(plain.edges.all { it.label == null })
    }

    @Test fun oversizedEdgeLabelExpandsAndShiftsCanvasInsteadOfClipping() {
        val flow = requireNotNull(parseMermaid("flowchart TD\n A -->|supercalifragilisticexpialidocious| B"))
        val layout = layoutMermaid(flow, listOf(MermaidNodeSize(40f, 30f), MermaidNodeSize(40f, 30f)),
            mapOf(0 to MermaidTextSize(300f, 15f)))
        assertValidLayout(flow, layout)
        val label = requireNotNull(layout.edges[0].label)
        assertEquals(308f, label.width, eps)
        assertEquals(23f, label.height, eps)
        assertTrue("label must be fully visible", label.left >= -eps && label.right <= layout.width + eps)
        assertTrue("canvas must grow for the label", layout.width >= 308f + 8f)
        // 节点也被一起平移，仍与标签保持几何关系。
        assertEquals((layout.nodes[0].rect.centerX + layout.nodes[1].rect.centerX) / 2f, label.centerX, 0.05f)
    }

    @Test fun parallelEdgesGetDistinctAnchorPoints() {
        val flow = requireNotNull(parseMermaid("flowchart LR\n A --> B\n A --> B"))
        val layout = layoutMermaid(flow, listOf(MermaidNodeSize(80f, 36f), MermaidNodeSize(80f, 36f)))
        assertValidLayout(flow, layout)
        val a = layout.nodes[0].rect
        val b = layout.nodes[1].rect
        val r0 = layout.edges[0].points
        val r1 = layout.edges[1].points
        assertEquals(2, r0.size)
        assertEquals(2, r1.size)
        assertEquals(a.right, r0.first().x, eps)
        assertEquals(b.left, r0.last().x, eps)
        assertEquals(a.right, r1.first().x, eps)
        assertEquals(b.left, r1.last().x, eps)
        assertTrue("parallel edges must not overlap", abs(r0.first().y - r1.first().y) > 10f)
        assertTrue(abs(r0.last().y - r1.last().y) > 10f)
    }

    @Test fun denseGraphLayoutKeepsInvariantsAndNeverLoops() {
        val shapes = listOf("[$]", "($)", "{$}", "([$])", "(($))", "[[$]]", "[($)]", "{{$}}")
        val source = buildString {
            append("flowchart TD\n")
            for (i in 0 until 24) {
                val shape = shapes[i % shapes.size]
                append("N$i").append(shape.replace("$", "Node $i")).append("\n")
            }
            // 链、跨层边、回边、自环、并行边混合。
            for (i in 0 until 23) append("N$i --> N${i + 1}\n")
            for (i in 0 until 20 step 4) append("N$i --> N${i + 4}\n")
            append("N12 --> N2\n")
            append("N5 --> N5\n")
            append("N3 --> N7 & N8\n")
            append("N0 --> N1\n")
        }
        val flow = requireNotNull(parseMermaid(source))
        assertEquals(24, flow.nodes.size)
        val texts = flow.nodes.map { it.label }
        val sizes = flow.nodes.mapIndexed { i, node ->
            nodeBoxForShape(node.shape, 20f + texts[i].length * 6f, 19f + (i % 3) * 14f, 12f, 8f)
        }
        val layout = layoutMermaid(flow, sizes, flow.edges.indices.associateWith { i ->
            MermaidTextSize(20f + (i % 5) * 12f, 15f + (i % 2) * 12f)
        })
        assertValidLayout(flow, layout)
        assertTrue("dense graph should be tall", layout.height > 400f)
        // 同一个图重复布局结果一致（没有随机/哈希遍历顺序影响）。
        val again = layoutMermaid(flow, sizes, flow.edges.indices.associateWith { i ->
            MermaidTextSize(20f + (i % 5) * 12f, 15f + (i % 2) * 12f)
        })
        assertEquals(layout, again)
    }

    @Test fun disconnectedNodesShareALayerWithoutOverlap() {
        val flow = requireNotNull(parseMermaid("flowchart TD\n A[One]\n B[Two]\n C[Three]"))
        val sizes = listOf(MermaidNodeSize(70f, 36f), MermaidNodeSize(90f, 36f), MermaidNodeSize(60f, 36f))
        val layout = layoutMermaid(flow, sizes)
        assertValidLayout(flow, layout)
        assertEquals(listOf(0, 0, 0), layout.nodes.map { it.layer })
        assertEquals(listOf(4f, 98f, 212f), layout.nodes.map { it.rect.left })
        assertEquals(272f + 4f, layout.width, 0.05f)
        assertEquals(36f + 8f, layout.height, 0.05f)
        assertTrue(layout.edges.isEmpty())
    }

    @Test fun singleNodeLayoutIsTight() {
        val flow = requireNotNull(parseMermaid("flowchart LR\n Solo[Only]"))
        val layout = layoutMermaid(flow, listOf(MermaidNodeSize(90f, 40f)))
        assertEquals(90f + 8f, layout.width, eps)
        assertEquals(40f + 8f, layout.height, eps)
        assertEquals(MermaidRect(4f, 4f, 94f, 44f), layout.nodes[0].rect)
        assertTrue(layout.edges.isEmpty())
        val empty = layoutMermaid(MermaidFlow(MermaidDirection.TD, emptyList(), emptyList()), emptyList())
        assertEquals(0f, empty.width, eps)
        assertEquals(0f, empty.height, eps)
    }

    @Test fun varyingSizesAndShapesAllStayValid() {
        val flow = requireNotNull(parseMermaid("flowchart TD\n" +
            " N0[Rect] --> N1(Rounded)\n" +
            " N1 --> N2{Diamond}\n" +
            " N2 --> N3([Stadium])\n" +
            " N3 --> N4((Circle))\n" +
            " N4 --> N5(((Double)))\n" +
            " N5 --> N6[[Sub]]\n" +
            " N6 --> N7[(Cyl)]\n" +
            " N7 --> N8{{Hex}}\n" +
            " N8 --> N9[/Para/]\n" +
            " N9 --> N10[\\ParaAlt\\]\n" +
            " N10 --> N11[/Trap\\]\n" +
            " N11 --> N12[\\TrapAlt/]"))
        assertEquals(13, flow.nodes.size)
        val sizes = flow.nodes.mapIndexed { i, node ->
            nodeBoxForShape(node.shape, 48f + (i % 4) * 14f, 19f + (i % 2) * 19f, 12f, 8f)
        }
        val layout = layoutMermaid(flow, sizes)
        assertValidLayout(flow, layout)
        for (i in 0 until 12) {
            assertEquals("chain node $i bottom", layout.nodes[i].rect.bottom, layout.edges[i].points.first().y, eps)
            assertEquals("chain node ${i + 1} top", layout.nodes[i + 1].rect.top, layout.edges[i].points.last().y, eps)
        }
        // 单链每层只有一个节点，不会被同层对齐改变尺寸。
        for (i in sizes.indices) {
            assertEquals(sizes[i].width, layout.nodes[i].rect.width, eps)
            assertEquals(sizes[i].height, layout.nodes[i].rect.height, eps)
        }
    }

    @Test fun nodeBoxForShapeLeavesEnoughRoomForTheText() {
        val padH = 12f
        val padV = 8f
        val tw = 100f
        val th = 19f
        val rect = nodeBoxForShape(MermaidShape.RECT, tw, th, padH, padV)
        assertEquals(124f, rect.width, eps)
        assertEquals(35f, rect.height, eps)
        val diamond = nodeBoxForShape(MermaidShape.DIAMOND, tw, th, padH, padV)
        assertEquals(tw * 1.9f + 24f, diamond.width, eps)
        assertEquals(th * 2.3f + 16f, diamond.height, eps)
        // 文本矩形居中放在菱形内部：tw/w + th/h <= 1。
        assertTrue(tw / diamond.width + th / diamond.height <= 1f)
        for (shape in listOf(MermaidShape.CIRCLE, MermaidShape.DOUBLE_CIRCLE)) {
            val circle = nodeBoxForShape(shape, tw, th, padH, padV)
            assertEquals(circle.width, circle.height, eps)
            // 文本四角都在圆内。
            assertTrue(hypot(tw / 2f, th / 2f) <= circle.width / 2f)
        }
        val hex = nodeBoxForShape(MermaidShape.HEXAGON, tw, th, padH, padV)
        assertEquals(tw + 2f * 28f, hex.width, eps)
        assertEquals(35f, hex.height, eps)
        val trapezoid = nodeBoxForShape(MermaidShape.TRAPEZOID, tw, th, padH, padV)
        assertEquals(tw + 2f * 35f, trapezoid.width, eps)
        assertEquals(trapezoid, nodeBoxForShape(MermaidShape.TRAPEZOID_ALT, tw, th, padH, padV))
        val para = nodeBoxForShape(MermaidShape.PARALLELOGRAM, tw, th, padH, padV)
        assertEquals(tw + 24f + 18f, para.width, eps)
        assertEquals(para, nodeBoxForShape(MermaidShape.PARALLELOGRAM_ALT, tw, th, padH, padV))
        val cylinder = nodeBoxForShape(MermaidShape.CYLINDER, tw, th, padH, padV)
        assertEquals(35f + 2f * 5.6f, cylinder.height, eps)
        assertEquals(124f, cylinder.width, eps)
        assertEquals(0f, nodeBoxForShape(MermaidShape.DIAMOND, 0f, 0f, 0f, 0f).width, eps)
        assertTrue(nodeBoxForShape(MermaidShape.RECT, Float.NaN, -5f, padH, padV).width >= 0f)
    }

    @Test fun polylineMidpointFollowsArcLength() {
        assertEquals(MermaidPoint(5f, 0f), mermaidPolylineMidpoint(listOf(MermaidPoint(0f, 0f), MermaidPoint(10f, 0f))))
        val bent = mermaidPolylineMidpoint(listOf(MermaidPoint(0f, 0f), MermaidPoint(10f, 0f), MermaidPoint(10f, 10f)))
        assertEquals(10f, bent.x, eps)
        assertEquals(0f, bent.y, eps)
        assertEquals(MermaidPoint(3f, 3f), mermaidPolylineMidpoint(listOf(MermaidPoint(3f, 3f))))
        assertEquals(MermaidPoint(0f, 0f), mermaidPolylineMidpoint(emptyList()))
    }

    @Test fun layoutRejectsMismatchedMeasurements() {
        val flow = demoFlow()
        assertThrows(IllegalArgumentException::class.java) { layoutMermaid(flow, emptyList()) }
        assertThrows(IllegalArgumentException::class.java) {
            layoutMermaid(flow, demoSizes(flow), mapOf(99 to MermaidTextSize(10f, 10f)))
        }
    }
}
