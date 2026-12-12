package dev.jev.wechatmood.report

import org.junit.Assert.*
import org.junit.Test
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

class ReportWebContentTest {
    @Test fun reportDocumentsHaveNoHistoryOrPageNavigationThatCouldConsumeFullscreenBack() {
        val forbidden = Regex("""(?i)\b(?:history\s*\.\s*(?:pushState|replaceState|back|forward|go)\s*\(|(?:window|document)\s*\.\s*location\b|window\s*\.\s*open\s*\(|href\s*=)""")
        for (name in listOf("ReportHtml", "ReportHtmlWrapped", "ReportCharts", "ReportEvidenceHtml")) {
            val source = File("src/main/java/dev/jev/wechatmood/report/$name.kt").readText()
            assertFalse(name, forbidden.containsMatchIn(source))
        }
        val client = File("src/main/java/dev/jev/wechatmood/report/ReportWebContent.kt").readText()
        assertTrue(client.contains("override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true"))
    }

    @Test fun bundledUmdAssetMatchesVerifiedOfficialPackageAndHtmlReference() {
        val asset = File("src/main/assets/report/chart.umd.min.js")
        assertTrue(asset.isFile)
        val bytes = asset.readBytes()
        assertTrue(bytes.size in 200_000..220_000)
        assertEquals("48444a82d4edcb5bec0f1965faacdde18d9c17db3063d042abada2f705c9f54a",
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) })
        assertTrue(bytes.toString(Charsets.UTF_8).contains("Chart.js v4.5.1"))
        assertEquals("file:///android_asset/report/chart.umd.min.js", ReportCharts.SCRIPT_URL)
        assertEquals("report/chart.umd.min.js", ReportCharts.ASSET_PATH)
    }

    @Test fun requestPolicyAllowsOnlyInjectedMainDocumentAndNoSubresources() {
        assertNull(ReportWebContent.BASE_URL)
        val document = "data:text/html;charset=utf-8;base64,PGh0bWw+"
        assertTrue(ReportWebContent.isAllowed(document, true))
        assertNull(ReportWebContent.intercept(document, true))
        for (url in listOf("https://cdn.jsdelivr.net/npm/chart.js", "http://example.com", "//example.com/a.js",
            "content://dev.jev.wechatmood.settings", "file:///data/data/com.tencent.mm/shared_prefs/private.xml",
            "file:///android_asset/report/../xposed_init", "file:///android_asset/xposed_init",
            ReportCharts.SCRIPT_URL, "${ReportCharts.SCRIPT_URL}?extra", "javascript:alert(1)")) {
            assertFalse(url, ReportWebContent.isAllowed(url, false))
            assertFalse(url, ReportWebContent.isAllowed(url, true))
        }
        assertFalse(ReportWebContent.isAllowed(document, false))
    }

    @Test fun mainFrameContractAcceptsBlankAndInternalDataButRejectsBothVirtualOrigins() {
        for (url in listOf("about:blank", "data:text/html;charset=utf-8;base64,",
            "data:text/html;charset=utf-8;base64,PGh0bWw+")) {
            assertTrue(url, ReportWebContent.isAllowedMainFrame(url))
            assertTrue(url, ReportWebContent.isAllowed(url, true))
            assertNull(ReportWebContent.intercept(url, true))
            assertFalse(url, ReportWebContent.isAllowed(url, false))
        }
        for (url in listOf("https://yanwai.local/", "file:///android_asset/report/index.html",
            "about:blank#other", "data:text/htmlx;charset=utf-8;base64,",
            "data:text/html-evil;charset=utf-8;base64,", "data:text/html,private",
            "data:text/javascript,alert(1)")) {
            assertFalse(url, ReportWebContent.isAllowedMainFrame(url))
            assertFalse(url, ReportWebContent.isAllowed(url, true))
            assertFalse(url, ReportWebContent.isAllowed(url, false))
        }
    }

    @Test fun bothReportViewersEnableJavaScriptButKeepNetworkAndFileIsolationWithoutBridges() {
        for (path in listOf("ui/ReportViewActivity.kt", "report/ReportHistoryDialog.kt")) {
            val source = File("src/main/java/dev/jev/wechatmood/$path").readText()
            for (setting in listOf("javaScriptEnabled = true", "blockNetworkLoads = true", "allowContentAccess = false",
                "allowFileAccess = false", "allowFileAccessFromFileURLs = false", "allowUniversalAccessFromFileURLs = false")) {
                assertTrue("$path: $setting", source.contains(setting))
            }
            assertTrue("$path uses the shared request client", source.contains("ReportWebContent.client("))
            assertTrue("$path uses the shared null-base loader", source.contains("ReportWebContent.load("))
            assertFalse(source.contains("loadDataWithBaseURL(") || source.contains("object : WebViewClient()"))
            assertFalse(source.contains("addJavascriptInterface"))
        }
        val policy = File("src/main/java/dev/jev/wechatmood/report/ReportWebContent.kt").readText()
        assertTrue(policy.contains("loadDataWithBaseURL(BASE_URL, safeArea.prepare(html), \"text/html\", \"UTF-8\", null)"))
        assertTrue(policy.contains("intercept(request.url.toString(), request.isForMainFrame)"))
        val interception = policy.substringAfter("fun intercept(").substringBefore("fun load(")
        assertFalse(interception.contains("Context") || interception.contains("assets") || interception.contains("404"))
    }

    private fun chartHtml(): String {
        val statistics = ReportStatistics.Accumulator().apply { addDescending(1000, 1); addDescending(999, 0) }.finish()
        return ReportHtml.render(ReportResult("friend", "报告测试", 12345, ReportRange.fixed.first(), 2, 2, null,
            JSONObject().put("insufficient_reasons", JSONObject()), "可用消息不足", statistics = statistics))
    }

    @Test fun bothReadersReceiveInlineChartWithoutExternalUrlsOrHostAssetRequests() {
        val html = chartHtml()
        val inlined = ReportWebContent.embedChart(html) { path ->
            assertEquals("report/chart.umd.min.js", path)
            File("src/main/assets/$path").readText()
        }
        assertTrue(inlined.contains("<script data-asset=\"report/chart.umd.min.js\">"))
        assertTrue(inlined.contains("Chart.js v4.5.1"))
        assertFalse(inlined.contains("<script src="))
        assertFalse(inlined.contains("file:///android_asset/"))
        assertFalse(Regex("https?://", RegexOption.IGNORE_CASE).containsMatchIn(inlined))
        assertFalse(inlined.contains("sourceMappingURL="))
        assertTrue(inlined.contains("script-src 'unsafe-inline';"))
        assertFalse(inlined.contains("script-src 'unsafe-inline' file:"))
        assertTrue(inlined.contains("报告测试") && inlined.contains("可用消息不足"))
        assertTrue(inlined.contains("图表加载失败，已显示文字摘要"))
        assertEquals(3, Regex("<canvas ").findAll(inlined).count())
        assertEquals(inlined, ReportWebContent.embedChart(inlined) { error("already inline") })
    }

    @Test fun moduleActivityAndProviderPrepareHtmlBeforeHostLoadsWithoutReadingModuleAssets() {
        val activity = File("src/main/java/dev/jev/wechatmood/ui/ReportViewActivity.kt").readText()
        assertTrue(activity.contains("ReportWebContent.forEmbeddedDisplay(this@ReportViewActivity, page)"))
        val bridge = File("src/main/java/dev/jev/wechatmood/report/ReportHistoryBridge.kt").readText()
        val page = bridge.substringAfter("PAGE ->").substringBefore("READ ->")
        assertTrue(page.contains("ReportWebContent.forEmbeddedDisplay(ctx,"))
        assertTrue(page.contains("ReportStore.forDisplay(ctx.filesDir"))
        val viewer = File("src/main/java/dev/jev/wechatmood/report/ReportHistoryDialog.kt").readText()
        assertTrue(viewer.contains("ReportHistoryBridge.page(activity,"))
        assertFalse(viewer.contains("forEmbeddedDisplay") || viewer.contains("createPackageContext") || viewer.contains("assets.open"))
    }

    @Test fun missingEmbeddedAssetKeepsAllSummariesAndNeverTriesTheHostAsset() {
        val html = chartHtml()
        val fallback = ReportWebContent.embedChart(html) { throw java.io.FileNotFoundException() }
        assertFalse(fallback.contains("<script src="))
        assertFalse(fallback.contains("file:///android_asset/"))
        assertTrue(fallback.contains("报告测试") && fallback.contains("可用消息不足"))
        assertEquals(3, Regex("class=\"chart-fallback\" id=").findAll(fallback).count())
        assertEquals(3, Regex("class=\"chart-details\" open").findAll(fallback).count())
        assertTrue(fallback.contains("图表加载失败，已显示文字摘要"))
        assertEquals("old report", ReportWebContent.embedChart("old report") { error("unneeded asset read") })
    }

    @Test fun unavailableCrossUidPackageContextStillLeavesACompleteReadableDocument() {
        val html = chartHtml()
        for (failure in listOf(SecurityException("cross uid"), java.io.FileNotFoundException("module package unavailable"))) {
            val fallback = ReportWebContent.embedChart(html) { throw failure }
            assertTrue(fallback.contains("<main>") && fallback.endsWith("</body></html>"))
            assertTrue(fallback.contains("报告测试") && fallback.contains("可用消息不足"))
            assertFalse(fallback.contains("file:///android_asset/"))
        }
    }

    @Test fun mainFrameHttpAndLoadErrorsHaveADistinctDiagnosticFromBridgeReadingErrors() {
        val policy = File("src/main/java/dev/jev/wechatmood/report/ReportWebContent.kt").readText()
        assertTrue(policy.contains("override fun onReceivedHttpError("))
        assertTrue(policy.contains("override fun onReceivedError("))
        assertTrue(policy.contains("if (!request.isForMainFrame) return"))
        assertTrue(policy.contains("REPORT_WEB_LOAD"))
        assertTrue(policy.contains("REPORT_WEB_MAIN_REQUEST"))
        assertTrue(policy.contains("REPORT_WEB_FAILED"))
        val viewer = File("src/main/java/dev/jev/wechatmood/report/ReportHistoryDialog.kt").readText()
        assertTrue(viewer.contains("REPORT_READ_FAILED stage=page"))
        assertTrue(viewer.contains("loading.text = ReportReading.message(e)"))
        assertTrue(viewer.contains("loading.text = \"报告显示失败，请从历史列表重新打开。\""))
    }
}
