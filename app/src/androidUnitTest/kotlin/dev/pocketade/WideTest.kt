package dev.pocketade

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WideTest {
    @Test fun windowClasses() {
        assertEquals(WindowClass.Phone, windowClass(360.dp, 780.dp))
        assertEquals(WindowClass.Phone, windowClass(780.dp, 360.dp))   // A phone on its side stays one screen at a time.
        assertEquals(WindowClass.Split, windowClass(1000.dp, 700.dp))
        assertEquals(WindowClass.Desk, windowClass(1280.dp, 800.dp))
        assertEquals(WindowClass.Phone, windowClass(1280.dp, 400.dp))  // Too short for side by side.
    }

    private fun typed(text: String) = TextFieldValue(text, TextRange(text.length))

    @Test fun plainEnterSends() {
        var clock = 10_000L
        val enter = HardEnter { clock }
        enter.noteEnter(shift = false)
        clock += 50
        assertEquals(typed("hello"), enter.take(typed("hello"), typed("hello\n")))
        // Taken once: a second line break is typed as is.
        assertNull(enter.take(typed("hello"), typed("hello\n")))
    }

    @Test fun koreanSyllableIsKept() {
        val enter = HardEnter { 5_000L }
        enter.noteEnter(shift = false)
        // The keyboard app finishes "한" first, then types the line break.
        assertNull(enter.take(typed("하"), typed("한")))
        assertEquals(typed("한"), enter.take(typed("한"), typed("한\n")))
    }

    @Test fun otherLineBreaksStay() {
        var clock = 1_000L
        val enter = HardEnter { clock }
        assertNull(enter.take(typed("a"), typed("a\n")))                // Screen keyboard: no physical Enter seen.
        enter.noteEnter(shift = true)
        assertNull(enter.take(typed("a"), typed("a\n")))                // Shift+Enter.
        enter.noteEnter(shift = false); clock += 5_000
        assertNull(enter.take(typed("a"), typed("a\n")))                // Too long ago to be that Enter.
        enter.noteEnter(shift = false)
        assertNull(enter.take(typed("a\nb"), typed("a\n")))             // Deleting is not typing a line break.
        val middle = TextFieldValue("ab\ncd", TextRange(3))
        assertEquals(TextFieldValue("abcd", TextRange(2)), enter.take(TextFieldValue("abcd", TextRange(2)), middle))
    }

    @Test fun codeColorsDoNotOverlap() {
        // "from" is a keyword, but inside a comment the comment's color wins.
        val runs = codeColors("x = 1 # from here")
        assertEquals(listOf(4..4 to 0xFFE2BF7B, 6..16 to 0xFF788775), runs)
        assertEquals(emptyList<Pair<IntRange, Long>>(), codeColors(""))
    }
}
