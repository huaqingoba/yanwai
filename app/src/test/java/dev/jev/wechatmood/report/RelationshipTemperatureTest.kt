package dev.jev.wechatmood.report

import dev.jev.wechatmood.hook.MessageMetadata
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

class RelationshipTemperatureTest {
    @get:Rule val temp = TemporaryFolder()
    private val today = LocalDate.parse("2026-12-16")
    private val zone = ZoneId.of("UTC")
    private val periods = TemperaturePeriods(today, zone)
    private val talker = "friend"
    private val account = "a".repeat(64)

    private fun rows(baselineActive: Int, baselinePerDay: Int, recentActive: Int, recentPerDay: Int): List<MessageMetadata> {
        val result = mutableListOf<MessageMetadata>()
        var id = 1L
        fun add(date: LocalDate, sender: Int, minute: Int) {
            val at = date.atTime(8, minute).atZone(zone).toInstant().toEpochMilli()
            result += MessageMetadata(1, sender, "PRIVATE-CHAT-BODY-$id", talker, id++, at)
        }
        add(periods.baseline.start.minusDays(1), 1, 0)
        for (dayIndex in 0 until periods.baseline.days) {
            if (dayIndex >= baselineActive) continue
            repeat(baselinePerDay) { index -> add(periods.baseline.start.plusDays(dayIndex.toLong()), index % 2, index * 5) }
        }
        for (dayIndex in 0 until periods.recent.days) {
            if (dayIndex >= recentActive) continue
            repeat(recentPerDay) { index -> add(periods.recent.start.plusDays(dayIndex.toLong()), index % 2, index * 5) }
        }
        return result.sortedWith(compareByDescending<MessageMetadata> { it.createdAt }.thenByDescending { it.messageId })
    }

    private fun snapshot(rows: List<MessageMetadata>, through: Long = rows.maxOf { it.messageId }): TemperatureSnapshot {
        val history = TemperatureHistory(account, talker, rows.size, through) { sql, args, visit ->
            assertEquals(TemperatureHistory.ROWS_SQL, sql)
            assertFalse(sql.contains("SELECT content", ignoreCase = true))
            assertFalse(sql.contains("CASE WHEN type = 34 THEN imgPath", ignoreCase = true))
            assertArrayEquals(arrayOf(talker, through.toString()), args)
            rows.sortedWith(compareByDescending<MessageMetadata> { it.createdAt }.thenByDescending { it.messageId }).forEach(visit)
        }
        return history.read(periods)
    }

    @Test fun windowsAreHalfOpenAndFreezeCalendarBoundariesAndLocalZone() {
        val value = TemperaturePeriods(LocalDate.parse("2026-03-22"), ZoneId.of("America/New_York"))
        assertEquals(LocalDate.parse("2026-02-01"), value.baseline.start)
        assertEquals(LocalDate.parse("2026-03-01"), value.baseline.end)
        assertEquals(28, value.baseline.days)
        assertEquals(LocalDate.parse("2026-03-08"), value.recent.start)
        assertEquals(LocalDate.parse("2026-03-22"), value.recent.end)
        assertTrue(value.baseline.end.isBefore(value.recent.start))
        assertTrue(value.baseline.endAt <= value.recent.startAt)
        assertFalse(value.baseline.contains(value.baseline.endAt))
        assertTrue(value.recent.contains(value.recent.startAt))
        assertNotEquals(value.recent.days * 24L * 60L * 60L * 1000L, value.recent.endAt - value.recent.startAt)
        val earlyMonth = TemperaturePeriods(LocalDate.parse("2026-12-10"), zone)
        assertEquals(LocalDate.parse("2026-11-01"), earlyMonth.baseline.start)
        assertEquals(LocalDate.parse("2026-11-26"), earlyMonth.baseline.end)
        assertEquals("上个月（去除重叠日期）", earlyMonth.baselineLabel)
        assertEquals(earlyMonth.baseline.end, earlyMonth.recent.start)
    }

    @Test fun warmingStableCoolingAndMixedUseOnlyDisclosedInteractionThresholds() {
        val warming = snapshot(rows(baselineActive = 10, baselinePerDay = 2, recentActive = 14, recentPerDay = 4))
        assertEquals(TemperatureTrend.WARMING, RelationshipTemperature.compare(warming).trend)
        val stable = snapshot(rows(baselineActive = 15, baselinePerDay = 4, recentActive = 7, recentPerDay = 4))
        assertEquals(TemperatureTrend.STABLE, RelationshipTemperature.compare(stable).trend)
        val cooling = snapshot(rows(baselineActive = periods.baseline.days, baselinePerDay = 4,
            recentActive = 7, recentPerDay = 4))
        assertEquals(TemperatureTrend.COOLING, RelationshipTemperature.compare(cooling).trend)
        val mixedBase = snapshot(rows(baselineActive = 10, baselinePerDay = 2, recentActive = 6, recentPerDay = 4))
        val mixed = mixedBase.copy(recent = mixedBase.recent.copy(statistics = mixedBase.recent.statistics.copy(
            longestConversationMillis = mixedBase.baseline.statistics.longestConversationMillis)))
        assertEquals(TemperatureTrend.MIXED, RelationshipTemperature.compare(mixed).trend)
        assertEquals(listOf("daily", "mutual", "conversation", "reply"),
            RelationshipTemperature.compare(warming).metrics.map { it.key })
    }

    @Test fun unknownSenderAndReducedHistoricalCountsSuppressTrendClaims() {
        val rows = rows(10, 2, 14, 4)
        val current = snapshot(rows)
        val prior = snapshot(rows + MessageMetadata(1, 0, "OLDER", talker, rows.maxOf { it.messageId } + 1,
            periods.baseline.start.plusDays(4).atTime(8, 1).atZone(zone).toInstant().toEpochMilli()))
        val history = TemperatureHistoryCheck.compare(current, listOf(prior))
        assertTrue(history.reducedDates.isNotEmpty())
        val reduced = RelationshipTemperature.compare(current, history)
        assertEquals(TemperatureTrend.INSUFFICIENT, reduced.trend)
        assertTrue(reduced.reasons.any { it.contains("减少") })

        val unknown = rows + MessageMetadata(1, 2, "UNKNOWN", talker, rows.maxOf { it.messageId } + 1,
            periods.recent.start.plusDays(2).atTime(12, 0).atZone(zone).toInstant().toEpochMilli())
        val unknownComparison = RelationshipTemperature.compare(snapshot(unknown))
        assertEquals(TemperatureTrend.INSUFFICIENT, unknownComparison.trend)
        assertTrue(unknownComparison.reasons.any { it.contains("无法确认发言归属") })
    }

    @Test fun minimumSamplesAndCoverageAreExplicitlyRequired() {
        val small = snapshot(rows(baselineActive = 2, baselinePerDay = 2, recentActive = 2, recentPerDay = 2))
        val comparison = RelationshipTemperature.compare(small)
        assertEquals(TemperatureTrend.INSUFFICIENT, comparison.trend)
        assertTrue(comparison.reasons.any { it.contains("至少需要 20 条") })
        assertTrue(comparison.reasons.any { it.contains("至少需要 3 天") })
        val shortHistory = snapshot(rows(10, 2, 14, 4).filterNot {
            Instant.ofEpochMilli(it.createdAt).atZone(zone).toLocalDate() <= periods.baseline.start
        })
        assertTrue(RelationshipTemperature.compare(shortHistory).reasons.any { it.contains("起点") })
    }

    @Test fun snapshotRoundTripsAndSavedLocalCardContainsNoMessageBodies() {
        val value = snapshot(rows(10, 2, 14, 4))
        assertEquals(value, TemperatureSnapshot.read(JSONObject(value.toJson().toString())))
        val comparison = RelationshipTemperature.compare(value)
        val report = TemperatureReport(value, comparison, "小林", 1_797_000_000_000L, TemperatureHistoryCheck(2))
        val encoded = report.toJson().toString()
        assertFalse(encoded.contains("PRIVATE-CHAT-BODY"))
        val hash = dev.jev.wechatmood.core.AnalysisCacheKey.digest(talker)
        val id = ReportStore.receive(temp.root, hash, encoded)
        val stored = ReportStore.open(temp.root, id)
        assertTrue(stored.summary.contains("互动指标"))
        assertEquals(listOf(value), ReportStore.temperatureSnapshots(temp.root, talker, value.scope))
        val html = ReportStore.forDisplay(temp.root, id, false).second
        assertTrue(html.contains("关系温度计"))
        assertTrue(html.contains("双方发言日占比"))
        assertTrue(html.contains("connect-src 'none'"))
        assertTrue(html.contains("未调用模型"))
        assertFalse(html.contains("PRIVATE-CHAT-BODY"))
        assertFalse(html.contains("https://"))
        assertFalse(html.contains("body{background:#1e1f22"))
        assertTrue(ReportStore.forDisplay(temp.root, id, true).second.contains("body{background:#1e1f22"))
    }

    @Test fun temperatureSkinsShareOneCompleteDocumentAndTheReportSkinPreference() {
        val value = snapshot(rows(10, 2, 14, 4))
        val json = TemperatureReport(value, RelationshipTemperature.compare(value), "小林", 1_797_000_000_000L,
            TemperatureHistoryCheck(2)).toJson()
        json.getJSONObject("temperature_comparison").put("reasons", JSONArray().put("历史样本减少，暂缓判断。"))
        val hash = dev.jev.wechatmood.core.AnalysisCacheKey.digest(talker)
        val id = ReportStore.receive(temp.root, hash, json.toString())
        val settings = mutableMapOf<String, String>()
        val pages = ReportSkin.entries.associateWith { skin ->
            ReportSkinSettings.save(skin) { key, selected -> settings[key] = selected }
            val selected = ReportSkinSettings.load(settings::get)
            assertEquals(skin, selected)
            ReportStore.forDisplay(temp.root, id, dark = false, skin = selected).second
        }
        fun content(html: String) = html.substringAfter("</head>").substringAfter('>').substringBefore("</body>")
        assertEquals(content(pages.getValue(ReportSkin.CLASSIC)), content(pages.getValue(ReportSkin.WRAPPED)))
        val classic = pages.getValue(ReportSkin.CLASSIC)
        val wrapped = pages.getValue(ReportSkin.WRAPPED)
        for (html in pages.values) {
            assertTrue(html.contains("<title>关系温度计 · 小林</title>"))
            for (section in listOf("比较窗口", "变化点", "暂缓判断的原因", "判定规则", "双方发言日占比", "历史样本减少，暂缓判断。", "未调用模型"))
                assertTrue(section, html.contains(section))
            assertTrue(html.endsWith("</body></html>"))
        }
        assertTrue(classic.contains("#f5f7f5"))
        assertTrue(wrapped.contains("--bg: #0a0a0f;"))
        assertTrue(wrapped.contains("linear-gradient(135deg, #a855f7, #ec4899)"))
        assertTrue(wrapped.contains("html, body, main.container { width: 100%; max-width: none; margin: 0; padding: 0; background: var(--bg); }"))
        assertTrue(wrapped.contains("border-radius: var(--radius); background: var(--surface);"))
        assertFalse(wrapped.contains("#f5f7f5") || wrapped.contains("background:#fff"))
        val safeArea = ReportWebSafeArea { null }.apply { applyInsets(120, 60) }
        assertTrue(safeArea.prepare(classic).contains("'classic'"))
        assertTrue(safeArea.prepare(wrapped).contains("'wrapped'"))
    }

    @Test fun tamperedSnapshotDatesAndDailySenderTotalsAreRejected() {
        val original = snapshot(rows(10, 2, 14, 4))
        val shifted = original.toJson().put("today", "2026-12-17")
        assertThrows(IllegalArgumentException::class.java) { TemperatureSnapshot.read(shifted) }
        val broken = original.toJson()
        val first = broken.getJSONObject("recent").getJSONArray("days").getJSONObject(0)
        first.put("self", first.getInt("self") + 1)
        assertThrows(IllegalArgumentException::class.java) { TemperatureSnapshot.read(broken) }
    }

    @Test fun comparisonActionIsWiredToTheChatReportPanelAndUsesItsScopedDrawerLifetime() {
        val panel = java.io.File("src/main/java/dev/jev/wechatmood/report/ReportPanel.kt").readText()
        val navigation = java.io.File("src/main/java/dev/jev/wechatmood/hook/ReplyDrawerReportNavigation.kt").readText()
        val action = java.io.File("src/main/java/dev/jev/wechatmood/report/TemperatureReportAction.kt").readText()
        assertTrue(panel.contains("比较互动变化 · 关系温度计"))
        assertTrue(panel.contains("onTemperature { busy ->"))
        assertTrue(navigation.contains("temperature::run"))
        assertTrue(navigation.contains("temperature.close()"))
        assertTrue(action.contains("TemperatureGeneration.create"))
        assertTrue(action.contains("if (visible()) ReportBridge.open(activity, pending)"))
    }
}
