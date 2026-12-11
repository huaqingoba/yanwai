package dev.jev.wechatmood.report

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.security.MessageDigest

class ReportWebContentTest {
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

    @Test fun requestPolicyAllowsOnlyCurrentLocalDocumentAndPinnedChartAsset() {
        val document = ReportWebContent.DOCUMENT_URL
        assertTrue(ReportWebContent.isAllowed(document, true, document))
        assertTrue(ReportWebContent.isAllowed(ReportCharts.SCRIPT_URL, false, document))
        for (url in listOf("https://cdn.jsdelivr.net/npm/chart.js", "http://example.com", "//example.com/a.js",
            "content://dev.jev.wechatmood.settings", "file:///data/data/com.tencent.mm/shared_prefs/private.xml",
            "file:///android_asset/report/../xposed_init", "file:///android_asset/xposed_init",
            "file:///android_asset/report/chart.umd.min.js?extra", "javascript:alert(1)")) {
            assertFalse(url, ReportWebContent.isAllowed(url, false, document))
            assertFalse(url, ReportWebContent.isAllowed(url, true, document))
        }
        // loadDataWithBaseURL 在 WebView 内部以 data:text/html 发起主帧；只放行这一种主帧形态，
        // 子资源与其它 data: 仍拒（曾因拒掉自己的主帧导致 ERR_HTTP_RESPONSE_CODE_FAILURE）。
        assertTrue(ReportWebContent.isAllowed("data:text/html;charset=utf-8;base64,PGh0bWw+", true, document))
        assertFalse(ReportWebContent.isAllowed("data:text/html,private", false, document))
        assertFalse(ReportWebContent.isAllowed("data:text/javascript,alert(1)", true, document))
        assertFalse(ReportWebContent.isAllowed(document, false, document))
        assertFalse(ReportWebContent.isAllowed(ReportCharts.SCRIPT_URL, true, document))
    }

    @Test fun bothReportViewersEnableJavaScriptButKeepNetworkAndFileIsolationWithoutBridges() {
        for (path in listOf("ui/ReportViewActivity.kt", "report/ReportHistoryDialog.kt")) {
            val source = File("src/main/java/dev/jev/wechatmood/$path").readText()
            for (setting in listOf("javaScriptEnabled = true", "blockNetworkLoads = true", "allowContentAccess = false",
                "allowFileAccess = false", "allowFileAccessFromFileURLs = false", "allowUniversalAccessFromFileURLs = false")) {
                assertTrue("$path: $setting", source.contains(setting))
            }
            assertTrue(source.contains("ReportWebContent.intercept("))
            assertTrue(source.contains("loadDataWithBaseURL(ReportWebContent.DOCUMENT_URL"))
            assertFalse(source.contains("addJavascriptInterface"))
        }
        val policy = File("src/main/java/dev/jev/wechatmood/report/ReportWebContent.kt").readText()
        assertTrue(policy.contains("createPackageContext(BuildConfig.APPLICATION_ID, Context.CONTEXT_IGNORE_SECURITY)"))
        assertTrue(policy.contains("module.assets.open(ReportCharts.ASSET_PATH)"))
    }

    @Test fun embeddedHostInlinesTheModuleAssetWithoutExternalUrlsOrHostAssetRequests() {
        val statistics = ReportStatistics.Accumulator().apply { addDescending(1000, 1); addDescending(999, 0) }.finish()
        val html = ReportCharts.notice(statistics) + ReportCharts.render(statistics) + ReportCharts.scripts(statistics)
        val inlined = ReportWebContent.embedChart(html) { path ->
            assertEquals("report/chart.umd.min.js", path)
            File("src/main/assets/$path").readText()
        }
        assertTrue(inlined.contains("<script data-asset=\"report/chart.umd.min.js\">"))
        assertTrue(inlined.contains("Chart.js v4.5.1"))
        assertFalse(inlined.contains("<script src="))
        assertFalse(Regex("https?://", RegexOption.IGNORE_CASE).containsMatchIn(inlined))
        assertFalse(inlined.contains("sourceMappingURL="))
        assertTrue(inlined.contains("图表加载失败，已显示文字摘要"))
        assertEquals(3, Regex("<canvas ").findAll(inlined).count())
        val viewer = File("src/main/java/dev/jev/wechatmood/report/ReportHistoryDialog.kt").readText()
        assertTrue(viewer.contains("ReportWebContent.forEmbeddedDisplay(activity, page)"))
    }

    @Test fun missingEmbeddedAssetKeepsAllSummariesAndNeverTriesTheHostAsset() {
        val statistics = ReportStatistics.Accumulator().apply { addDescending(1000, 1) }.finish()
        val html = ReportCharts.notice(statistics) + ReportCharts.render(statistics) + ReportCharts.scripts(statistics)
        val fallback = ReportWebContent.embedChart(html) { throw java.io.FileNotFoundException() }
        assertFalse(fallback.contains("<script src="))
        assertEquals(3, Regex("class=\"chart-fallback\" id=").findAll(fallback).count())
        assertEquals(3, Regex("class=\"chart-details\" open").findAll(fallback).count())
        assertTrue(fallback.contains("图表加载失败，已显示文字摘要"))
        assertEquals("old report", ReportWebContent.embedChart("old report") { error("unneeded asset read") })
    }
}
