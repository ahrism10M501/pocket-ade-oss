package dev.pocketade

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString as ClipText
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/* CommonMark-ish rendering for chat: enough for what agents write, small enough to stay fast. */

sealed interface MdBlock
data class MdParagraph(val text: String) : MdBlock
data class MdHeading(val level: Int, val text: String) : MdBlock
data class MdCode(val lang: String, val code: String) : MdBlock
data class MdMath(val tex: String) : MdBlock
data class MdQuote(val blocks: List<MdBlock>) : MdBlock
data class MdItem(val level: Int, val marker: String, val checked: Boolean?, val text: String) : MdBlock
data class MdTable(val header: List<String>, val align: List<Char>, val rows: List<List<String>>) : MdBlock
data object MdRule : MdBlock

private val FENCE = Regex("^\\s*(`{3,}|~{3,})\\s*([\\w+#.-]*).*$")
private val HEADING = Regex("^(#{1,6})\\s+(.*?)\\s*#*$")
private val RULE = Regex("^([-*_])(\\s*\\1){2,}$")
private val ITEM = Regex("^(\\s*)([-*+]|\\d{1,9}[.)])\\s+(.*)$")
private val TABLE_SEPARATOR = Regex("^\\s*\\|?\\s*:?-+:?\\s*(\\|\\s*:?-+:?\\s*)*\\|?\\s*$")
/** Each quote level is a nested layout; thousands of `>` from a message would overflow the main thread's stack. */
const val MAX_QUOTE_DEPTH = 8

fun parseMarkdown(source: String, depth: Int = 0): List<MdBlock> {
    val lines = source.replace("\r\n", "\n").split('\n')
    val out = mutableListOf<MdBlock>()
    val paragraph = StringBuilder()
    fun flush() { if (paragraph.isNotBlank()) out += MdParagraph(paragraph.toString().trimEnd()); paragraph.clear() }
    var i = 0
    while (i < lines.size) {
        val line = lines[i]; val t = line.trim()
        val fence = FENCE.matchEntire(line)
        if (fence != null) {
            flush()
            val marker = fence.groupValues[1]; val lang = fence.groupValues[2].lowercase()
            val indent = line.indexOfFirst { !it.isWhitespace() }
            val body = mutableListOf<String>(); i++
            while (i < lines.size && !lines[i].trim().let { it.startsWith(marker) && it.trim(marker[0]).isBlank() }) {
                body += lines[i].let { l -> l.drop(minOf(indent, l.indexOfFirst { !it.isWhitespace() }.let { if (it < 0) l.length else it })) }; i++
            }
            i++
            out += if (lang in setOf("math", "latex", "tex", "katex")) MdMath(body.joinToString("\n")) else MdCode(lang, body.joinToString("\n"))
            continue
        }
        if (t.startsWith("$$") || t.startsWith("\\[")) {
            flush()
            val close = if (t.startsWith("$$")) "$$" else "\\]"
            val rest = t.substring(2)
            if (rest.contains(close)) {
                out += MdMath(rest.substringBefore(close))
                val after = rest.substringAfter(close).trim()
                if (after.isNotEmpty()) paragraph.append(after).append('\n')
                i++; continue
            }
            val body = StringBuilder(rest); i++
            while (i < lines.size && !lines[i].contains(close)) { body.append('\n').append(lines[i]); i++ }
            if (i < lines.size) { body.append('\n').append(lines[i].substringBefore(close)); i++ }
            out += MdMath(body.toString()); continue
        }
        if (t.isEmpty()) { flush(); i++; continue }
        val heading = HEADING.matchEntire(t)
        if (heading != null) { flush(); out += MdHeading(heading.groupValues[1].length, heading.groupValues[2]); i++; continue }
        if (RULE.matches(t)) { flush(); out += MdRule; i++; continue }
        if ('|' in t && i + 1 < lines.size && TABLE_SEPARATOR.matches(lines[i + 1]) && '-' in lines[i + 1]) {
            flush()
            val header = cells(t); val align = cells(lines[i + 1]).map { c -> if (c.endsWith(":") && c.startsWith(":")) 'c' else if (c.endsWith(":")) 'r' else 'l' }
            val rows = mutableListOf<List<String>>(); i += 2
            while (i < lines.size && '|' in lines[i] && lines[i].isNotBlank()) { rows += cells(lines[i]); i++ }
            out += MdTable(header, align, rows); continue
        }
        if (t.startsWith(">")) {
            flush()
            val quoted = StringBuilder()
            while (i < lines.size && lines[i].trim().startsWith(">")) { quoted.append(lines[i].trim().removePrefix(">").removePrefix(" ")).append('\n'); i++ }
            out += if (depth < MAX_QUOTE_DEPTH) MdQuote(parseMarkdown(quoted.toString(), depth + 1)) else MdParagraph(quoted.toString().trimEnd())
            continue
        }
        val item = ITEM.matchEntire(line)
        if (item != null) {
            flush()
            val level = (item.groupValues[1].replace("\t", "    ").length / 2).coerceAtMost(5)
            var text = item.groupValues[3]
            val checked = when { text.startsWith("[ ] ") -> false; text.startsWith("[x] ", true) -> true; else -> null }
            if (checked != null) text = text.substring(4)
            val body = StringBuilder(text); i++
            // Continuation lines belong to the item until a blank line or another block starts.
            while (i < lines.size && lines[i].isNotBlank() && ITEM.matchEntire(lines[i]) == null && FENCE.matchEntire(lines[i]) == null &&
                !lines[i].trim().let { it.startsWith(">") || it.startsWith("$$") || HEADING.matches(it) }) { body.append('\n').append(lines[i].trim()); i++ }
            out += MdItem(level, item.groupValues[2], checked, body.toString()); continue
        }
        paragraph.append(line.trimEnd()).append('\n'); i++
    }
    flush()
    return out
}

private fun cells(line: String): List<String> {
    var t = line.trim(); if (t.startsWith("|")) t = t.drop(1); if (t.endsWith("|") && !t.endsWith("\\|")) t = t.dropLast(1)
    return t.split(Regex("(?<!\\\\)\\|")).map { it.trim().replace("\\|", "|") }
}

// --- Inline -------------------------------------------------------------------------

private val CodeSpan = SpanStyle(fontFamily = FontFamily.Monospace, fontSize = .88.em, background = Color(0xFF262C25), color = Color(0xFFD6E4CB))
private val LinkStyles = TextLinkStyles(SpanStyle(color = Accent, textDecoration = TextDecoration.Underline))
private const val ESCAPABLE = "\\`*_{}[]()#+-.!|$~<>"
private val URL = Regex("https?://[^\\s<>()\\[\\]]+[^\\s<>()\\[\\].,;:!?'\"]")

fun inlineMarkdown(text: String): AnnotatedString = buildAnnotatedString { inline(text) }

private fun AnnotatedString.Builder.inline(s: String) {
    val plain = StringBuilder()
    fun flush() { if (plain.isNotEmpty()) { append(plain.toString()); plain.clear() } }
    var i = 0
    while (i < s.length) {
        val c = s[i]
        // \( … \) math, then ordinary backslash escapes.
        if (c == '\\' && i + 1 < s.length) {
            if (s[i + 1] == '(') { val end = s.indexOf("\\)", i + 2); if (end > 0) { flush(); appendMath(parseTex(s.substring(i + 2, end))); i = end + 2; continue } }
            if (s[i + 1] in ESCAPABLE) { plain.append(s[i + 1]); i += 2; continue }
        }
        if (c == '`') {
            var n = 1; while (i + n < s.length && s[i + n] == '`') n++
            val ticks = "`".repeat(n); val end = s.indexOf(ticks, i + n)
            if (end > 0) { flush(); withStyle(CodeSpan) { append(s.substring(i + n, end).let { if (it.startsWith(" ") && it.endsWith(" ") && it.isNotBlank()) it.substring(1, it.length - 1) else it }) }; i = end + n; continue }
            plain.append(ticks); i += n; continue
        }
        if (c == '$') {
            val double = s.startsWith("$$", i); val open = if (double) 2 else 1
            val end = if (double) s.indexOf("$$", i + 2) else mathEnd(s, i)
            if (end > i + open) { flush(); appendMath(parseTex(s.substring(i + open, end))); i = end + open; continue }
        }
        if ((c == '*' || c == '_') && !(c == '_' && i > 0 && s[i - 1].isLetterOrDigit())) {
            var n = 1; while (i + n < s.length && s[i + n] == c && n < 3) n++
            val run = c.toString().repeat(n)
            val end = emphasisEnd(s, i + n, run)
            if (end > 0) {
                flush()
                val style = when (n) { 1 -> SpanStyle(fontStyle = FontStyle.Italic); 2 -> SpanStyle(fontWeight = FontWeight.Bold); else -> SpanStyle(fontWeight = FontWeight.Bold, fontStyle = FontStyle.Italic) }
                withStyle(style) { inline(s.substring(i + n, end)) }
                i = end + n; continue
            }
            plain.append(run); i += n; continue
        }
        if (c == '~' && s.startsWith("~~", i)) {
            val end = s.indexOf("~~", i + 2)
            if (end > i + 2) { flush(); withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) { inline(s.substring(i + 2, end)) }; i = end + 2; continue }
        }
        if (c == '[' || (c == '!' && s.startsWith("![", i))) {
            val start = if (c == '!') i + 1 else i
            val close = matching(s, start, '[', ']')
            if (close > 0 && close + 1 < s.length && s[close + 1] == '(') {
                val urlEnd = matching(s, close + 1, '(', ')')
                if (urlEnd > 0) {
                    flush()
                    val url = markdownDestination(s.substring(close + 2, urlEnd))
                    val label = s.substring(start + 1, close).ifBlank { url }
                    withLink(LinkAnnotation.Url(url, LinkStyles)) { if (c == '!') append("🖼 ") ; inline(label) }
                    i = urlEnd + 1; continue
                }
            }
        }
        if (c == '<') {
            val end = s.indexOf('>', i)
            val inside = if (end > 0) s.substring(i + 1, end) else ""
            if (inside.startsWith("http://") || inside.startsWith("https://") || inside.startsWith("file:") || inside.startsWith('/')) { flush(); withLink(LinkAnnotation.Url(inside, LinkStyles)) { append(inside) }; i = end + 1; continue }
        }
        if ((c == 'h') && (i == 0 || !s[i - 1].isLetterOrDigit()) && (s.startsWith("http://", i) || s.startsWith("https://", i))) {
            val match = URL.matchAt(s, i)
            if (match != null) { flush(); withLink(LinkAnnotation.Url(match.value, LinkStyles)) { append(match.value) }; i += match.value.length; continue }
        }
        plain.append(c); i++
    }
    flush()
}

/** Closing `$` of inline math, rejecting prices like "$5 and $10". */
private fun mathEnd(s: String, open: Int): Int {
    if (open + 1 >= s.length || s[open + 1].isWhitespace()) return -1
    var j = open + 1
    while (j < s.length) {
        when (s[j]) {
            '\\' -> j++
            '$' -> return if (!s[j - 1].isWhitespace() && (j + 1 >= s.length || !s[j + 1].isDigit())) j else -1
            '\n' -> if (j + 1 < s.length && s[j + 1] == '\n') return -1
        }
        j++
    }
    return -1
}

private fun emphasisEnd(s: String, from: Int, run: String): Int {
    if (from >= s.length || s[from].isWhitespace()) return -1
    var j = s.indexOf(run, from)
    while (j > 0) {
        val after = j + run.length
        val closes = !s[j - 1].isWhitespace() && (after >= s.length || s[after] != run[0]) && (run[0] != '_' || after >= s.length || !s[after].isLetterOrDigit())
        if (closes && j > from) return j
        j = s.indexOf(run, j + 1)
    }
    return -1
}

private fun matching(s: String, open: Int, a: Char, b: Char): Int {
    var depth = 0; var j = open
    while (j < s.length) {
        when (s[j]) { '\\' -> j++; a -> depth++; b -> { depth--; if (depth == 0) return j }; '\n' -> if (a == '(') return -1 }
        j++
    }
    return -1
}

// --- Rendering ----------------------------------------------------------------------

@Composable fun Markdown(text: String, modifier: Modifier = Modifier) {
    val blocks = remember(text) { safeParse(text) }
    SelectionContainer(modifier) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) { blocks.forEach { MdBlockView(it) } }
    }
}

/** Markdown file preview: blocks are parsed off the main thread and composed lazily, so long documents scroll smoothly. */
@Composable fun MarkdownDocument(text: String, modifier: Modifier = Modifier) {
    val blocks by produceState<List<MdBlock>?>(null, text) {
        value = withContext(Dispatchers.Default) { safeParse(text) }
    }
    LazyColumn(modifier, contentPadding = PaddingValues(start = 16.dp, top = 14.dp, end = 16.dp, bottom = 120.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        items(blocks.orEmpty()) { block -> SelectionContainer { MdBlockView(block) } }
    }
}

private val MD_IMAGE = Regex("!\\[([^\\]]*)]\\(\\s*(<[^>]+>|[^)\\s]+)(?:\\s+\"[^\"]*\")?\\s*\\)")
private val HTML_IMAGE = Regex("<img\\s[^>]*?src\\s*=\\s*[\"']([^\"']+)[\"'][^>]*>", RegexOption.IGNORE_CASE)
private val HTML_TAG = Regex("<[^>]+>")
private val HTML_ALT = Regex("alt\\s*=\\s*[\"']([^\"']*)[\"']", RegexOption.IGNORE_CASE)

/** A paragraph made only of images on the PC, as (alt, path); null when it has text or web images. */
private fun pcImages(text: String, base: String): List<Pair<String, String>>? {
    val t = text.trim()
    val found = if (t.startsWith("<") && t.endsWith(">")) {
        // An HTML block such as <p align="center"><img src="docs/logo.png"></p>, with no text of its own.
        if (HTML_TAG.replace(t, "").isNotBlank()) return null
        HTML_IMAGE.findAll(t).map { (HTML_ALT.find(it.value)?.groupValues?.get(1) ?: "") to it.groupValues[1] }.toList()
    } else {
        if (MD_IMAGE.replace(t, "").isNotBlank()) return null
        MD_IMAGE.findAll(t).map { it.groupValues[1] to it.groupValues[2] }.toList()
    }
    if (found.isEmpty()) return null
    return found.map { (alt, src) -> alt to (resolvePcPath(base, src) ?: return null) }
}

@Composable private fun MdBlockView(block: MdBlock) {
    when (block) {
        is MdParagraph -> {
            val files = LocalPcFiles.current
            val images = remember(block, files?.base) { files?.let { pcImages(block.text, it.base) } }
            if (images != null) Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { images.forEach { (alt, path) -> PcImage(path, alt) } }
            else Text(remember(block) { safeInline(block.text) }, fontSize = 14.sp, lineHeight = 22.sp)
        }
        is MdHeading -> Text(remember(block) { safeInline(block.text) }, fontSize = when (block.level) { 1 -> 20.sp; 2 -> 18.sp; 3 -> 16.sp; else -> 15.sp },
            lineHeight = 26.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = if (block.level <= 2) 6.dp else 2.dp))
        is MdCode -> CodeBlock(block)
        is MdMath -> MathBlock(block.tex)
        is MdRule -> HorizontalDivider(Modifier.padding(vertical = 4.dp), color = Line)
        is MdQuote -> Row(Modifier.height(IntrinsicSize.Min)) {
            Box(Modifier.width(3.dp).fillMaxHeight().background(Line, RoundedCornerShape(2.dp)))
            CompositionLocalProvider(LocalContentColor provides Muted) {
                Column(Modifier.padding(start = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) { block.blocks.forEach { MdBlockView(it) } }
            }
        }
        is MdItem -> Row(Modifier.padding(start = (block.level * 16).dp)) {
            val bullet = when {
                block.checked == true -> "☑"; block.checked == false -> "☐"
                block.marker[0].isDigit() -> block.marker
                else -> listOf("•", "◦", "▪")[block.level % 3]
            }
            Text(bullet, fontSize = 14.sp, lineHeight = 22.sp, color = Muted, modifier = Modifier.widthIn(min = 18.dp).padding(end = 6.dp))
            Text(remember(block) { safeInline(block.text) }, fontSize = 14.sp, lineHeight = 22.sp, modifier = Modifier.weight(1f))
        }
        is MdTable -> TableView(block)
    }
}

private fun safeParse(text: String) = runCatching { parseMarkdown(text) }.getOrElse { listOf(MdParagraph(text)) }
private fun safeInline(text: String) = runCatching { inlineMarkdown(text) }.getOrElse { AnnotatedString(text) }

@Composable private fun CodeBlock(block: MdCode) {
    val clipboard = LocalClipboardManager.current
    Column(Modifier.fillMaxWidth().background(Panel, RoundedCornerShape(6.dp))) {
        Row(Modifier.fillMaxWidth().padding(start = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(block.lang.ifBlank { "code" }, color = Muted, fontSize = 10.sp, modifier = Modifier.weight(1f))
            Text("복사", color = Muted, fontSize = 10.sp, modifier = Modifier.clickable {
                clipboard.setText(ClipText(block.code))
            }.padding(horizontal = 10.dp, vertical = 6.dp))
        }
        Text(block.code, fontFamily = FontFamily.Monospace, fontSize = 12.sp, lineHeight = 19.sp, softWrap = false,
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(start = 10.dp, end = 10.dp, bottom = 10.dp))
    }
}

@Composable fun MathBlock(tex: String) {
    val node = remember(tex) { runCatching { parseTex(tex.trim()) }.getOrNull() }
    Box(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 4.dp), contentAlignment = Alignment.Center) {
        if (node != null) MathView(node, 17f) else Text(tex, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
    }
}

private class GridLines { var columns = IntArray(0); var rows = IntArray(0); var header = 0 }

/** Columns as wide as their widest cell (up to a cap), scrolled sideways on narrow screens. */
@Composable private fun TableView(table: MdTable) {
    val cap = with(LocalDensity.current) { 260.dp.roundToPx() }
    val grid = remember(table) { GridLines() }
    val columns = maxOf(table.header.size, table.rows.maxOfOrNull { it.size } ?: 0)
    val all = remember(table) { (listOf(table.header) + table.rows).map { row -> List(columns) { c -> safeInline(row.getOrElse(c) { "" }) } } }
    Box(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
        Layout(content = {
            all.forEachIndexed { r, cells -> cells.forEach { cell ->
                Text(cell, fontSize = 13.sp, lineHeight = 19.sp, fontWeight = if (r == 0) FontWeight.SemiBold else null, modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp))
            } }
        }, modifier = Modifier.border(1.dp, Line, RoundedCornerShape(6.dp)).drawBehind {
            if (grid.rows.isEmpty()) return@drawBehind
            drawRect(Panel, size = Size(size.width, grid.header.toFloat()))
            grid.rows.forEach { y -> drawLine(Line, Offset(0f, y.toFloat()), Offset(size.width, y.toFloat()), 1f) }
            grid.columns.forEach { x -> drawLine(Line, Offset(x.toFloat(), 0f), Offset(x.toFloat(), size.height), 1f) }
        }) { measurables, _ ->
            val placeables = measurables.map { it.measure(Constraints(maxWidth = cap)) }
            val rows = all.size
            val widths = IntArray(columns) { c -> (0 until rows).maxOf { r -> placeables[r * columns + c].width } }
            val heights = IntArray(rows) { r -> (0 until columns).maxOf { c -> placeables[r * columns + c].height } }
            grid.columns = IntArray((columns - 1).coerceAtLeast(0)) { c -> widths.take(c + 1).sum() }
            grid.rows = IntArray((rows - 1).coerceAtLeast(0)) { r -> heights.take(r + 1).sum() }
            grid.header = heights.firstOrNull() ?: 0
            layout(widths.sum(), heights.sum()) {
                var y = 0
                for (r in 0 until rows) {
                    var x = 0
                    for (c in 0 until columns) {
                        val p = placeables[r * columns + c]
                        val dx = when (table.align.getOrElse(c) { 'l' }) { 'r' -> widths[c] - p.width; 'c' -> (widths[c] - p.width) / 2; else -> 0 }
                        p.place(x + dx, y); x += widths[c]
                    }
                    y += heights[r]
                }
            }
        }
    }
}
