package dev.pocketade

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.widget.EditText
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView

class CodeView(context: Context) : EditText(context) {
    var changed: (String) -> Unit = {}
    var selected: (String) -> Unit = {}
    private var setting = false
    private val density = resources.displayMetrics.density
    private val gutter = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF6E7B6C.toInt(); typeface = Typeface.MONOSPACE; textAlign = Paint.Align.RIGHT
    }
    init {
        setTextColor(0xFFEBF0E6.toInt()); setBackgroundColor(0xFF101311.toInt())
        setHintTextColor(0xFF6E7B6C.toInt()); typeface = Typeface.MONOSPACE; textSize = 13f
        gravity = Gravity.TOP or Gravity.START
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        setHorizontallyScrolling(true)
        isHorizontalScrollBarEnabled = true; isVerticalScrollBarEnabled = true
        setPadding((50 * density).toInt(), (14 * density).toInt(), (20 * density).toInt(), (120 * density).toInt())
        setLineSpacing(5 * density, 1f)
        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { if (!setting) changed(s.toString()) }
            override fun afterTextChanged(s: Editable?) { if (s != null) highlight(s) }
        })
    }
    fun content(value: String) {
        if (text.toString() == value) return
        setting = true
        val pos = selectionStart.coerceAtLeast(0).coerceAtMost(value.length)
        setText(value); setSelection(pos)
        setting = false
    }
    override fun onSelectionChanged(start: Int, end: Int) {
        super.onSelectionChanged(start, end)
        if (!isAttachedToWindow) return
        if (start >= 0 && end >= start && end <= text.length) selected(text.substring(start, end))
    }
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val lines = layout ?: return
        gutter.textSize = textSize * .78f
        val first = lines.getLineForVertical(scrollY)
        val last = lines.getLineForVertical(scrollY + height)
        for (i in first..last) canvas.drawText((i + 1).toString(), scrollX + 36 * density,
            (lines.getLineBaseline(i) + totalPaddingTop).toFloat(), gutter)
    }
    private fun highlight(text: Editable) {
        text.getSpans(0, text.length, ForegroundColorSpan::class.java).forEach { text.removeSpan(it) }
        for ((range, color) in codeColors(text.toString())) text.setSpan(ForegroundColorSpan(color.toInt()), range.first, range.last + 1, 0)
    }
}

@Composable actual fun CodeEditor(file: OpenFile, onChange: (String) -> Unit, onSelect: (String) -> Unit, modifier: Modifier) {
    key(file.path) {
        AndroidView(factory = { CodeView(it).apply { changed = onChange; selected = onSelect; content(file.text) } },
            update = { view -> view.changed = onChange; view.selected = onSelect; view.content(file.text) }, modifier = modifier)
    }
}
