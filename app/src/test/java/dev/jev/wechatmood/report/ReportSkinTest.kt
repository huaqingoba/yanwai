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
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Instant
import java.util.TimeZone

class ReportSkinTest {
    @get:Rule val temp = TemporaryFolder()
    private fun resource(name: String) = javaClass.getResource("/report/$name")!!.readText()
    private fun data() = JSONObject(resource("report-fixture.json"))
    private fun body(html: String) = html.substringAfter("<body>").substringBefore("<footer")
    private fun noNetwork(html: String) {
        for (forbidden in listOf("http://", "https://", "fonts.googleapis", "jsdelivr", "@import", "<link", "<iframe"))
            assertFalse(forbidden, html.contains(forbidden, ignoreCase = true))
    }

    @Test fun classicKeepsPreChangeLayoutAndThemesOutsideEvidenceInteraction() {
        val previous = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            for ((name, dark) in listOf("standalone" to null, "light" to false, "dark" to true)) {
                val golden = resource("classic-$name.html")
                val report = data()
                val html = ReportHtml.render(report, dark)
                val withoutInteraction = html.replace(ReportEvidenceHtml.css, "")
                    .replace(ReportEvidenceHtml.render(report), "")
                    .replace(Regex("""<span class="evidence-id"[^>]*>([^<]*)</span>""")) { it.groupValues[1] }
                assertEquals(name, golden, withoutInteraction)
                assertEquals(name, html, ReportRenderer.render(report, dark, ReportSkin.CLASSIC))
            }
        } finally { TimeZone.setDefault(previous) }
    }

    @Test fun wrappedRetainsTitleScoreIngredientsThreeCanvasesAndVerdictOffline() {
        val html = ReportHtmlWrapped.render(data())
        val visible = body(html)
        for (text in listOf("<h1 class=\"hero-title\">她不一样</h1>", "小林 &amp; 同学", "鉴定指数", "恋爱成分表", "关键数据",
            "数据可视化", "最终鉴定", "class=\"verdict-type\">暧昧推进期", "证据回查", "#9007199254740993")) assertTrue(text, visible.contains(text))
        assertEquals(3, Regex("class=\"score-card ").findAll(visible).count())
        assertEquals(7, Regex("class=\"ingredient-row\"").findAll(visible).count())
        assertEquals(3, Regex("<canvas ").findAll(visible).count())
        for (id in listOf("trendChart", "hourChart", "pieChart")) assertTrue(visible.contains("id=\"$id\""))
        noNetwork(html)
        assertTrue(html.contains("<script src=\"${ReportCharts.SCRIPT_URL}\"></script>"))
        assertTrue(html.contains("connect-src 'none'"))
        assertTrue(html.contains("Copyright (c) 2026 她不一样"))
    }

    @Test fun upstreamCssChangesOnlyTheSystemFontAndFullWidthPageShell() {
        val upstream = resource("wrapped-reference.css")
            .replace("'Inter', -apple-system, BlinkMacSystemFont, sans-serif", "-apple-system, \"Noto Sans CJK SC\", sans-serif")
            .replace("  .container { max-width: 960px; margin: 0 auto; padding: 48px 24px 80px; }",
                "  html, body, main.container { width: 100%; max-width: none; margin: 0; padding: 0; background: var(--bg); }\n" +
                    "  .report-content { width: 100%; max-width: 960px; margin: 0 auto; padding: 48px 24px 80px; }")
        val html = ReportHtmlWrapped.render(data())
        assertEquals(upstream.trim(), html.substringAfter("<style>").substringBefore("</style>").trim())
        assertTrue(html.contains("viewport-fit=cover"))
        assertTrue(html.contains("env(safe-area-inset-bottom)"))
        assertFalse(html.contains(".container { max-width: 960px;"))
        assertEquals(1, Regex("main\\.container \\{").findAll(html).count())
        assertEquals(1, Regex("\\.report-content \\{").findAll(html).count())
        assertFalse(html.contains(".container, .hero, .footer, canvas { max-width: 100%; }"))
    }

    @Test fun wrappedDocumentAndMainBackgroundHaveNoOuterGutters() {
        val html = ReportHtmlWrapped.render(data())
        // Resolve the relevant selectors in stylesheet order, including the upstream reset.
        fun styles(vararg selectors: String): Map<String, String> = buildMap {
            Regex("<style>([\\s\\S]*?)</style>").findAll(html).forEach { sheet ->
                val css = sheet.groupValues[1].replace(Regex("/\\*[\\s\\S]*?\\*/"), "")
                Regex("([^{}]+)\\{([^{}]*)}").findAll(css).forEach { rule ->
                    if (rule.groupValues[1].trim().split(',').any { it.trim() in selectors }) {
                        rule.groupValues[2].split(';').filter { ':' in it }.forEach {
                            put(it.substringBefore(':').trim(), it.substringAfter(':').trim())
                        }
                    }
                }
            }
        }
        for (selectors in listOf(arrayOf("*", "html"), arrayOf("*", "body"), arrayOf("*", ".container", "main.container"))) {
            val style = styles(*selectors)
            assertEquals(selectors.last(), "100%", style["width"])
            assertEquals(selectors.last(), "none", style["max-width"])
            assertEquals(selectors.last(), "0", style["margin"])
            assertEquals(selectors.last(), "0", style["padding"])
            assertEquals(selectors.last(), "var(--bg)", style["background"])
        }
        assertTrue(html.contains("--bg: #0a0a0f;"))
        assertFalse(html.contains("env(safe-area-inset-left)") || html.contains("env(safe-area-inset-right)"))
    }

    @Test fun wrappedReadingInsetsLiveInsideTheFullWidthMain() {
        val html = ReportHtmlWrapped.render(data())
        assertTrue(html.contains("<main class=\"container\">\n<div class=\"report-content\">"))
        assertTrue(html.contains("</div>\n</main>"))
        val rule = Regex("\\.report-content \\{([^}]+)}").find(html)!!.groupValues[1]
        assertTrue(rule.contains("padding: 48px 24px 80px"))
        assertTrue(rule.contains("max-width: 960px"))
        assertTrue(html.contains("calc(80px + env(safe-area-inset-top))"))
        assertTrue(html.contains("calc(32px + env(safe-area-inset-bottom))"))
    }

    @Test fun mappingPreservesIndependentScoresAndNormalizesOnlyTenPointDimensions() {
        val visible = body(ReportHtmlWrapped.render(data()))
        for (value in listOf("64", "72", "13")) assertTrue(visible.contains("class=\"score-value\">$value</div>"))
        for ((label, width) in listOf("🔥 主动投入" to 64, "💜 被爱成分" to 72, "🧊 冷淡成分" to 13,
            "互动对称性" to 74, "激情" to 60, "亲密" to 80, "承诺" to 40)) {
            val row = visible.substringAfter("class=\"ingredient-name\">$label</span>").substringBefore("class=\"ingredient-row\"")
            assertTrue(label, row.contains("width:$width%"))
            assertTrue(label, row.contains("$width%</span>"))
        }
        assertTrue(visible.contains("7.4<span"))
        assertTrue(visible.contains("有效样本 1 轮"))
        assertTrue(visible.contains("class=\"stat-meta\">危险信号</div>"))
        assertTrue(visible.contains("class=\"stat-main\">1</div>"))
    }

    @Test fun absentFindingsAndStatisticsNeverRenderZeroCardsOrEmptySections() {
        for (missing in listOf(JSONObject(), JSONObject().put("insufficient_reasons", JSONObject()).put("local_statistics", JSONObject.NULL))) {
            val html = ReportHtmlWrapped.render(missing)
            val visible = body(html)
            assertTrue(visible.contains("她不一样"))
            assertFalse(visible.contains("<section"))
            assertFalse(visible.contains("1970") || visible.contains("生成于"))
            for (absent in listOf("<canvas", "class=\"score-card", "class=\"ingredient-row", "class=\"stat-card", "0%", "NaN", "Infinity"))
                assertFalse(absent, visible.contains(absent))
            assertFalse(html.contains("<script src="))
            noNetwork(html)
        }
    }

    @Test fun missingIndividualFieldsRemoveOnlyTheirCardsAndNeverInventUnsupportedBlocks() {
        val data = data().put("beloved", JSONObject.NULL).put("cold", JSONObject.NULL).put("symmetry", JSONObject.NULL)
            .put("danger", JSONObject.NULL).put("advice", JSONObject.NULL).put("power", JSONObject.NULL).put("attachment", JSONObject.NULL)
        data.getJSONObject("sternberg").put("commitment", JSONObject.NULL).put("type", JSONObject.NULL)
        val visible = body(ReportHtmlWrapped.render(data))
        assertEquals(1, Regex("class=\"score-card ").findAll(visible).count())
        assertEquals(3, Regex("class=\"ingredient-row\"").findAll(visible).count())
        assertEquals(2, Regex("class=\"sternberg-row\"").findAll(visible).count())
        for (absent in listOf("Gottman", "祖师爷", "语言模式", "人格深度画像", "关系阶段定位", "人格与依恋分析", "推进路线图",
            "立即停止", "⚠️ 危险预警", "情感投入不对称", "先说晚安", "轰炸次数", "回速差距", "平均回复间隔")) assertFalse(absent, visible.contains(absent))
    }

    @Test fun realZeroScoresAndExplicitEmptyDangerStayDistinctFromMissingValues() {
        val report = data().put("beloved", JSONObject.NULL).put("danger", JSONArray())
        report.getJSONObject("initiative").put("score", 0)
        val visible = body(ReportHtmlWrapped.render(report))
        assertTrue(visible.contains("class=\"score-value\">0</div>"))
        assertTrue(visible.contains("本次鉴定未发现明显危险信号"))
        assertEquals(2, Regex("class=\"score-card ").findAll(visible).count())
        assertFalse(body(ReportHtmlWrapped.render(report.put("danger", JSONObject.NULL))).contains("本次鉴定未发现明显危险信号"))
    }

    @Test fun invalidScoresAndStatisticsAreNotCoercedIntoZero() {
        val report = data().put("local_statistics", JSONObject().put("total", 0))
        report.getJSONObject("initiative").put("score", "64")
        report.getJSONObject("beloved").put("score", -1)
        report.getJSONObject("cold").put("score", 101)
        val html = body(ReportHtmlWrapped.render(report))
        assertFalse(html.contains("class=\"score-card "))
        assertFalse(html.contains("<canvas"))
        assertFalse(html.contains("NaN") || html.contains("Infinity"))
    }

    @Test fun insufficientReportShowsItsActualReasonWithoutMakingUpAVerdict() {
        val report = JSONObject().put("contact", "小林").put("created_at", 1000)
            .put("insufficient_reason", "本次只有 3 条可用消息，关系分析至少需要 10 条。")
        val visible = body(ReportHtmlWrapped.render(report))
        assertTrue(visible.contains("本次只有 3 条可用消息"))
        assertFalse(visible.contains("class=\"verdict-type\""))
        assertFalse(visible.contains("class=\"score-card "))
    }

    @Test fun sharedChartPayloadKeepsTotalsUnknownSendersAndOriginalVisualConfiguration() {
        val html = ReportHtmlWrapped.render(data())
        val payload = JSONObject(html.substringAfter("id=\"report-chart-data\" type=\"application/json\">").substringBefore("</script>"))
        assertEquals(14, payload.getJSONArray("days").length())
        assertEquals(10, payload.getJSONArray("dailyTotals").getInt(13))
        assertEquals(24, payload.getJSONArray("hours").length())
        assertEquals(listOf(5, 4, 1), (0..2).map { payload.getJSONArray("share").getInt(it) })
        for (style in listOf("tension: 0.4", "pointRadius: 0", "borderRadius: 3", "cutout: '65%'",
            "backgroundColor: '#18181f'", "padding: 12", "boxWidth: 10")) assertTrue(style, html.contains(style))
        assertTrue(html.contains("消息趋势（最近14天）"))
        assertTrue(html.contains("未区分发送方 1 条（10%）"))
        assertFalse(html.contains("最近60天"))
    }

    @Test fun unknownTimesKeepOnlyTheSenderCanvasAndNeverInventDailyActivity() {
        val stats = ReportStatistics.Accumulator().apply { addDescending(0, 1); addDescending(0, 0) }.finish()
        val report = data().put("local_statistics", stats.toJson())
        val visible = body(ReportHtmlWrapped.render(report))
        assertEquals(1, Regex("<canvas ").findAll(visible).count())
        assertTrue(visible.contains("id=\"pieChart\""))
        assertFalse(visible.contains("id=\"trendChart\"") || visible.contains("id=\"hourChart\""))
        assertFalse(visible.contains("日均消息") || visible.contains("回复间隔（中位数）"))
        val empty = body(ReportHtmlWrapped.render(report.put("local_statistics", ReportStatistics.Accumulator().finish().toJson())))
        assertFalse(empty.contains("<canvas"))
    }

    @Test fun modelProseAndContactStayEscapedOutsideExecutableScripts() {
        val injection = "</script><script>alert('x')</script><img src=x onerror=alert(1)> & 引用"
        val report = data().put("contact", injection)
        report.getJSONObject("relationship_type").put("text", injection)
        report.getJSONObject("initiative").put("basis", injection)
        report.getJSONObject("advice").getJSONObject("start").put("text", injection)
        val html = ReportHtmlWrapped.render(report)
        assertTrue(html.contains("&lt;script&gt;alert(&#39;x&#39;)&lt;/script&gt;"))
        assertFalse(html.contains("<script>alert") || html.contains("<img"))
        assertFalse(html.substringAfter("<script id=\"report-chart-data\"").contains("alert"))
    }

    @Test fun hostAndDownloadedWrappedHtmlInlineTheSamePinnedChartWithoutAnyNetworkUrl() {
        val html = ReportHtmlWrapped.render(data())
        var reads = 0
        val inlined = ReportWebContent.embedChart(html) { path ->
            reads++
            File("src/main/assets/$path").readText()
        }
        assertEquals(1, reads)
        assertTrue(inlined.contains("Chart.js v4.5.1"))
        assertEquals(3, Regex("<canvas ").findAll(inlined).count())
        assertFalse(inlined.contains("<script src=") || inlined.contains("sourceMappingURL="))
        noNetwork(inlined)
        val downloaded = ReportDownloads.copyToDirectory(inlined, temp.newFolder(), "wrapped.html")
        assertEquals(inlined, downloaded.readText())
        val save = File("src/main/java/dev/jev/wechatmood/report/ReportDownloads.kt").readText()
        assertTrue(save.contains("ReportStore.forDisplay(context.filesDir, report.id, dark = null, skin = skin)"))
        assertTrue(save.contains("ReportWebContent.forEmbeddedDisplay"))
    }

    @Test fun missingChartLibraryLeavesRealSummariesVisibleAndNoHostAssetRequest() {
        val html = ReportWebContent.embedChart(ReportHtmlWrapped.render(data())) { throw java.io.FileNotFoundException() }
        assertFalse(html.contains("<script src="))
        assertEquals(3, Regex("class=\"chart-fallback stat-sub\"").findAll(html).count())
        assertTrue(html.contains("2026-12-01：10 条") && html.contains("你 5 条 · 对方 4 条 · 未区分 1 条"))
        assertTrue(html.contains("图表加载失败，已显示文字摘要"))
        noNetwork(html)
    }

    @Test fun persistedPreferenceDefaultsToClassicAndSwitchesTheSavedReportDispatcher() {
        val settings = mutableMapOf<String, String>()
        val report = data()
        ReportStore.receive(temp.root, "a".repeat(64), report.toString())
        val id = ReportStore.list(temp.root).single().id
        val snapshots = listOf("json", "html").associateWith { id.file(temp.root, it).readBytes() }
        assertEquals(ReportSkin.CLASSIC, ReportSkinSettings.load(settings::get))
        assertEquals(ReportSkin.CLASSIC, ReportSkin.resolve("unsupported"))
        for (skin in listOf(ReportSkin.WRAPPED, ReportSkin.CLASSIC, ReportSkin.WRAPPED)) {
            ReportSkinSettings.save(skin) { key, value -> settings[key] = value }
            assertEquals(mapOf("report_skin" to skin.id), settings)
            val selected = ReportSkinSettings.load(settings::get)
            val page = ReportStore.forDisplay(temp.root, id, dark = false, skin = selected).second
            assertEquals(ReportRenderer.render(report, false, skin), page)
            assertEquals(skin == ReportSkin.WRAPPED, page.contains("class=\"hero-title\""))
        }
        snapshots.forEach { (extension, bytes) -> assertArrayEquals(bytes, id.file(temp.root, extension).readBytes()) }
    }

    @Test fun switchingBothWaysRendersExistingDataWithoutAnySecondAnalyzerRequest() = runBlocking {
        val report = data()
        val first = 9007199254740993L
        val messages = (0L..9L).map { ReplyMessage(first + it, if (it % 2 == 0L) "我" else "对方",
            Instant.parse("2026-12-01T08:00:00Z").toEpochMilli() + it * 60_000, "安排 $it") }
        val sample = ReportSample("friend", ReportRange.fixed[1], 10, messages)
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setBody(JSONObject().put("choices", JSONArray().put(JSONObject().put("finish_reason", "stop")
                .put("message", JSONObject().put("content", report.toString())))).toString()))
            val result = ReportAnalyzer.analyze(sample, "小林", ReplySettings.fromInput(server.url("/").toString(), "test", "model"),
                ReplyHttpClient(recordUsage = { _, _ -> }))
            ReportStore.save(temp.root, result)
            val id = ReportStore.list(temp.root).single().id
            assertEquals(1, server.requestCount)
            for (skin in listOf(ReportSkin.WRAPPED, ReportSkin.CLASSIC, ReportSkin.WRAPPED, ReportSkin.CLASSIC)) {
                val html = ReportStore.forDisplay(temp.root, id, false, skin).second
                assertEquals(ReportRenderer.render(result.toJson(), false, skin), html)
                assertTrue(html.contains("暧昧推进期"))
            }
            assertEquals(1, server.requestCount)
        } finally { server.shutdown() }
    }

    @Test fun bothViewerButtonsReloadTheCurrentWebViewWithoutGenerationOrNavigation() {
        val activity = File("src/main/java/dev/jev/wechatmood/ui/ReportViewActivity.kt").readText()
        val drawer = File("src/main/java/dev/jev/wechatmood/report/ReportHistoryDialog.kt").readText()
        for ((source, saver, reload) in listOf(Triple(activity, "ReportSkinSettings.save", "loadReport(id)"),
            Triple(drawer, "ReportHistoryBridge.selectSkin", "loadPage(picked)"))) {
            assertTrue(source.contains("setTitle(\"报告样式\")"))
            assertTrue(source.contains("ReportSkin.entries.map { it.label }"))
            assertTrue(source.contains(saver) && source.contains(reload))
            assertFalse(source.contains("ReportAnalyzer") || source.contains("ReportJobBridge.REPORT_SUBMIT"))
        }
        assertTrue(activity.contains("binding.skin.setOnClickListener"))
        assertTrue(activity.contains("web?.let { viewer ->"))
        assertTrue(drawer.contains("ReportDetailToolbar(activity, theme, back, title, skin, save, fullscreen)"))
        val toolbar = File("src/main/java/dev/jev/wechatmood/report/ReportDetailToolbar.kt").readText()
        assertTrue(toolbar.contains("listOf(skin, more, save, fullscreen)"))
        assertTrue(drawer.contains("ReportWebContent.load(currentWeb, html, htmlSafeArea)"))
        assertTrue(drawer.contains("if (report.wrapped) visibility = View.GONE"))
        assertFalse(drawer.contains("report.wrapped || report.temperature"))
        val dispatcher = File("src/main/java/dev/jev/wechatmood/report/ReportSkin.kt").readText()
        assertTrue(dispatcher.contains("TemperatureReportHtml.render(data, dark, skin)"))
        val provider = File("src/main/java/dev/jev/wechatmood/core/SettingsProvider.kt").readText()
        assertTrue(provider.contains("ReportHistoryBridge.SKIN_GET, ReportHistoryBridge.SKIN_PUT, ReportHistoryBridge.TEMPERATURES"))
    }
}
