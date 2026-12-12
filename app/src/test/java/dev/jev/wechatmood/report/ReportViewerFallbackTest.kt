package dev.jev.wechatmood.report

import dev.jev.wechatmood.core.AnalysisCacheKey
import dev.jev.wechatmood.support.ReportIntentActivity
import dev.jev.wechatmood.support.ReportIntentHarness
import org.junit.Assert.*
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class ReportViewerFallbackTest {
    @Test fun unavailableOrPendingHookOffersTheAppBeforeConstructingAWebView() {
        val history = source("report/ReportHistoryDialog")
        val open = history.substringAfter("private fun open(report:").substringBefore("val currentWeb = runCatching")
        val fallback = open.substringAfter("if (!WebViewPackageIdHook.webViewHookReady) {").substringBefore("\n        }")
        assertTrue(fallback.contains("showWebViewFailure(report, fromAll,"))
        assertTrue(fallback.contains("return"))
        assertTrue(fallback.contains("REPORT_WEBVIEW_CREATE stage=deferred host=wechat ready=false"))
        assertFalse(fallback.contains("onRegenerate") || fallback.contains("WebView(activity)"))
    }

    @Test fun initializationFailureOffersTheAppInsteadOfRegeneratingTheReport() {
        assertEquals("微信内无法初始化网页视图，请在言外 App 内查看报告", ReportViewerFallback.MESSAGE)
        assertEquals("在言外 App 内查看报告", ReportViewerFallback.ACTION)
        val history = source("report/ReportHistoryDialog")
        val creation = history.substringAfter("val currentWeb = runCatching").substringBefore("val loading =")
        assertTrue(creation.contains("showWebViewFailure(report, fromAll, error)"))
        assertTrue(creation.contains("REPORT_WEBVIEW_CREATE stage=after host=wechat result=failed"))
        val failure = history.substringAfter("private fun showWebViewFailure(").substringBefore("private fun confirmDelete(")
        assertTrue(failure.contains("releasePage()"))
        assertTrue(failure.contains("theme.label(ReportViewerFallback.MESSAGE"))
        assertTrue(failure.contains("ReportViewerFallback.open(activity, talker, report.id, fromAll, visible)"))
        assertTrue(failure.contains("ReportViewerFallback.OPEN_FAILED"))
        assertFalse(failure.contains("onRegenerate"))
    }

    @Test fun fallbackBuildsAnExplicitReaderIntentForTheExactReport() {
        val id = ReportId(AnalysisCacheKey.digest("friend"), 9007199254740993L)
        val intent = ReportIntentHarness().intent(id)
        assertEquals("dev.jev.wechatmood", intent.packageName)
        assertEquals(ReportIntentActivity::class.java, intent.target)
        assertEquals("yanwai-report", intent.data?.scheme)
        assertEquals(id.talkerHash, intent.data?.authority)
        assertEquals("/${id.stamp}", intent.data?.path)
        assertEquals(id, ReportId.parse(intent.data?.authority, intent.data?.path?.removePrefix("/")))
    }

    @Test fun differentReportsHaveDifferentIntentIdentityEvenBeyondJavascriptIntegerPrecision() {
        val harness = ReportIntentHarness()
        val first = ReportId(AnalysisCacheKey.digest("friend"), 9007199254740993L)
        val second = first.copy(stamp = first.stamp + 1)
        val other = first.copy(talkerHash = AnalysisCacheKey.digest("other"))
        assertEquals(3, listOf(first, second, other).map { harness.intent(it).data.toString() }.toSet().size)
    }

    @Test fun fallbackUsesTheModulePendingIntentAndPreservesTheUnexportedActivityBoundary() {
        val bridge = source("report/ReportHistoryBridge")
        assertTrue(source("core/SettingsProvider").contains("ReportHistoryBridge.OPEN"))
        val open = bridge.substringAfter("OPEN -> {").substringBefore("ENTRY ->")
        assertTrue(open.contains("ReportStore.open(ctx.filesDir, id)"))
        assertTrue(open.contains("ReportBridge.view(ctx, id)"))
        assertTrue(bridge.indexOf("val id = checkedId(") < bridge.indexOf("OPEN -> {"))
        val fallback = source("report/ReportViewerFallback")
        assertTrue(fallback.contains("withContext(Dispatchers.IO) { ReportHistoryBridge.viewerIntent(activity, talker, id, fromAll) }"))
        assertTrue(fallback.contains("if (visible()) ReportBridge.open(activity, pending)"))
        val pending = source("report/ReportBridge")
        assertTrue(pending.contains("PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT"))
        assertTrue(pending.contains("pending(context, ReportViewActivity.intent(context, id))"))
        val activities = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(File("src/main/AndroidManifest.xml")).getElementsByTagName("activity")
        val reader = (0 until activities.length).map { activities.item(it) as Element }
            .single { it.getAttribute("android:name") == ".ui.ReportViewActivity" }
        assertEquals("false", reader.getAttribute("android:exported"))
    }

    private fun source(path: String) = File("src/main/java/dev/jev/wechatmood/$path.kt").readText()
}
