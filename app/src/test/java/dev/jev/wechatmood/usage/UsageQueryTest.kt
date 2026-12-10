package dev.jev.wechatmood.usage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

class UsageQueryTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private val today = LocalDate.of(2026, 5, 20)
    private val month = YearMonth.of(2026, 5)
    private fun query(period: UsagePeriod, day: LocalDate = today) =
        UsageQuery(period, day, month, today, zone, UsageFilter())

    private fun at(y: Int, m: Int, d: Int, h: Int = 0) =
        java.time.LocalDateTime.of(y, m, d, h, 0).atZone(zone).toInstant().toEpochMilli()

    @Test fun `period windows are half open and timezone aware`() {
        assertEquals(at(2026, 5, 20), query(UsagePeriod.TODAY).start)
        assertEquals(at(2026, 5, 21), query(UsagePeriod.TODAY).end)
        assertEquals(at(2026, 5, 14), query(UsagePeriod.WEEK).start)
        assertEquals(0L, query(UsagePeriod.ALL).start)
        assertEquals(at(2026, 5, 8), query(UsagePeriod.DATE, LocalDate.of(2026, 5, 8)).start)
        assertEquals(at(2026, 5, 9), query(UsagePeriod.DATE, LocalDate.of(2026, 5, 8)).end)
    }

    @Test fun `today trend uses six four hour bins that cover the whole day`() {
        val bins = query(UsagePeriod.TODAY).trendBins(null)
        assertEquals(6, bins.size)
        assertEquals(at(2026, 5, 20), bins.first().start)
        assertEquals(at(2026, 5, 21), bins.last().end)
        assertEquals("00", bins.first().label)
        assertEquals("20", bins.last().label)
    }

    @Test fun `month calendar has one bin per day of the selected month`() {
        val bins = query(UsagePeriod.TODAY).monthBins()
        assertEquals(31, bins.size)
        assertEquals("1", bins.first().label)
        assertEquals("2026-05-01", bins.first().title)
        assertTrue(bins.zipWithNext().all { (a, b) -> a.end == b.start })
    }

    @Test fun `all period trend starts at the oldest recorded event`() {
        val oldest = at(2026, 5, 17)
        val bins = query(UsagePeriod.ALL).trendBins(oldest)
        assertEquals(at(2026, 5, 17), bins.first().start)
        assertEquals(at(2026, 5, 21), bins.last().end)
        assertTrue(bins.size in 1..7)
    }

    @Test fun `filter rejects nothing when every facet is null`() {
        assertEquals(" WHERE at_ms >= ? AND at_ms < ?", UsageSql.where(UsageFilter()))
        assertEquals(
            " WHERE at_ms >= ? AND at_ms < ? AND kind = ? AND chat_key = ? AND action = ?",
            UsageSql.where(UsageFilter(ChatKind.GROUP, "book.abc", "帮我回")))
        assertEquals(5, UsageSql.args(1L, 2L, UsageFilter(ChatKind.GROUP, "book.abc", "帮我回")).size)
        assertEquals("1", UsageSql.args(1L, 2L, UsageFilter())[0])
    }
}
