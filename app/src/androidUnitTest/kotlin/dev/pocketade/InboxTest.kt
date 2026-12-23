package dev.pocketade

import org.junit.Assert.*
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class InboxTest {
    private val seoul = ZoneId.of("Asia/Seoul")
    private fun at(y: Int, m: Int, d: Int, h: Int, min: Int = 0) = ZonedDateTime.of(y, m, d, h, min, 0, 0, seoul).toInstant().toEpochMilli()
    private fun entry(at: Long) = InboxEntry(InboxKind.Done, "t", "x", at)

    @Test fun newestFirstEvenWhenAnOlderResultArrivesLater() {
        val list = listOf(entry(300), entry(100)).adding(entry(200))
        assertEquals(listOf(300L, 200L, 100L), list.map { it.at })
    }

    @Test fun keepsOnlyTheNewestUpToTheLimit() {
        val full = (1..INBOX_LIMIT).map { entry(it.toLong()) }.sortedByDescending { it.at }
        val list = full.adding(entry(INBOX_LIMIT + 1L))
        assertEquals(INBOX_LIMIT, list.size)
        assertEquals(INBOX_LIMIT + 1L, list.first().at)
        assertEquals(2L, list.last().at)
    }

    @Test fun projectNameAndWhereItLives() {
        assertEquals("root" to "/tmp/pocket-inbox-ui", projectPlace("/tmp/pocket-inbox-ui/root"))
        assertEquals("app" to "/home/me/workspace", projectPlace("/home/me/workspace/app/"))
        assertEquals("srv" to "/", projectPlace("/srv"))
        assertEquals("/" to "", projectPlace("/"))
        assertNull(projectPlace(""))
    }

    @Test fun dayHeadingsAndClock() {
        val now = at(2026, 11, 17, 9)
        assertEquals("오늘", inboxDay(at(2026, 11, 17, 0, 1), now, seoul))
        assertEquals("어제", inboxDay(at(2026, 11, 16, 23, 59), now, seoul))
        assertEquals("11월 15일 (일)", inboxDay(at(2026, 11, 15, 12), now, seoul))
        assertEquals("2025년 12월 31일 (수)", inboxDay(at(2025, 12, 31, 12), now, seoul))
        assertEquals("오후 3:42", inboxClock(at(2026, 11, 17, 15, 42), seoul))
        assertEquals("오전 12:05", inboxClock(at(2026, 11, 17, 0, 5), seoul))
    }

    @Test fun conversationAge() {
        val now = at(2026, 11, 17, 9)
        fun age(ms: Long) = sessionAge(ms / 1000.0, now, seoul)
        assertEquals("", sessionAge(0.0, now, seoul))
        assertEquals("방금", age(now - 20_000))
        assertEquals("방금", age(now + 5_000)) // PC clock slightly ahead.
        assertEquals("12분 전", age(at(2026, 11, 17, 8, 48)))
        assertEquals("8시간 전", age(at(2026, 11, 17, 0, 30)))
        assertEquals("어제", age(at(2026, 11, 16, 23, 0)))
        assertEquals("4일 전", age(at(2026, 11, 13, 9)))
        assertEquals("11월 2일", age(at(2026, 11, 2, 9)))
        assertEquals("2025. 12. 31.", age(at(2025, 12, 31, 9)))
    }

    @Test fun agentTimes() {
        assertEquals(1765000000.5, epochSeconds(1765000000.5), 0.0)
        assertEquals(1765000000.0, epochSeconds(1765000000), 0.0)
        assertEquals(1765000000.0, epochSeconds("2025-12-06T05:46:40Z"), 0.001)
        assertEquals(1765000000.25, epochSeconds("2025-12-06T05:46:40.250000+00:00"), 0.001)
        assertEquals(0.0, epochSeconds("soon"), 0.0)
        assertEquals(0.0, epochSeconds(null), 0.0)
    }
}
