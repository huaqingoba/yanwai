package dev.jev.wechatmood.report

import dev.jev.wechatmood.hook.MessageMetadata
import dev.jev.wechatmood.memory.MemoryFact
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.Instant
import java.time.ZoneId
import java.time.YearMonth

class WrappedHistoryTest {
    @get:Rule val temp = TemporaryFolder()
    private val zone = ZoneId.of("UTC")
    private val talker = "friend"
    private fun at(value: String) = Instant.parse(value).toEpochMilli()
    private fun row(id: Long, time: String, sender: Int, text: String, type: Int = 1) =
        MessageMetadata(type, sender, text, talker, id, at(time))

    private val rows = listOf(
        row(1, "2025-01-03T08:00:00Z", 1, "早安 🙂🙂"),
        row(2, "2025-01-03T08:10:00Z", 0, "好 [微笑]"),
        row(3, "2025-01-03T08:20:00Z", 1, "❤️"),
        row(4, "2025-06-12T19:00:00Z", 0, "<opaque-media>", type = 47),
        row(5, "2025-12-31T23:59:00Z", 1, "晚安")
    ).sortedWith(compareByDescending<MessageMetadata> { it.createdAt }.thenByDescending { it.messageId })

    private fun history() = WrappedHistory(talker, rows.size, rows.maxOf { it.messageId },
        { range -> rows.count { range.contains(it.createdAt) } },
        { range, visit -> rows.filter { range.contains(it.createdAt) }.forEach(visit) })

    @Test fun yearlyScanCountsEveryRetainedRowAndReusesLocalStatisticsAndEmojiParser() {
        val snapshot = history().read(WrappedTimeRange(2025, zone), includeOriginal = true)
        assertEquals(5, snapshot.statistics.total)
        assertEquals(3, snapshot.statistics.self)
        assertEquals(2, snapshot.statistics.other)
        assertEquals(12, snapshot.monthly.size)
        assertEquals(5, snapshot.monthly.sumOf { it.second })
        assertEquals(YearMonth.of(2025, 1) to 3, snapshot.monthly.first())
        assertEquals(YearMonth.of(2025, 6) to 1, snapshot.monthly[5])
        assertEquals(YearMonth.of(2025, 12) to 1, snapshot.monthly.last())
        assertEquals(3, snapshot.statistics.hourly[8])
        assertEquals(2, snapshot.mostUsedEmoji?.count)
        assertEquals("🙂", snapshot.mostUsedEmoji?.value)
        assertEquals("早安 🙂🙂", snapshot.mostUsedEmoji?.quote)
        assertEquals(20 * 60_000L, snapshot.statistics.longestConversationMillis)
        assertEquals(3, snapshot.statistics.longestConversationMessages)
        assertEquals(at("2025-01-03T08:00:00Z"), snapshot.statistics.firstAt)
        assertEquals(at("2025-12-31T23:59:00Z"), snapshot.statistics.lastAt)
        assertEquals(at("2025-12-31T23:59:00Z"), snapshot.latestMessage?.time)
    }

    @Test fun firstConfirmedTopicMustMatchASelectedSourceRowAndOriginalsAreOptIn() {
        val facts = listOf(
            MemoryFact("旅行", "想去旅行", "上海", "对方", 2, at("2025-01-03T08:10:00Z")),
            MemoryFact("不存在", "不对应本聊天", "", "对方", 99, at("2025-01-03T08:01:00Z"))
        )
        val candidates = WrappedTopics.candidates(facts, WrappedTimeRange(2025, zone))
        assertEquals(listOf(99L, 2L), candidates.map { it.sourceId })
        val without = history().read(WrappedTimeRange(2025, zone), candidates, includeOriginal = false)
        assertEquals("旅行", without.firstTopic?.topic)
        assertNull(without.firstTopic?.quote)
        assertNull(without.mostUsedEmoji?.quote)
        assertEquals(false, without.includeOriginal)
        val with = history().read(WrappedTimeRange(2025, zone), candidates, includeOriginal = true)
        assertEquals("好 [微笑]", with.firstTopic?.quote)
        assertEquals("早安 🙂🙂", with.mostUsedEmoji?.quote)
        assertEquals(true, with.includeOriginal)
    }

    @Test fun allHistoryAndWrappedRendererKeepRawTextLocalAndEscapeIt() {
        val snapshot = history().read(WrappedTimeRange(null, zone), includeOriginal = true)
        val report = WrappedReportData.create("小林 & 同学", 1_767_000_000_000L, snapshot)
        assertEquals(WrappedReportData.KIND, report.getString("report_kind"))
        assertEquals(5, report.getJSONObject("local_statistics").getInt("total"))
        val html = ReportRenderer.render(report, false, ReportSkin.CLASSIC)
        assertTrue(html.contains("小林 &amp; 同学"))
        assertTrue(html.contains("CHAT WRAPPED"))
        assertTrue(html.contains("早安 🙂🙂"))
        assertTrue(html.contains("只保存在本机"))
        assertFalse(html.contains("PRIVATE_MEDIA") || html.contains("https://") || html.contains("http://"))

        val noRaw = WrappedReportData.create("小林", 1_767_000_000_000L,
            history().read(WrappedTimeRange(2025, zone), includeOriginal = false))
        assertFalse(noRaw.getJSONObject("wrapped_emoji").has("quote"))
        val htmlWithoutOriginal = ReportRenderer.render(noRaw)
        assertFalse(htmlWithoutOriginal.contains("早安 🙂🙂"))
        assertTrue(htmlWithoutOriginal.contains("本卡片未保存聊天原文"))
        val malicious = JSONObject(report.toString()).put("contact", "<script>alert(1)</script>")
        assertFalse(ReportRenderer.render(malicious).contains("<script>alert"))
    }

    @Test fun wrappedReportIsSavedThroughTheExistingLocalReportStore() {
        val data = WrappedReportData.create("联系人", 1_767_000_000_000L,
            history().read(WrappedTimeRange(2025, zone)))
        val id = ReportStore.receive(temp.root, "a".repeat(64), data.toString())
        val stored = ReportStore.open(temp.root, id)
        assertTrue(stored.wrapped)
        assertEquals("2025 年", stored.range)
        assertTrue(stored.html.readText().contains("CHAT WRAPPED"))
        assertEquals(id, ReportStore.list(temp.root).single().id)
    }
}
