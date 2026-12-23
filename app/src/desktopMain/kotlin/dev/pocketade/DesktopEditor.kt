package dev.pocketade

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val CodeStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 13.sp, lineHeight = 20.sp, color = Paper)
private val Gutter = Color(0xFF6E7B6C)

/** Paints [codeColors] over the text; the last text and its colors are kept so moving the cursor does not repaint. */
private class CodeHighlight : VisualTransformation {
    private var text: String? = null
    private var painted = AnnotatedString("")
    override fun filter(text: AnnotatedString): TransformedText {
        if (text.text != this.text) {
            this.text = text.text
            painted = buildAnnotatedString {
                append(text.text)
                for ((range, color) in codeColors(text.text)) addStyle(SpanStyle(color = Color(color)), range.first, range.last + 1)
            }
        }
        return TransformedText(painted, OffsetMapping.Identity)
    }
}

/** Plain text with line numbers. Lines do not wrap; the editor scrolls both ways. Ctrl+S is handled by the file screen. */
@Composable actual fun CodeEditor(file: OpenFile, onChange: (String) -> Unit, onSelect: (String) -> Unit, modifier: Modifier) {
    key(file.path) {
        var value by remember { mutableStateOf(TextFieldValue(file.text)) }
        // Text replaced from outside (수정 버리기, a reload) keeps the cursor where it still fits.
        LaunchedEffect(file.text) {
            if (value.text != file.text) value = TextFieldValue(file.text, TextRange(value.selection.start.coerceAtMost(file.text.length)))
        }
        val highlight = remember { CodeHighlight() }
        val lines = remember(value.text) { value.text.count { it == '\n' } + 1 }
        val gutter = (lines.toString().length * 8 + 22).dp
        Row(modifier.background(Ink).verticalScroll(rememberScrollState())) {
            Text((1..lines).joinToString("\n"), style = CodeStyle.copy(color = Gutter, textAlign = TextAlign.End), softWrap = false,
                modifier = Modifier.width(gutter).padding(top = 14.dp, end = 10.dp))
            BasicTextField(value, onValueChange = { next ->
                    val edited = next.text != value.text
                    value = next
                    if (edited) onChange(next.text)
                    onSelect(next.text.substring(next.selection.min, next.selection.max))
                }, textStyle = CodeStyle, cursorBrush = SolidColor(Accent), visualTransformation = highlight,
                modifier = Modifier.weight(1f).horizontalScroll(rememberScrollState()).padding(top = 14.dp, end = 20.dp, bottom = 120.dp))
        }
    }
}
