package cn.yuegou.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 公式命令白名单回归测试（纯 JVM，不依赖 Android / JLaTeXMath 运行时）。
 *
 * 覆盖：演示与常见 AMS 命令可用、旧白名单无回归、危险命令被排除、集合成员格式，
 * 以及 TextMarkdown 当前 `\\[a-zA-Z]+` 抽取方式下的闸门行为。
 */
class MathCommandsTest {
    private val texCommand = Regex("""\\[a-zA-Z]+""")

    private fun commandsIn(formula: String): Set<String> =
        texCommand.findAll(formula).map { it.value.drop(1) }.toSet()

    private fun assertAllowed(names: Collection<String>, label: String) {
        val missing = names.filterNot { it in allowedFormulaCommands }
        assertTrue("$label 缺少命令: $missing", missing.isEmpty())
    }

    @Test
    fun requiredCommandsAreAllowed() {
        assertAllowed(
            listOf(
                "vdots", "mid", "tanh", "underset", "arg", "boxed", "top", "tag",
                "implies", "iff", "land", "lor", "underbrace", "overbrace",
            ),
            "必需命令",
        )
    }

    @Test
    fun commonSymbolsAndAmsCommandsAreAllowed() {
        assertAllowed(
            """
            alpha beta gamma delta epsilon varepsilon zeta eta theta vartheta iota kappa lambda mu nu xi omicron
            pi rho varsigma sigma tau upsilon phi varphi chi psi omega
            Alpha Beta Gamma Delta Theta Lambda Xi Pi Sigma Upsilon Phi Psi Omega
            frac sqrt sum prod int iint iiint oint lim min max sup inf det log ln exp sin cos tan cot sec csc
            sinh cosh tanh arccos arcsin arctan arg deg dim ker hom gcd bmod pmod mod
            mathbb mathrm mathbf mathcal mathit mathscr mathsf mathtt mathfrak mathds mathnormal operatorname
            text textbf textit textrm textsf texttt textsc textcircled bold
            begin end left right middle overline underline vec hat widehat tilde widetilde dot ddot dddot
            overbrace underbrace overrightarrow overleftarrow overleftrightarrow overset underset stackrel
            binom dbinom tbinom dfrac tfrac cfrac genfrac substack xrightarrow xleftarrow not boxed
            overparen underparen overbrack underbrack underrightarrow
            supseteq subseteq forall exists times cdot leq geq neq approx equiv infty partial nabla
            to rightarrow Rightarrow leftarrow Leftarrow leftrightarrow Leftrightarrow mapsto
            longrightarrow Longrightarrow longleftarrow Longleftarrow
            ldots cdots ddots dots vdots quad qquad in notin subset supset cup cap emptyset
            land lor mid top models vdash Vdash perp parallel angle triangle square blacksquare lozenge
            limits nolimits displaystyle textstyle scriptstyle scriptscriptstyle
            big Big bigg Bigg bigl bigr Bigl Bigr biggl biggr Biggl Biggr
            bar check breve acute grave mathring hspace vspace hphantom vphantom phantom
            thickspace thinspace medspace negthinspace rule raisebox rotatebox scalebox resizebox reflectbox
            fbox colorbox fcolorbox textcolor bgcolor fgcolor definecolor
            stackrel dotsb dotsc dotsi dotso iddots hbar imath jmath ell wp Re Im aleph beth gimel daleth
            therefore because lnot neg nexists varnothing setminus smallsetminus complement
            """.trim().split(Regex("\\s+")),
            "常用/AMS 命令",
        )
    }

    @Test
    fun legacyWhitelistEntriesArePreserved() {
        // 与改造前 TextMarkdown.allowedCommands 逐项一致（126 项，含 sininfty、lvert、rvert）。
        assertAllowed(
            """
            alpha beta gamma delta epsilon varepsilon zeta eta theta vartheta iota kappa lambda mu nu xi pi rho sigma
            tau upsilon phi varphi chi psi omega Gamma Delta Theta Lambda Xi Pi Sigma Upsilon Phi Psi Omega frac tfrac
            dfrac sqrt sum prod int iint oint lim min max sup inf det log ln exp sin cos tan sininfty infty times cdot
            div pm mp le ge leq geq neq approx equiv propto sim partial nabla to rightarrow leftarrow Rightarrow
            Leftarrow leftrightarrow forall exists in notin subset supset subseteq supseteq cup cap emptyset
            left right langle rangle lvert rvert vert Vert text mathrm mathbf mathit mathcal mathbb operatorname
            vec bar overline underline hat tilde dot ddot begin end cdots ldots dots quad qquad big Big displaystyle
            """.trim().split(Regex("\\s+")),
            "旧白名单",
        )
        assertTrue("sininfty" in allowedFormulaCommands)
        assertTrue("lvert" in allowedFormulaCommands)
        assertTrue("rvert" in allowedFormulaCommands)
    }

    @Test
    fun dangerousCommandsAreExcluded() {
        val forbidden = """
            jlmDynamic jlmExternalFont jlmXML includegraphics
            newcommand renewcommand providecommand newenvironment renewenvironment
            makeatletter makeatother DeclareMathOperator DeclareMathSizes
            def edef gdef xdef let csname expandafter catcode special directlua
            input include write read openin openout closein closeout write18 shellescape immediate jobname endinput
            usepackage documentclass RequirePackage LoadClass ProvidesPackage ProvidesClass NeedsTeXFormat
            AtBeginDocument AtEndDocument InputIfFileExists IfFileExists
            """.trim().split(Regex("\\s+"))
        val leaked = forbidden.filter { it in allowedFormulaCommands }
        assertTrue("危险命令不应在白名单中: $leaked", leaked.isEmpty())
        // jlm 系列只保留不读取外部字体、不执行动态内容的文本辅助命令。
        assertEquals(
            setOf("jlmEuler", "jlmText", "jlmTextbf", "jlmTextit", "jlmTextitbf"),
            allowedFormulaCommands.filter { it.startsWith("jlm") }.toSet(),
        )
        val hostile = "\\newcommand{\\x}{y} \\includegraphics{a.png} \\jlmDynamic{code} \\input{secret}"
        assertTrue("含危险命令的公式不应通过闸门", commandsIn(hostile).none { it in allowedFormulaCommands })
    }

    @Test
    fun everyMemberIsABareAsciiLetterCommandName() {
        val invalid = allowedFormulaCommands.filterNot { Regex("[A-Za-z]+").matches(it) }
        assertTrue("白名单成员必须是纯字母命令名: $invalid", invalid.isEmpty())
        assertTrue(allowedFormulaCommands.none { it.startsWith("\\") || it.any { c -> c.isWhitespace() } })
        assertTrue(allowedFormulaCommands.isNotEmpty())
    }

    @Test
    fun whitelistIsSortedDeduplicatedAndComprehensive() {
        val ordered = allowedFormulaCommands.toList()
        assertEquals("白名单应排序", ordered.sorted(), ordered)
        assertEquals("白名单应去重", ordered.size, ordered.toSet().size)
        assertTrue("白名单规模异常: ${ordered.size}", ordered.size >= 900)
        assertTrue("白名单不应含空串", ordered.none { it.isEmpty() })
    }

    @Test
    fun formulaGateAcceptsRequiredCommandsInRealisticSources() {
        val block = "\\begin{aligned} \\arg\\max_{\\theta} \\tanh\\left(\\underset{x}{\\underbrace{a+b}}\\right) &= \\boxed{\\mid x \\mid} \\\\ \\vdots \\quad \\overbrace{p \\implies q}^{\\text{test}} \\end{aligned} \\tag{1}"
        val used = commandsIn(block)
        val rejected = used.filterNot { it in allowedFormulaCommands }
        assertTrue("块级公式被闸门拒绝: $rejected", rejected.isEmpty())
        assertTrue(
            used.containsAll(
                listOf(
                    "arg", "max", "tanh", "left", "underset", "underbrace", "right",
                    "boxed", "mid", "vdots", "overbrace", "implies", "text", "tag", "begin", "end",
                ),
            ),
        )
        val legacy = "\\frac{a}{b} + \\sininfty + \\lvert x \\rvert + \\dots + \\neq + \\top + \\iff + \\land + \\lor"
        assertTrue(
            "旧公式被闸门拒绝: ${commandsIn(legacy).filterNot { it in allowedFormulaCommands }}",
            commandsIn(legacy).all { it in allowedFormulaCommands },
        )
    }

    @Test
    fun helperMatchesBareAndBackslashedNames() {
        assertTrue(isAllowedFormulaCommand("frac"))
        assertTrue(isAllowedFormulaCommand("\\frac"))
        assertTrue(isAllowedFormulaCommand("tag"))
        assertFalse(isAllowedFormulaCommand("newcommand"))
        assertFalse(isAllowedFormulaCommand("\\newcommand"))
        assertFalse(isAllowedFormulaCommand(""))
        assertFalse(isAllowedFormulaCommand("\\"))
        assertFalse(isAllowedFormulaCommand("notacommand"))
    }
}
