package dev.pocketade

import org.junit.Assert.*
import org.junit.Test

class TokenCountTest {
    @Test fun cachedInputIsShownSeparatelyFromInputAndOutput() {
        val usage = TurnTokens(total = 27_759, output = 255, exact = true,
            input = 240, cachedRead = 27_264, cachedWrite = 0)
        assertEquals("입력 240 · 출력 255 토큰", tokenSummary(usage))
        assertEquals("캐시 읽기 2.7만", tokenCacheSummary(usage))
    }

    @Test fun absentBreakdownIsNotInferredFromTotal() {
        val usage = TurnTokens(total = 27_759, output = null, exact = true)
        assertEquals("처리 합계 2.8만 토큰", tokenSummary(usage))
        assertEquals("", tokenCacheSummary(usage))
        assertEquals("출력 255 토큰", tokenSummary(usage.copy(output = 255)))
    }

    @Test fun zeroUsageAndCacheWritesRemainDistinct() {
        val usage = TurnTokens(total = 100, input = 0, output = 0, exact = true, cachedWrite = 100)
        assertEquals("입력 0 · 출력 0 토큰", tokenSummary(usage))
        assertEquals("캐시 쓰기 100", tokenCacheSummary(usage))
    }

    @Test fun countsReadInKoreanUnits() {
        assertEquals("0", tokenCount(0))
        assertEquals("4,700", tokenCount(4_700))
        assertEquals("4만", tokenCount(40_000))
        assertEquals("4.7만", tokenCount(47_000))
        assertEquals("82만", tokenCount(818_553))
        assertEquals("1,130만", tokenCount(11_304_294))
        assertEquals("1.2억", tokenCount(123_000_000))
    }
}
