package dev.jev.wechatmood.report

import dev.jev.wechatmood.hook.MessageMetadata
import dev.jev.wechatmood.reply.ReplyHttpClient
import dev.jev.wechatmood.reply.ReplyMessage
import dev.jev.wechatmood.reply.ReplySettings
import dev.jev.wechatmood.usage.UsageScope
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.StringWriter
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

class ReportStatisticsTest {
    private val utc = ZoneId.of("UTC")
    private fun time(value: String) = Instant.parse(value).toEpochMilli()
    private fun message(id: Long, at: String, self: Boolean) = ReplyMessage(id, if (self) "我" else "对方", time(at), "消息$id")
    private fun stats(messages: List<ReplyMessage>, zone: ZoneId = utc, group: Boolean = false) =
        ReportStatistics.fromMessages(messages, group, zone)

    @Test fun calendarAverageIncludesSilentDaysAndSessionsUseThirtyMinuteGaps() {
        val messages = listOf(
            message(1, "2026-12-01T23:50:00Z", true), message(2, "2026-12-02T00:00:00Z", false),
            message(3, "2026-12-02T00:10:00Z", true), message(4, "2026-12-02T00:40:00Z", false),
            message(5, "2026-12-02T01:11:00Z", false), message(6, "2026-12-04T10:00:00Z", true),
            message(7, "2026-12-04T10:02:00Z", true), message(8, "2026-12-04T10:07:00Z", false))
        val result = stats(messages.shuffled(java.util.Random(42)))
        assertEquals(8, result.total)
        assertEquals(4, result.self); assertEquals(4, result.other)
        assertEquals(4L, result.calendarDays)
        assertEquals(2.0, result.dailyAverage!!, 0.0)
        assertEquals(50 * 60_000L, result.longestConversationMillis)
        assertEquals(4, result.longestConversationMessages)
        // 5, 10, 10, 30 minutes; same-sender bursts and the multi-day gap are excluded.
        assertEquals(4, result.replySamples)
        assertEquals(10 * 60_000.0, result.replyMedianMillis!!, 0.0)
        assertEquals(time("2026-12-01T23:50:00Z"), result.firstAt)
        assertEquals(time("2026-12-04T10:07:00Z"), result.lastAt)
        assertEquals(listOf(3, 1, 3, 1), listOf(result.hourly[0], result.hourly[1], result.hourly[10], result.hourly[23]))
        assertEquals(8, result.hourly.sum())
        assertEquals(14, result.daily.size)
        assertEquals(LocalDate.parse("2026-11-21"), result.daily.first().date)
        assertEquals(listOf(1, 4, 0, 3), result.daily.takeLast(4).map { it.count })
    }

    @Test fun responseMedianHandlesOddEvenAndSimultaneousRepliesWithoutRounding() {
        val base = time("2026-12-01T08:00:00Z")
        val minutes = listOf(0L, 1L, 3L, 12L, 22L)
        val messages = minutes.mapIndexed { index, minute -> ReplyMessage(index + 1L, if (index % 2 == 0) "我" else "对方", base + minute * 60_000, "消息") }
        assertEquals(2 * 60_000.0, stats(messages.take(4)).replyMedianMillis!!, 0.0)
        assertEquals(5.5 * 60_000, stats(messages).replyMedianMillis!!, 0.0)
        val simultaneous = stats(listOf(messages[0], messages[1].copy(time = base)))
        assertEquals(0.0, simultaneous.replyMedianMillis!!, 0.0)
        assertEquals(0L, simultaneous.longestConversationMillis)
        assertEquals(2, simultaneous.longestConversationMessages)
    }

    @Test fun emptyUnknownTimeAndOneSidedChatsKeepUnavailableMetricsNull() {
        val empty = stats(emptyList())
        assertEquals(0, empty.total)
        assertNull(empty.dailyAverage); assertNull(empty.firstAt); assertNull(empty.lastAt)
        assertNull(empty.replyMedianMillis); assertNull(empty.longestConversationMillis)
        assertEquals(List(24) { 0 }, empty.hourly)
        assertTrue(empty.daily.isEmpty())
        val unknown = stats(listOf(ReplyMessage(1, "我", 0, "没时间"), ReplyMessage(2, "对方", -1, "没时间")))
        assertEquals(2, unknown.total); assertEquals(0, unknown.timestamped)
        assertNull(unknown.dailyAverage); assertNull(unknown.replyMedianMillis)
        val oneSided = stats(listOf(message(1, "2026-12-01T08:00:00Z", true), message(2, "2026-12-01T08:01:00Z", true)))
        assertNull(oneSided.replyMedianMillis); assertNull(oneSided.longestConversationMillis)
    }

    @Test fun unknownSenderBreaksResponseAndConversationChains() {
        val accumulator = ReportStatistics.Accumulator(utc)
        accumulator.addDescending(time("2026-12-01T08:02:00Z"), 0)
        accumulator.addDescending(time("2026-12-01T08:01:00Z"), -1)
        accumulator.addDescending(time("2026-12-01T08:00:00Z"), 1)
        val result = accumulator.finish()
        assertEquals(3, result.total); assertEquals(1, result.self); assertEquals(1, result.other); assertEquals(1, result.unknownSender)
        assertEquals(3, result.timestamped)
        assertNull(result.replyMedianMillis); assertNull(result.longestConversationMillis)
    }

    @Test fun groupChatsDoNotTreatDifferentMembersAsOneReplyPartner() {
        val messages = listOf(message(1, "2026-12-01T08:00:00Z", true), message(2, "2026-12-01T08:01:00Z", false),
            message(3, "2026-12-01T08:02:00Z", false).copy(speaker = "另一个群成员"))
        val result = stats(messages, group = true)
        assertEquals(1, result.self); assertEquals(2, result.other)
        assertEquals(0, result.replySamples); assertNull(result.replyMedianMillis)
    }

    @Test fun localDatesAndDaylightSavingUseCalendarDaysRatherThanTwentyFourHourBuckets() {
        val messages = listOf(message(1, "2026-03-08T05:30:00Z", true), message(2, "2026-03-09T04:30:00Z", false))
        val result = stats(messages, ZoneId.of("America/New_York"))
        assertEquals(2L, result.calendarDays)
        assertEquals(1.0, result.dailyAverage!!, 0.0)
        assertEquals(2, result.hourly[0])
        assertEquals(listOf(1, 1), result.daily.takeLast(2).map { it.count })
        val midnight = stats(listOf(message(1, "2026-12-01T23:59:00Z", true), message(2, "2026-12-02T00:01:00Z", false)), ZoneId.of("Asia/Shanghai"))
        assertEquals(1L, midnight.calendarDays)
        assertEquals(LocalDate.parse("2026-12-02"), midnight.daily.last().date)
        assertEquals(1, midnight.hourly[7]); assertEquals(1, midnight.hourly[8])
    }

    @Test fun fourteenDayWindowEndsAtLatestRecordAndDoesNotIncludeOlderCounts() {
        val result = stats(listOf(message(1, "2026-12-01T08:00:00Z", true), message(2, "2026-12-20T08:00:00Z", false)))
        assertEquals(2, result.total)
        assertEquals(20L, result.calendarDays)
        assertEquals(.1, result.dailyAverage!!, 0.0)
        assertEquals(LocalDate.parse("2026-12-07"), result.daily.first().date)
        assertEquals(1, result.daily.sumOf { it.count })
        assertEquals(1, result.daily.last().count)
        assertNull(result.replyMedianMillis)
    }

    @Test fun dailySenderCountsKeepUnknownSendersAndSilentDays() {
        val accumulator = ReportStatistics.Accumulator(utc)
        accumulator.addDescending(time("2026-12-04T23:00:00Z"), 0)
        accumulator.addDescending(time("2026-12-04T22:00:00Z"), 1)
        accumulator.addDescending(time("2026-12-04T21:00:00Z"), -1)
        accumulator.addDescending(time("2026-12-01T08:00:00Z"), 1)
        accumulator.addDescending(0, 1)
        val result = accumulator.finish()
        assertEquals(5, result.total)
        assertEquals(3, result.self)
        assertEquals(ReportDayCount(LocalDate.parse("2026-12-04"), 3, 1, 1, 1), result.daily.last())
        assertEquals(ReportDayCount(LocalDate.parse("2026-12-03"), 0, 0, 0, 0), result.daily[12])
        assertEquals(2, result.daily.sumOf { it.self!! })
        assertEquals(1, result.daily.sumOf { it.other!! })
        assertEquals(1, result.daily.sumOf { it.unknownSender!! })
        assertEquals(result, ReportStatistics.fromJson(JSONObject(result.toJson().toString())))
    }

    @Test fun oldDailyTotalsRemainUnknownAndInconsistentDailySplitsAreRejected() {
        val result = stats(listOf(message(1, "2026-12-01T08:00:00Z", true), message(2, "2026-12-01T08:01:00Z", false)))
        val old = result.toJson()
        val days = old.getJSONArray("daily")
        for (index in 0 until days.length()) for (key in listOf("self", "other", "unknown_sender")) days.getJSONObject(index).remove(key)
        assertTrue(ReportStatistics.fromJson(old).daily.all { it.self == null && it.other == null && it.unknownSender == null })
        for (edit in listOf<(JSONObject) -> Unit>(
            { it.put("self", -1) }, { it.put("other", 9) }, { it.remove("unknown_sender") })) {
            val bad = result.toJson()
            edit(bad.getJSONArray("daily").getJSONObject(13))
            assertThrows(IllegalArgumentException::class.java) { ReportStatistics.fromJson(bad) }
        }
    }

    @Test fun databaseStatisticsIncludeMediaAndSurviveSnapshotAndOfflineShortReport() = runBlocking {
        val talker = "friend"
        val start = time("2026-12-01T08:00:00Z")
        val rows = (1L..8L).map { id -> MessageMetadata(if (id % 2L == 0L) 47 else 1, (id % 2).toInt(),
            if (id % 2L == 0L) "PRIVATE_MEDIA" else "消息$id", talker, id, start + id * 60_000) }
        val sample = withReportHistory(talker, rows) { history, _ -> history.read(ReportRange.custom("4")!!) }
        assertEquals(8, sample.available)
        assertEquals(listOf(5L, 7L), sample.messages.map { it.id })
        val original = checkNotNull(sample.statistics)
        assertEquals("database", original.source)
        assertEquals(4, original.total); assertEquals(2, original.self); assertEquals(2, original.other)
        assertEquals(2, original.daily.last().self)
        assertEquals(2, original.daily.last().other)
        assertEquals(start + 5 * 60_000, original.firstAt)
        assertEquals(start + 8 * 60_000, original.lastAt)
        val encoded = StringWriter().also(ReportInput(sample, UsageScope.unknown)::writeTo).toString()
        assertFalse(encoded.contains("PRIVATE_MEDIA"))
        val restored = ReportInput.readFrom(encoded.reader().buffered()).sample
        assertEquals(original, restored.statistics)
        val noNetwork = ReplyHttpClient(Call.Factory { error("local statistics made an HTTP call") })
        val result = ReportAnalyzer.analyze(restored, "朋友", ReplySettings.empty(), noNetwork)
        assertEquals(2, result.count)
        assertEquals(4, result.toJson().getJSONObject("local_statistics").getInt("total"))
        assertTrue(ReportHtml.render(result).contains("总消息数"))
        assertTrue(ReportHtml.render(result).contains("关系类型：尚未判定"))
    }

    @Test fun statisticsJsonRoundTripFreezesTimezoneAndRejectsInconsistentCounts() {
        val result = stats(listOf(message(1, "2026-12-01T23:59:00Z", true), message(2, "2026-12-02T00:01:00Z", false)), ZoneId.of("Asia/Shanghai"))
        assertEquals(result, ReportStatistics.fromJson(JSONObject(result.toJson().toString())))
        for (edit in listOf<(JSONObject) -> Unit>(
            { it.put("self", 99) }, { it.put("total", -1) }, { it.getJSONArray("hourly").put(0, 200) },
            { it.put("reply_median_ms", -1) }, { it.put("calendar_days", 2) },
            { it.getJSONArray("daily").getJSONObject(0).put("date", "2020-01-01") })) {
            assertThrows(IllegalArgumentException::class.java) { ReportStatistics.fromJson(result.toJson().also(edit)) }
        }
    }
}
