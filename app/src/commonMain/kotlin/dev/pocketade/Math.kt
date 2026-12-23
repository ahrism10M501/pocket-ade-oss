package dev.pocketade

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.BaselineShift
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp

/*
 * A small TeX subset renderer, so chat math needs no WebView or font bundle.
 * Inline math becomes styled text (scripts as baseline shifts); display math lays out
 * fractions, roots, limits, stretchy delimiters and matrices with Compose.
 */

sealed interface MathNode
data class MRow(val items: List<MathNode>) : MathNode
enum class SymStyle { Normal, Italic, Upright, Bold, Op, Large, Unknown }
data class MSym(val text: String, val style: SymStyle = SymStyle.Normal) : MathNode
data class MScripts(val base: MathNode, val sup: MathNode?, val sub: MathNode?) : MathNode
data class MFrac(val num: MathNode, val den: MathNode, val bar: Boolean = true) : MathNode
data class MSqrt(val body: MathNode, val index: MathNode?) : MathNode
data class MLimits(val base: MathNode, val under: MathNode?, val over: MathNode?) : MathNode
data class MAccent(val body: MathNode, val mark: String, val under: Boolean = false) : MathNode
data class MFenced(val left: String, val body: MathNode, val right: String) : MathNode
data class MTable(val rows: List<List<MathNode>>, val align: String) : MathNode
data class MSpace(val em: Float) : MathNode

private val GREEK = mapOf(
    "alpha" to "α", "beta" to "β", "gamma" to "γ", "delta" to "δ", "epsilon" to "ϵ", "varepsilon" to "ε", "zeta" to "ζ", "eta" to "η",
    "theta" to "θ", "vartheta" to "ϑ", "iota" to "ι", "kappa" to "κ", "lambda" to "λ", "mu" to "μ", "nu" to "ν", "xi" to "ξ", "pi" to "π",
    "varpi" to "ϖ", "rho" to "ρ", "varrho" to "ϱ", "sigma" to "σ", "varsigma" to "ς", "tau" to "τ", "upsilon" to "υ", "phi" to "ϕ",
    "varphi" to "φ", "chi" to "χ", "psi" to "ψ", "omega" to "ω", "ell" to "ℓ", "hbar" to "ℏ", "imath" to "ı", "jmath" to "ȷ",
)
private val UPRIGHT = mapOf(
    "Gamma" to "Γ", "Delta" to "Δ", "Theta" to "Θ", "Lambda" to "Λ", "Xi" to "Ξ", "Pi" to "Π", "Sigma" to "Σ", "Upsilon" to "Υ",
    "Phi" to "Φ", "Psi" to "Ψ", "Omega" to "Ω", "infty" to "∞", "partial" to "∂", "nabla" to "∇", "forall" to "∀", "exists" to "∃",
    "nexists" to "∄", "emptyset" to "∅", "varnothing" to "∅", "aleph" to "ℵ", "Re" to "ℜ", "Im" to "ℑ", "wp" to "℘", "angle" to "∠",
    "triangle" to "△", "prime" to "′", "ldots" to "…", "dots" to "…", "cdots" to "⋯", "vdots" to "⋮", "ddots" to "⋱", "dotsc" to "…",
    "dotsb" to "⋯", "neg" to "¬", "lnot" to "¬", "top" to "⊤", "bot" to "⊥", "langle" to "⟨", "rangle" to "⟩", "lceil" to "⌈",
    "rceil" to "⌉", "lfloor" to "⌊", "rfloor" to "⌋", "lvert" to "|", "rvert" to "|", "vert" to "|", "lVert" to "‖", "rVert" to "‖",
    "Vert" to "‖", "|" to "‖", "{" to "{", "}" to "}", "%" to "%", "$" to "$", "#" to "#", "&" to "&", "_" to "_", "backslash" to "\\",
    "checkmark" to "✓", "dagger" to "†", "ddagger" to "‡", "S" to "§", "P" to "¶", "clubsuit" to "♣", "heartsuit" to "♡", "star" to "⋆",
    "surd" to "√", "degree" to "°", "lbrace" to "{", "rbrace" to "}", "lbrack" to "[", "rbrack" to "]",
)
private val OPS = mapOf(
    "times" to "×", "cdot" to "⋅", "div" to "÷", "pm" to "±", "mp" to "∓", "ast" to "∗", "circ" to "∘", "bullet" to "∙", "oplus" to "⊕",
    "ominus" to "⊖", "otimes" to "⊗", "odot" to "⊙", "cup" to "∪", "cap" to "∩", "setminus" to "∖", "wedge" to "∧", "land" to "∧",
    "vee" to "∨", "lor" to "∨", "le" to "≤", "leq" to "≤", "ge" to "≥", "geq" to "≥", "ne" to "≠", "neq" to "≠", "leqslant" to "⩽",
    "geqslant" to "⩾", "ll" to "≪", "gg" to "≫", "approx" to "≈", "equiv" to "≡", "sim" to "∼", "simeq" to "≃", "cong" to "≅",
    "propto" to "∝", "in" to "∈", "notin" to "∉", "ni" to "∋", "subset" to "⊂", "subseteq" to "⊆", "supset" to "⊃", "supseteq" to "⊇",
    "subsetneq" to "⊊", "to" to "→", "rightarrow" to "→", "leftarrow" to "←", "gets" to "←", "leftrightarrow" to "↔", "Rightarrow" to "⇒",
    "Leftarrow" to "⇐", "Leftrightarrow" to "⇔", "implies" to "⟹", "impliedby" to "⟸", "iff" to "⟺", "mapsto" to "↦",
    "longrightarrow" to "⟶", "longleftarrow" to "⟵", "Longrightarrow" to "⟹", "uparrow" to "↑", "downarrow" to "↓", "nearrow" to "↗",
    "searrow" to "↘", "perp" to "⊥", "parallel" to "∥", "mid" to "∣", "nmid" to "∤", "vdash" to "⊢", "models" to "⊨", "colon" to ":",
    "coloneqq" to "≔", "triangleq" to "≜", "doteq" to "≐", "prec" to "≺", "succ" to "≻", "preceq" to "⪯", "succeq" to "⪰", "bmod" to "mod",
    "hookrightarrow" to "↪", "rightleftharpoons" to "⇌", "therefore" to "∴", "because" to "∵",
)
private val BIG = mapOf("sum" to "∑", "prod" to "∏", "coprod" to "∐", "bigcup" to "⋃", "bigcap" to "⋂", "bigoplus" to "⨁",
    "bigotimes" to "⨂", "bigvee" to "⋁", "bigwedge" to "⋀", "bigsqcup" to "⨆")
private val INTEGRALS = mapOf("int" to "∫", "iint" to "∬", "iiint" to "∭", "oint" to "∮")
private val LIMIT_FUNCS = setOf("lim", "limsup", "liminf", "max", "min", "sup", "inf", "det", "gcd", "Pr", "argmax", "argmin")
private val FUNCS = setOf("sin", "cos", "tan", "sec", "csc", "cot", "arcsin", "arccos", "arctan", "sinh", "cosh", "tanh", "coth", "log",
    "ln", "lg", "exp", "dim", "ker", "deg", "arg", "hom", "mod", "Tr", "tr", "rank", "sgn", "Var", "Cov", "E")
private val SPACES = mapOf("," to .17f, ":" to .22f, ">" to .22f, ";" to .28f, " " to .33f, "quad" to 1f, "qquad" to 2f, "!" to 0f,
    "thinspace" to .17f, "enspace" to .5f)
private val ACCENTS = mapOf("hat" to "^", "widehat" to "^", "bar" to "‾", "overline" to "‾", "vec" to "→", "overrightarrow" to "→",
    "overleftarrow" to "←", "dot" to "˙", "ddot" to "¨", "tilde" to "~", "widetilde" to "~", "acute" to "´", "grave" to "`", "check" to "ˇ",
    "breve" to "˘", "underline" to "_", "overbrace" to "⏞", "underbrace" to "⏟")
private val IGNORED = setOf("displaystyle", "textstyle", "scriptstyle", "scriptscriptstyle", "limits", "nolimits", "nonumber", "notag",
    "left.", "right.", "big", "Big", "bigg", "Bigg", "bigl", "bigr", "Bigl", "Bigr", "biggl", "biggr", "Biggl", "Biggr", "middle", "relax")
private val ENVIRONMENTS = mapOf("matrix" to ("" to ""), "pmatrix" to ("(" to ")"), "bmatrix" to ("[" to "]"), "Bmatrix" to ("{" to "}"),
    "vmatrix" to ("|" to "|"), "Vmatrix" to ("‖" to "‖"), "smallmatrix" to ("" to ""), "cases" to ("{" to ""), "dcases" to ("{" to ""),
    "rcases" to ("" to "}"))

fun parseTex(tex: String): MathNode = TexParser(tex).document()

/** Each group is a nested layout when drawn; a formula nested deeper than this shows as source instead of overflowing the stack. */
const val MAX_TEX_DEPTH = 100

private class TexParser(private val s: String, private var depth: Int = 0) {
    private var i = 0

    /** Every recursion passes through [row] or [atom], so counting there bounds the tree's depth. */
    private inline fun <T> nested(block: () -> T): T {
        require(++depth <= MAX_TEX_DEPTH) { "수식이 너무 깊게 중첩돼 있어요." }
        try { return block() } finally { depth-- }
    }
    private fun row(stops: Set<String>): MathNode = nested { rowItems(stops) }
    private fun atom(): MathNode? = nested { atomToken() }

    fun document(): MathNode {
        val rows = table(setOf())
        return if (rows.size == 1 && rows[0].size == 1) rows[0][0] else MTable(rows, "c")
    }

    private fun peek(): String? {
        var j = i
        while (j < s.length && s[j].isWhitespace()) j++
        if (j >= s.length) return null
        return token(j).first
    }
    private fun next(): String? {
        while (i < s.length && s[i].isWhitespace()) i++
        if (i >= s.length) return null
        val (t, end) = token(i); i = end; return t
    }
    private fun token(at: Int): Pair<String, Int> {
        val c = s[at]
        if (c == '\\' && at + 1 < s.length) {
            if (s[at + 1].isLetter()) { var j = at + 1; while (j < s.length && s[j].isLetter()) j++; return s.substring(at, j) to j }
            return s.substring(at, at + 2) to at + 2
        }
        if (c.isHighSurrogate() && at + 1 < s.length) return s.substring(at, at + 2) to at + 2
        return c.toString() to at + 1
    }

    /** Rows of cells until `\end` or one of [stops]. Cells split on `&`, rows on `\\`. */
    fun table(stops: Set<String>): List<List<MathNode>> {
        val rows = mutableListOf<List<MathNode>>(); var cells = mutableListOf<MathNode>()
        while (true) {
            cells += row(stops + setOf("&", "\\\\", "\\end", "\\cr"))
            when (peek()) {
                "&" -> next()
                "\\\\", "\\cr" -> { next(); skipOptional(); rows += cells; cells = mutableListOf() }
                else -> { if (cells.size > 1 || cells.first() != MRow(emptyList()) || rows.isEmpty()) rows += cells; return rows }
            }
        }
    }

    private fun rowItems(stops: Set<String>): MathNode {
        val items = mutableListOf<MathNode>()
        while (true) {
            val t = peek() ?: break
            if (t in stops || t == "}" || t == "\\right") break
            var atom = scripts(atom() ?: break)
            // A sign at the start, or after an operator or opening bracket, is unary: no operator spacing.
            val previous = items.lastOrNull()
            if (atom is MSym && atom.style == SymStyle.Op && atom.text in setOf("−", "+", "±", "∓") &&
                (previous == null || (previous is MSym && (previous.style == SymStyle.Op || previous.text in setOf("(", "[", "{", ",\u2009", "|"))))) atom = atom.copy(style = SymStyle.Normal)
            items += atom
        }
        return if (items.size == 1) items[0] else MRow(items)
    }

    private fun group(): MathNode {
        val t = peek() ?: return MRow(emptyList())
        if (t == "{") { next(); val r = row(setOf()); if (peek() == "}") next(); return r }
        return atom() ?: MRow(emptyList())
    }
    private fun rawGroup(): String {
        while (i < s.length && s[i].isWhitespace()) i++
        if (i >= s.length) return ""
        if (s[i] != '{') return next() ?: ""
        var depth = 0; val start = i + 1
        while (i < s.length) {
            when (s[i]) { '{' -> depth++; '}' -> { depth--; if (depth == 0) { i++; return s.substring(start, i - 1) } }; '\\' -> i++ }
            i++
        }
        return s.substring(start)
    }
    private fun skipOptional(): String? {
        while (i < s.length && s[i].isWhitespace()) i++
        if (i >= s.length || s[i] != '[') return null
        val end = s.indexOf(']', i); if (end < 0) return null
        return s.substring(i + 1, end).also { i = end + 1 }
    }

    private fun scripts(base: MathNode): MathNode {
        var sup: MathNode? = null; var sub: MathNode? = null; var b = base
        while (true) {
            when (peek()) {
                "^" -> { next(); sup = group() }
                "_" -> { next(); sub = group() }
                "'" -> { next(); sup = MRow(((sup as? MRow)?.items ?: listOfNotNull(sup)) + MSym("′")) } // One row however many primes.
                else -> break
            }
        }
        if (sup == null && sub == null) return b
        if (b is MLimits && b.under == null && b.over == null) return MLimits(b.base, sub, sup)
        if (b is MRow && b.items.isEmpty()) b = MSym("")
        return MScripts(b, sup, sub)
    }

    private fun atomToken(): MathNode? {
        val t = next() ?: return null
        return when {
            t == "{" -> { val r = row(setOf()); if (peek() == "}") next(); r }
            t == "^" || t == "_" -> { i -= 1; MRow(emptyList()) }
            t == "~" -> MSpace(.33f)
            t.startsWith("\\") -> command(t.substring(1))
            t[0].isDigit() || t == "." && peek()?.firstOrNull()?.isDigit() == true -> {
                val number = StringBuilder(t)
                while (i < s.length && (s[i].isDigit() || s[i] == '.' && i + 1 < s.length && s[i + 1].isDigit())) number.append(s[i++])
                MSym(number.toString(), SymStyle.Upright)
            }
            t[0].isLetter() && t.length == 1 && t[0].code < 0x250 -> MSym(t, SymStyle.Italic)
            t == "-" -> MSym("−", SymStyle.Op)
            t == "*" -> MSym("∗", SymStyle.Op)
            t in setOf("+", "=", "<", ">", "≤", "≥", "≠", "→", "←", "±", "×", "÷") -> MSym(t, SymStyle.Op)
            t == "," || t == ";" -> MSym(t + " ")
            t == "'" -> MSym("′")
            t == "&" || t == "}" -> MRow(emptyList())
            else -> MSym(t)
        }
    }

    private fun delimiter(): String = when (val t = next() ?: ".") {
        "." -> ""
        "\\{", "\\lbrace" -> "{"; "\\}", "\\rbrace" -> "}"; "\\|", "\\Vert", "\\lVert", "\\rVert" -> "‖"
        "\\langle" -> "⟨"; "\\rangle" -> "⟩"; "\\lvert", "\\rvert", "\\vert" -> "|"
        "\\lceil" -> "⌈"; "\\rceil" -> "⌉"; "\\lfloor" -> "⌊"; "\\rfloor" -> "⌋"
        else -> t
    }

    private fun command(name: String): MathNode {
        GREEK[name]?.let { return MSym(it, SymStyle.Italic) }
        UPRIGHT[name]?.let { return MSym(it, SymStyle.Upright) }
        OPS[name]?.let { return MSym(it, SymStyle.Op) }
        BIG[name]?.let { return MLimits(MSym(it, SymStyle.Large), null, null) }
        INTEGRALS[name]?.let { return MSym(it, SymStyle.Large) }
        SPACES[name]?.let { return MSpace(it) }
        ACCENTS[name]?.let { return MAccent(group(), it, under = name in setOf("underline", "underbrace")) }
        if (name in LIMIT_FUNCS) return MLimits(MSym(if (name.startsWith("arg")) "arg " + name.drop(3) else name, SymStyle.Upright), null, null)
        if (name in FUNCS) return MRow(listOf(MSym(name, SymStyle.Upright), MSpace(.17f)))
        if (name in IGNORED) { if (name.startsWith("big") || name.startsWith("Big")) return MSym(delimiter()); return MRow(emptyList()) }
        return when (name) {
            "frac", "dfrac", "tfrac", "cfrac" -> MFrac(group(), group())
            "binom", "dbinom", "tbinom", "choose" -> MFenced("(", MFrac(group(), group(), bar = false), ")")
            "sqrt" -> { val index = skipOptional()?.let { TexParser(it, depth).document() }; MSqrt(group(), index) }
            "left" -> { val l = delimiter(); val body = row(setOf()); if (peek() == "\\right") next(); MFenced(l, body, delimiter()) }
            "right" -> { delimiter(); MRow(emptyList()) }
            "text", "textrm", "mbox", "textnormal", "textsf", "texttt", "mathrm", "operatorname", "mathsf", "mathtt", "textup", "hbox" ->
                MSym(rawGroup(), SymStyle.Upright)
            "textit", "mathit", "emph" -> MSym(rawGroup(), SymStyle.Italic)
            "textbf" -> MSym(rawGroup(), SymStyle.Bold)
            "mathbf", "boldsymbol", "bm", "pmb" -> embolden(group())
            "mathbb" -> MSym(letters(rawGroup(), 0x1D538, mapOf('C' to "ℂ", 'H' to "ℍ", 'N' to "ℕ", 'P' to "ℙ", 'Q' to "ℚ", 'R' to "ℝ", 'Z' to "ℤ")), SymStyle.Upright)
            "mathcal", "mathscr" -> MSym(letters(rawGroup(), 0x1D49C, mapOf('B' to "ℬ", 'E' to "ℰ", 'F' to "ℱ", 'H' to "ℋ", 'I' to "ℐ", 'L' to "ℒ", 'M' to "ℳ", 'R' to "ℛ")), SymStyle.Upright)
            "mathfrak" -> MSym(letters(rawGroup(), 0x1D504, mapOf('C' to "ℭ", 'H' to "ℌ", 'I' to "ℑ", 'R' to "ℜ", 'Z' to "ℨ")), SymStyle.Upright)
            "not" -> { val n = atom(); if (n is MSym) MSym(n.text + "̸", n.style) else n ?: MRow(emptyList()) }
            "pmod" -> MRow(listOf(MSpace(.5f), MSym("(mod "), group(), MSym(")")))
            "overset", "stackrel" -> { val over = group(); MLimits(group(), null, over) }
            "underset" -> { val under = group(); MLimits(group(), under, null) }
            "label", "tag", "hspace", "vspace", "color", "textcolor" -> { rawGroup(); if (name == "textcolor") group() else MRow(emptyList()) }
            "begin" -> environment(rawGroup())
            "end" -> { rawGroup(); MRow(emptyList()) }
            else -> MSym("\\$name", SymStyle.Unknown)
        }
    }

    private fun environment(name: String): MathNode {
        val env = name.removeSuffix("*")
        if (env == "array" || env == "alignat") rawGroup()
        val rows = table(setOf())
        if (peek() == "\\end") { next(); rawGroup() }
        val (l, r) = ENVIRONMENTS[env] ?: ("" to "")
        val align = when (env) { "cases", "dcases", "rcases" -> "l"; "align", "aligned", "split", "eqnarray", "alignat", "flalign" -> "rl"; else -> "c" }
        val grid = MTable(rows, align)
        return if (l.isEmpty() && r.isEmpty()) grid else MFenced(l, grid, r)
    }

    private fun embolden(node: MathNode): MathNode = when (node) {
        is MSym -> node.copy(style = SymStyle.Bold)
        is MRow -> MRow(node.items.map(::embolden))
        is MScripts -> node.copy(base = embolden(node.base))
        else -> node
    }

    private fun letters(text: String, start: Int, exceptions: Map<Char, String>) = buildString {
        for (c in text) when {
            c in exceptions -> append(exceptions[c])
            c in 'A'..'Z' -> appendCodePoint(start + (c - 'A'))
            c in 'a'..'z' -> appendCodePoint(start + 26 + (c - 'a'))
            else -> append(c)
        }
    }
}

// --- Inline math: styled text --------------------------------------------------------

private val MathFont = SpanStyle(fontFamily = FontFamily.Serif)
private val COMBINING = mapOf("^" to "̂", "‾" to "̅", "~" to "̃", "→" to "⃗", "˙" to "̇", "¨" to "̈",
    "_" to "̲", "´" to "́", "`" to "̀", "ˇ" to "̌", "˘" to "̆", "⏞" to "̅", "⏟" to "̲")

private fun MathNode.simple(): Boolean = when (this) {
    is MSym -> text.length <= 3
    is MRow -> items.size <= 1 && items.all { it.simple() }
    is MScripts -> base.simple()
    else -> false
}

fun AnnotatedString.Builder.appendMath(node: MathNode) {
    withStyle(MathFont) { math(node) }
}

private fun AnnotatedString.Builder.math(node: MathNode) {
    when (node) {
        is MRow -> node.items.forEach { math(it) }
        is MSym -> when (node.style) {
            SymStyle.Italic -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { append(node.text) }
            SymStyle.Bold -> withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(node.text) }
            SymStyle.Op -> append(" ${node.text} ")
            SymStyle.Unknown -> withStyle(SpanStyle(color = Muted)) { append(node.text) }
            else -> append(node.text)
        }
        is MSpace -> if (node.em > 0) append(if (node.em >= .5f) " " else " ")
        is MScripts -> {
            math(node.base)
            node.sub?.let { withStyle(SpanStyle(baselineShift = BaselineShift.Subscript, fontSize = .72.em)) { math(it) } }
            node.sup?.let { withStyle(SpanStyle(baselineShift = BaselineShift.Superscript, fontSize = .72.em)) { math(it) } }
        }
        is MLimits -> math(MScripts(node.base, node.over, node.under))
        is MFrac -> if (!node.bar) { math(node.num); append(", "); math(node.den) } else if (node.num.simple() && node.den.simple()) {
            math(node.num); append("/"); math(node.den)
        } else { append("("); math(node.num); append(")/("); math(node.den); append(")") }
        is MSqrt -> {
            node.index?.let { withStyle(SpanStyle(baselineShift = BaselineShift.Superscript, fontSize = .6.em)) { math(it) } }
            append("√"); if (node.body.simple()) math(node.body) else { append("("); math(node.body); append(")") }
        }
        is MAccent -> {
            val mark = COMBINING[node.mark] ?: ""
            val body = node.body
            if (body is MSym && node.mark in setOf("‾", "_", "⏞", "⏟")) append(body.text.map { "$it$mark" }.joinToString(""))
            else if (body is MSym) { append(body.text); append(mark) } else { math(body); append(mark) }
        }
        is MFenced -> { append(node.left); math(node.body); append(node.right) }
        is MTable -> node.rows.forEachIndexed { r, cells ->
            if (r > 0) append("; ")
            cells.forEachIndexed { c, cell -> if (c > 0) append(if (node.align == "rl") "" else "  "); math(cell) }
        }
    }
}

// --- Display math: laid out with Compose ---------------------------------------------

/** Splits a row into flat runs (one Text each) and the boxes between them. */
private fun MRow.runs(): List<MathNode> {
    val out = mutableListOf<MathNode>(); var run = mutableListOf<MathNode>()
    for (item in items) {
        if (item.flat()) run += item else { if (run.isNotEmpty()) { out += MRow(run); run = mutableListOf() }; out += item }
    }
    if (run.isNotEmpty()) out += MRow(run)
    return out
}

/** Can be drawn as one Text (scripts as baseline shifts) instead of separate layout boxes. */
private fun MathNode.flat(): Boolean = when (this) {
    is MSym, is MSpace -> true
    is MRow -> items.all { it.flat() }
    is MScripts -> base.flat() && sup?.flat() != false && sub?.flat() != false && (base !is MSym || (base as MSym).style != SymStyle.Large)
    is MAccent -> body is MSym && (body as MSym).text.length == 1 && (body as MSym).text[0] in 'A'..'z' // Combining marks are reliable on Latin only.
    is MFenced -> body.flat()
    else -> false
}

@Composable fun MathView(node: MathNode, size: Float, modifier: Modifier = Modifier) {
    val color = LocalContentColor.current
    when {
        node.flat() -> Text(buildAnnotatedString { appendMath(node) }, modifier, fontSize = size.sp, lineHeight = (size * 1.25f).sp, softWrap = false)
        node is MRow -> Row(modifier, verticalAlignment = Alignment.CenterVertically) {
            remember(node) { node.runs() }.forEach { MathView(it, size) }
        }
        node is MFrac -> Column(modifier.width(IntrinsicSize.Max).padding(horizontal = 2.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            val inner = maxOf(11f, size * .9f)
            MathView(node.num, inner, Modifier.padding(bottom = 2.dp))
            if (node.bar) Box(Modifier.fillMaxWidth().height(1.dp).background(color)) else Spacer(Modifier.height(3.dp))
            MathView(node.den, inner, Modifier.padding(top = 2.dp))
        }
        node is MSqrt -> Row(modifier.height(IntrinsicSize.Min), verticalAlignment = Alignment.CenterVertically) {
            node.index?.let { MathView(it, size * .6f, Modifier.align(Alignment.Top).padding(top = 2.dp)) }
            Canvas(Modifier.width((size * .62f).dp).fillMaxHeight()) {
                val w = this.size.width; val h = this.size.height
                val path = Path().apply { moveTo(0f, h * .6f); lineTo(w * .28f, h * .5f); lineTo(w * .58f, h * .96f); lineTo(w, 1f) }
                drawPath(path, color, style = Stroke(width = 1.3.dp.toPx()))
            }
            Box(Modifier.drawBehind { drawLine(color, Offset(0f, .65.dp.toPx()), Offset(this.size.width, .65.dp.toPx()), 1.3.dp.toPx()) }.padding(top = 3.dp, start = 1.dp, end = 2.dp)) {
                MathView(node.body, size)
            }
        }
        node is MLimits -> Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
            node.over?.let { MathView(it, size * .7f) }
            MathView(node.base, if ((node.base as? MSym)?.style == SymStyle.Large) size * 1.55f else size)
            node.under?.let { MathView(it, size * .7f) }
        }
        node is MScripts -> {
            val big = (node.base as? MSym)?.style == SymStyle.Large
            Row(modifier.height(IntrinsicSize.Min), verticalAlignment = Alignment.CenterVertically) {
                MathView(node.base, if (big) size * 1.55f else size)
                // A lone script is pushed up (or down) by a spacer; both scripts sit at the top and bottom.
                Column(Modifier.fillMaxHeight().padding(start = 1.dp), verticalArrangement = Arrangement.SpaceBetween) {
                    node.sup?.let { MathView(it, size * .7f) } ?: Spacer(Modifier)
                    if (node.sup == null || node.sub == null) Spacer(Modifier.height((size * .45f).dp))
                    node.sub?.let { MathView(it, size * .7f) } ?: Spacer(Modifier)
                }
            }
        }
        node is MAccent -> Column(modifier.width(IntrinsicSize.Max), horizontalAlignment = Alignment.CenterHorizontally) {
            val line = node.mark in setOf("‾", "_")
            if (!node.under) { if (line) Box(Modifier.fillMaxWidth().padding(bottom = 1.dp).height(1.dp).background(color)) else Text(node.mark, fontSize = (size * .7f).sp, lineHeight = (size * .6f).sp) }
            MathView(node.body, size)
            if (node.under) { if (line) Box(Modifier.fillMaxWidth().padding(top = 1.dp).height(1.dp).background(color)) else Text(node.mark, fontSize = (size * .7f).sp, lineHeight = (size * .6f).sp) }
        }
        node is MFenced -> Row(modifier.height(IntrinsicSize.Min), verticalAlignment = Alignment.CenterVertically) {
            Delimiter(node.left, size, color); MathView(node.body, size, Modifier.padding(horizontal = 1.dp)); Delimiter(node.right, size, color)
        }
        node is MTable -> MathGrid(node, size)
        else -> Text(buildAnnotatedString { appendMath(node) }, modifier, fontSize = size.sp)
    }
}

@Composable private fun Delimiter(kind: String, size: Float, color: Color) {
    if (kind.isEmpty()) return
    Canvas(Modifier.width((size * if (kind == "{" || kind == "}") .5f else .38f).dp).fillMaxHeight().padding(vertical = 1.dp)) { delimiter(kind, color) }
}

private fun DrawScope.delimiter(kind: String, color: Color) {
    val w = size.width; val h = size.height; val stroke = Stroke(width = 1.2.dp.toPx())
    val path = Path()
    when (kind) {
        "(" -> { path.moveTo(w * .85f, 0f); path.quadraticTo(-w * .35f, h / 2, w * .85f, h) }
        ")" -> { path.moveTo(w * .15f, 0f); path.quadraticTo(w * 1.35f, h / 2, w * .15f, h) }
        "[", "⌈", "⌊" -> { path.moveTo(w * .8f, 0f); path.lineTo(w * .3f, 0f); path.lineTo(w * .3f, h); path.lineTo(w * .8f, h) }
        "]", "⌉", "⌋" -> { path.moveTo(w * .2f, 0f); path.lineTo(w * .7f, 0f); path.lineTo(w * .7f, h); path.lineTo(w * .2f, h) }
        "{" -> { path.moveTo(w * .85f, 0f); path.quadraticTo(w * .35f, 0f, w * .45f, h * .25f); path.quadraticTo(w * .5f, h * .5f, w * .1f, h * .5f)
                 path.quadraticTo(w * .5f, h * .5f, w * .45f, h * .75f); path.quadraticTo(w * .35f, h, w * .85f, h) }
        "}" -> { path.moveTo(w * .15f, 0f); path.quadraticTo(w * .65f, 0f, w * .55f, h * .25f); path.quadraticTo(w * .5f, h * .5f, w * .9f, h * .5f)
                 path.quadraticTo(w * .5f, h * .5f, w * .55f, h * .75f); path.quadraticTo(w * .65f, h, w * .15f, h) }
        "|" -> { path.moveTo(w / 2, 0f); path.lineTo(w / 2, h) }
        "‖" -> { path.moveTo(w * .3f, 0f); path.lineTo(w * .3f, h); path.moveTo(w * .7f, 0f); path.lineTo(w * .7f, h) }
        "⟨" -> { path.moveTo(w * .85f, 0f); path.lineTo(w * .15f, h / 2); path.lineTo(w * .85f, h) }
        "⟩" -> { path.moveTo(w * .15f, 0f); path.lineTo(w * .85f, h / 2); path.lineTo(w * .15f, h) }
        "/" -> { path.moveTo(w, 0f); path.lineTo(0f, h) }
        else -> { path.moveTo(w / 2, 0f); path.lineTo(w / 2, h) }
    }
    drawPath(path, color, style = stroke)
}

/** Matrix and aligned rows: columns sized to their widest cell. "rl" alternates right/left like `aligned`. */
@Composable private fun MathGrid(table: MTable, size: Float) {
    val density = LocalDensity.current
    val gap = with(density) { (if (table.align == "rl") 0.dp else (size * .9f).dp).roundToPx() }
    val rowGap = with(density) { (size * .35f).dp.roundToPx() }
    val columns = table.rows.maxOfOrNull { it.size } ?: 0
    Layout(content = { table.rows.forEach { cells -> repeat(columns) { c -> Box { cells.getOrNull(c)?.let { MathView(it, size) } } } } }) { measurables, _ ->
        val placeables = measurables.map { it.measure(Constraints()) }
        val rows = table.rows.size
        val widths = IntArray(columns) { c -> (0 until rows).maxOf { r -> placeables[r * columns + c].width } }
        val heights = IntArray(rows) { r -> (0 until columns).maxOfOrNull { c -> placeables[r * columns + c].height } ?: 0 }
        val width = widths.sum() + gap * (columns - 1).coerceAtLeast(0)
        val height = heights.sum() + rowGap * (rows - 1).coerceAtLeast(0)
        layout(width, height) {
            var y = 0
            for (r in 0 until rows) {
                var x = 0
                for (c in 0 until columns) {
                    val p = placeables[r * columns + c]
                    val dx = when { table.align == "l" -> 0; table.align == "rl" && c % 2 == 0 -> widths[c] - p.width; table.align == "rl" -> 0; else -> (widths[c] - p.width) / 2 }
                    p.place(x + dx, y + (heights[r] - p.height) / 2)
                    x += widths[c] + gap
                }
                y += heights[r] + rowGap
            }
        }
    }
}
