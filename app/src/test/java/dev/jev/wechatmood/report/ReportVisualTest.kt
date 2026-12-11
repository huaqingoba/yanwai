package dev.jev.wechatmood.report

import dev.jev.wechatmood.reply.ReplyHttpClient
import dev.jev.wechatmood.reply.ReplyMessage
import dev.jev.wechatmood.reply.ReplySettings
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class ReportVisualTest {
    private val messages = (1L..10L).map { id -> ReplyMessage(id, if (id % 2 == 1L) "我" else "对方",
        Instant.parse("2026-12-01T08:00:00Z").toEpochMilli() + id * 60_000, "一起吃饭$id") }
    private val sample = ReportSample("friend", ReportRange.fixed.last(), 10, messages)
    private fun claim(text: String) = JSONObject().put("text", text).put("evidence_ids", JSONArray(listOf("1", "2")))
    private fun score(value: Number) = JSONObject().put("score", value).put("basis", "双方都跟进了见面安排").put("evidence_ids", JSONArray(listOf("1", "2")))
    private fun findings() = JSONObject().put("initiative", score(45)).put("beloved", score(35)).put("cold", score(20))
        .put("symmetry", score(7.4).put("effective_samples", 1)).put("power", claim("轮流决定安排"))
        .put("attachment", JSONObject().put("type", "倾向寻求确认").put("basis", "双方询问彼此安排").put("evidence_ids", JSONArray(listOf("1", "2"))))
        .put("sternberg", JSONObject.NULL).put("danger", JSONArray().put(JSONObject().put("type", "反复追问")
            .put("basis", "请求暂停后继续追问").put("severity", "high").put("evidence_ids", JSONArray(listOf("1", "2")))))
        .put("summary", claim("愿意交流，也需要尊重彼此节奏。"))
        .put("relationship_type", claim("暧昧推进期"))
        .put("advice", JSONObject().put("diagnosis", claim("双方愿意确认时间")).put("stop", claim("停止反复追问"))
            .put("start", claim("确认一次具体安排")).put("red_line", claim("明确拒绝后停止推进")))
        .put("insufficient_reasons", JSONObject().put("sternberg", "缺少长期承诺的明确表态"))
    private fun envelope(data: JSONObject) = JSONObject().put("choices", JSONArray().put(JSONObject().put("finish_reason", "stop")
        .put("message", JSONObject().put("content", data.toString())))).toString()
    private fun report(raw: JSONObject = findings(), statistics: ReportStatistics? = ReportStatistics.fromMessages(messages, false, ZoneId.of("UTC"))) =
        ReportResult("friend", "示例联系人", messages.last().time, sample.range, 10, 10, "test-model",
            ReportAnalyzer.parse(envelope(raw), sample), statistics = statistics)

    @Test fun fourSectionsContainIngredientsStatisticsChartsAndFinalVerdictWithThreeActions() {
        val html = ReportHtml.render(report())
        for (id in listOf("composition", "data-panel", "trend-charts", "verdict")) assertEquals(id, 1, Regex("id=\"$id\"").findAll(html).count())
        for (text in listOf("关系成分表", "主动投入", "情感回馈", "45/100", "35/100", "20/100", "7.4/10", "依据：双方询问彼此安排", "证据 2 条",
            "总消息数", "日均消息数", "最长连续对话", "回复间隔（中位数）", "首条时间", "末条时间", "关系类型：暧昧推进期", "愿意交流，也需要尊重彼此节奏。", "红线提醒")) {
            assertTrue(text, html.contains(text))
        }
        assertEquals(3, Regex("data-advice=\"").findAll(html).count())
        assertTrue(html.indexOf("id=\"verdict\"") > html.indexOf("<h2>危险信号</h2>"))
        assertTrue(html.contains("border-bottom:2px dotted"))
    }

    @Test fun chartJsRendersThreeChartsWithFourteenDailySenderPairsAndTwentyFourHours() {
        val html = ReportHtml.render(report())
        val daily = html.substringAfter("id=\"daily-chart\"").substringBefore("</figure>")
        val hourly = html.substringAfter("id=\"hourly-chart\"").substringBefore("</figure>")
        assertEquals(14, Regex("<th scope=\"row\">").findAll(daily).count())
        assertEquals(24, Regex("<th scope=\"row\">").findAll(hourly).count())
        assertTrue(daily.contains("2026-12-01</th><td>5</td><td>5</td><td>0</td><td>10 条"))
        assertTrue(hourly.contains("08:00–08:59</th><td>10 条"))
        assertEquals(3, Regex("<canvas ").findAll(html).count())
        assertFalse(html.contains("<svg"))
        val payload = JSONObject(html.substringAfter("id=\"report-chart-data\" type=\"application/json\">").substringBefore("</script>"))
        assertEquals(14, payload.getJSONArray("days").length())
        assertEquals(5, payload.getJSONArray("selfDaily").getInt(13))
        assertEquals(5, payload.getJSONArray("otherDaily").getInt(13))
        assertEquals(24, payload.getJSONArray("hours").length())
        assertEquals(10, payload.getJSONArray("hours").getInt(8))
        assertEquals(listOf(5, 5, 0), (0..2).map { payload.getJSONArray("share").getInt(it) })
        for (type in listOf("line", "doughnut", "bar")) assertTrue(html.contains("type: '$type'"))
    }

    @Test fun lightDarkAndStandaloneReportsUseInlinePalettesWithoutNetworkResources() {
        val data = report().toJson()
        for (dark in listOf(false, true, null)) {
            val html = ReportHtml.render(data, dark)
            assertTrue(html.contains("--primary:") && html.contains("--accent:") && html.contains("--danger:") && html.contains("--neutral:"))
            for (unsafe in listOf("<link", "<iframe", "<image", "http://", "https://", "cdn.jsdelivr.net", "unpkg", "fonts.googleapis.com", "@import", "url(", "@font-face")) assertFalse(unsafe, html.contains(unsafe))
            assertTrue(html.contains("<script src=\"file:///android_asset/report/chart.umd.min.js\"></script>"))
            assertTrue(html.contains("connect-src 'none'"))
            assertTrue(html.contains("prefers-color-scheme: dark"))
        }
    }

    @Test fun modelTextIsEscapedAndNeverEntersExecutableScripts() {
        val unsafe = "</p><script>alert('x')</script> & 引用"
        val raw = findings().apply {
            getJSONObject("relationship_type").put("text", unsafe)
            getJSONObject("attachment").put("type", unsafe).put("basis", unsafe)
            getJSONObject("summary").put("text", unsafe)
        }
        val html = ReportHtml.render(report(raw))
        assertFalse(html.contains("<script>alert"))
        assertTrue(html.contains("&lt;script&gt;alert(&#39;x&#39;)&lt;/script&gt; &amp; 引用"))
        assertFalse(html.substringAfter("<script id=\"report-chart-data\"").contains("alert"))
    }

    @Test fun absentStatisticsAndUnknownVerdictStayExplicitForOldReports() {
        val raw = findings().apply { remove("relationship_type") }
        val old = report(raw, statistics = null).toJson().apply { remove("local_statistics") }
        val html = ReportHtml.render(old)
        assertTrue(html.contains("这份旧报告未记录本地统计"))
        assertTrue(html.contains("关系类型：尚未判定"))
        assertFalse(html.contains("<canvas"))
        assertFalse(html.contains("NaN") || html.contains("Infinity"))
    }

    @Test fun emptyStatisticsAndOneSidedCountsDoNotProduceInvalidChartsOrFakeReplies() {
        for (selected in listOf(emptyList(), messages.map { it.copy(speaker = "我") })) {
            val html = ReportHtml.render(report(statistics = ReportStatistics.fromMessages(selected, false, ZoneId.of("UTC"))))
            assertFalse(html.contains("NaN") || html.contains("Infinity"))
            assertTrue(html.contains("未观察到双方连续交谈"))
            if (selected.isEmpty()) assertTrue(html.contains("所选范围内没有消息，暂无占比"))
            else assertTrue(html.contains("我发 10 条（100%）"))
        }
    }

    @Test fun redLineReminderUsesEvidenceBackedAdviceOrDangerFallback() {
        for (danger in listOf(JSONArray(), JSONObject.NULL)) {
            val raw = findings().put("danger", danger)
            assertTrue(ReportHtml.render(report(raw)).contains("class=\"red-line\""))
            raw.put("advice", JSONObject.NULL)
            val html = ReportHtml.render(report(raw))
            assertTrue(html.contains("class=\"red-line\""))
            assertTrue(html.contains(if (danger == JSONObject.NULL) "本段证据不足，尚无法评估具体红线" else "本段消息未列出有证据支持的危险信号"))
        }
        val raw = findings().put("advice", JSONObject.NULL)
        val html = ReportHtml.render(report(raw))
        assertTrue(html.contains("class=\"red-line\""))
        assertTrue(html.contains("本段有 1 项有证据支持的危险信号"))
    }

    @Test fun verdictTakeawayUsesOneSentenceAndInsufficientReportsKeepAnExplicitRedLineReminder() {
        val raw = findings().apply { getJSONObject("summary").put("text", "双方愿意确认安排。需要留意后续行动。") }
        val html = ReportHtml.render(report(raw))
        val takeaway = html.substringAfter("class=\"verdict-takeaway\"").substringBefore("</div>")
        assertTrue(takeaway.contains("双方愿意确认安排。"))
        assertFalse(takeaway.contains("需要留意后续行动"))
        val short = ReportHtml.render(report().copy(insufficientReason = "本次只有 2 条可用消息。"))
        assertTrue(short.contains("关系类型：尚未判定"))
        assertTrue(short.contains("本次可用消息不足，尚无法评估具体红线"))
    }

    @Test fun disabledJavaScriptAndMissingChartAssetHaveVisibleSummariesAndOpenDataTables() {
        val html = ReportHtml.render(report())
        assertTrue(html.contains("role=\"status\">图表加载失败，已显示文字摘要</p>"))
        assertTrue(html.indexOf("id=\"chart-fallback-notice\"") < html.indexOf("id=\"data-panel\""))
        assertTrue(html.contains("最近 14 天日均 0.7 条，峰值 10 条，共 10 条"))
        assertTrue(html.contains("我发 5 条（50%），对方 5 条（50%）"))
        assertTrue(html.contains("最活跃：8 时，各 10 条"))
        assertEquals(3, Regex("class=\"chart-canvas\" hidden").findAll(html).count())
        assertEquals(3, Regex("class=\"chart-details\" open").findAll(html).count())
        assertEquals(3, Regex("class=\"chart-fallback\" id=").findAll(html).count())
        assertFalse(html.contains("class=\"chart-ready\""))
    }

    @Test fun legacyDailyTotalsStayReadableWithoutInventingSenderLines() {
        val data = report().toJson()
        val days = data.getJSONObject("local_statistics").getJSONArray("daily")
        for (index in 0 until days.length()) for (key in listOf("self", "other", "unknown_sender")) days.getJSONObject(index).remove(key)
        val html = ReportHtml.render(data)
        val payload = JSONObject(html.substringAfter("id=\"report-chart-data\" type=\"application/json\">").substringBefore("</script>"))
        assertFalse(payload.getBoolean("splitAvailable"))
        assertTrue(html.contains("旧报告未记录每日双方条数，当前显示每日总量表格"))
        assertTrue(html.contains("2026-12-01</th><td>未记录</td><td>未记录</td><td>未记录</td><td>10 条"))
    }

    @Test fun relationshipTypeNeedsRealEvidenceAndDecimalSymmetryKeepsItsPrecision() {
        val raw = findings().apply { getJSONObject("relationship_type").put("evidence_ids", JSONArray(listOf("999"))) }
        val result = report(raw)
        assertTrue(result.findings.isNull("relationship_type"))
        assertEquals(7.4, result.findings.getJSONObject("symmetry").getDouble("score"), 0.0)
        assertTrue(ReportHtml.render(result).contains("7.4/10"))
        val badPrecision = report(findings().apply { getJSONObject("symmetry").put("score", "7.45") })
        assertTrue(badPrecision.findings.isNull("symmetry"))
        assertTrue(badPrecision.findings.getJSONObject("insufficient_reasons").getString("symmetry").contains("最多一位小数"))
    }

    @Test fun modelCannotReplaceLocalStatisticsAndNoExtraRequestIsAdded() = runBlocking {
        MockWebServer().use { server ->
            val raw = findings().put("local_statistics", JSONObject().put("total", 999_999))
            server.enqueue(MockResponse().setBody(envelope(raw)))
            val settings = ReplySettings.fromInput(server.url("/v1").toString(), "test-key", "test-model")
            val result = ReportAnalyzer.analyze(sample, "示例联系人", settings, ReplyHttpClient(recordUsage = { _, _ -> }))
            assertEquals(1, server.requestCount)
            assertEquals(10, result.toJson().getJSONObject("local_statistics").getInt("total"))
            assertFalse(result.findings.has("local_statistics"))
            assertEquals("暧昧推进期", result.findings.getJSONObject("relationship_type").getString("text"))
            val request = JSONObject(server.takeRequest().body.readUtf8()).getJSONArray("messages").getJSONObject(0).getString("content")
            assertTrue(request.contains("relationship_type"))
            assertTrue(request.contains("统计数字"))
        }
    }
}
