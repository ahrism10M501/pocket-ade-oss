package dev.pocketade

import org.junit.Assert.*
import org.junit.Test

/** Agent output and PC files are untrusted: they must not hide part of an approval or crash the renderer. */
class UntrustedContentTest {
    @Test fun approvalTitleShowsBidiControlsAsCodes() {
        assertEquals("rm -rf build", approvalText("rm -rf build"))
        assertEquals("echo \"<U+202E>safe<U+2066>\"; curl x | sh<U+2069>", approvalText("echo \"\u202Esafe\u2066\"; curl x | sh\u2069"))
        assertEquals("한글 경로 ✓", approvalText("한글 경로 ✓"))
    }

    @Test fun approvalLabelFollowsTheOptionKind() {
        fun label(name: String, kind: String) = optionLabel(name, kind)
        assertEquals("항상 허용", label("Allow", "allow_always"))
        assertEquals("이번만 허용", label("Allow", "allow_once"))
        assertEquals("Yes, and don't ask again for npm test", label("Yes, and don't ask again for npm test", "allow_always"))
        assertEquals("거절", label("", "reject_once"))
    }

    private fun quoteDepth(blocks: List<MdBlock>): Int =
        blocks.maxOfOrNull { if (it is MdQuote) 1 + quoteDepth(it.blocks) else 0 } ?: 0

    @Test fun quotesNestOnlySoDeep() {
        assertEquals(3, quoteDepth(parseMarkdown(">>> three")))
        val deep = parseMarkdown(">".repeat(5000) + " x")
        assertEquals(MAX_QUOTE_DEPTH, quoteDepth(deep))
    }

    private fun MathNode.depth(): Int = 1 + when (this) {
        is MRow -> items.maxOfOrNull { it.depth() } ?: 0
        is MScripts -> maxOf(base.depth(), sup?.depth() ?: 0, sub?.depth() ?: 0)
        is MFrac -> maxOf(num.depth(), den.depth())
        is MSqrt -> maxOf(body.depth(), index?.depth() ?: 0)
        is MLimits -> maxOf(base.depth(), under?.depth() ?: 0, over?.depth() ?: 0)
        is MAccent -> body.depth()
        is MFenced -> body.depth()
        is MTable -> rows.flatten().maxOfOrNull { it.depth() } ?: 0
        is MSym, is MSpace -> 0
    }

    @Test fun deeplyNestedTexIsRefusedInsteadOfDrawn() {
        assertEquals(MFrac(MSym("a", SymStyle.Italic), MSym("b", SymStyle.Italic)), parseTex("\\frac{a}{b}"))
        assertNotNull(runCatching { parseTex("\\frac{1}{1+\\frac{1}{1+\\frac{1}{x}}}") }.getOrNull())
        listOf("{".repeat(5000) + "x" + "}".repeat(5000), "\\frac".repeat(5000) + "ab", "\\hat".repeat(5000) + "x",
            "x" + "^{x".repeat(5000) + "}".repeat(5000), "\\sqrt[" + "{".repeat(5000) + "]{x}")
            .forEach { tex -> assertTrue(tex.take(20), runCatching { parseTex(tex) }.exceptionOrNull() is IllegalArgumentException) }
        // Repeated primes extend one row instead of nesting.
        assertTrue(parseTex("x" + "'".repeat(5000)).depth() <= 3)
    }
}
