package dev.jev.wechatmood.report

import dev.jev.wechatmood.support.replyDrawerSources
import dev.jev.wechatmood.core.AnalysisCacheKey
import dev.jev.wechatmood.hook.ReplyPage
import dev.jev.wechatmood.hook.ReplyPageNavigation
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class ReportHistoryDialogTest {
    @Test fun latePageFinishDoesNotReadHiddenDetailAndReturningMarksOnlyOnce() {
        val state = ReportPageReadState()
        assertFalse(state.markIfVisible(true))
        state.finish(success = true)
        assertFalse(state.markIfVisible(false))
        assertTrue(state.markIfVisible(true))
        assertFalse(state.markIfVisible(true))
        state.retry()
        assertTrue(state.markIfVisible(true))
    }

    @Test fun failedPageNeverClearsUnreadMarker() {
        val state = ReportPageReadState()
        state.finish(success = false)
        state.finish(success = true)
        assertFalse(state.markIfVisible(true))
    }

    @Test fun historyEntryRoundTripKeepsExactReportIdentityAndVisibleMetadata() {
        val entry = ReportHistoryEntry(ReportId(AnalysisCacheKey.digest("friend"), 9007199254740993L),
            "林 · 2026-12-11", "最近 300 条", 81, "双方在核对时间")
        assertEquals(entry, ReportHistoryEntry.read(JSONObject(entry.json().toString())))
        assertEquals(entry.id, ReportHistoryBridge.checkedId("friend", entry.id.talkerHash, entry.id.stamp.toString()))
        assertThrows(IllegalArgumentException::class.java) {
            ReportHistoryBridge.checkedId("other", entry.id.talkerHash, entry.id.stamp.toString())
        }
    }

    @Test fun historyAndReportDetailStayInsideTheSixPageDrawer() {
        val host = replyDrawerSources()
        val launch = host.substringAfter("fun openReportHistory()").substringBefore("fun close(")
        assertTrue(launch.contains("reportHistory.show()"))
        assertTrue(launch.contains("showPage(ReplyPage.HISTORY)"))
        assertFalse(launch.contains("ReportBridge.open") || launch.contains("startActivity") || launch.contains("window.dismiss"))
        val history = File("src/main/java/dev/jev/wechatmood/report/ReportHistoryDialog.kt").readText()
        assertTrue(history.contains("ReportHistoryBridge.page("))
        assertTrue(history.contains("WebView(activity)"))
        assertTrue(history.contains("val content = LinearLayout") && history.contains("val detail = LinearLayout"))
        assertFalse(history.contains("startActivity") || history.contains("ReportBridge.open") || history.contains("setView("))
        val panel = File("src/main/java/dev/jev/wechatmood/report/ReportPanel.kt").readText()
        assertTrue(panel.contains("onOpenReport: () -> Unit"))
        assertFalse(panel.contains("ReportBridge.open") || panel.contains("ReportJobBridge.OPEN"))
    }

    @Test fun detailAndListCallbacksNavigateToTheirOwnLevelAndRegenerateStillOpensReport() {
        val navigationSource = source("hook/ReplyDrawerReportNavigation.kt")
        val navigation = ReplyPageNavigation()
        fun callback(name: String): () -> Unit {
            val binding = Regex("\\b$name = \\{ showPage\\(ReplyPage\\.(\\w+)\\) }").find(navigationSource)
            assertNotNull("Missing navigation binding for $name", binding)
            val destination = ReplyPage.valueOf(binding!!.groupValues[1])
            return { navigation.open(destination) }
        }
        val onDetail = callback("onDetail")
        val onBackToList = callback("onBackToList")
        val onBackHome = callback("onBackHome")
        repeat(20) {
            navigation.open(ReplyPage.HISTORY)
            onDetail()
            assertEquals(ReplyPage.DETAIL, navigation.current)
            onBackToList()
            assertEquals(ReplyPage.HISTORY, navigation.current)
            assertNotEquals(ReplyPage.HOME, navigation.current)
            onBackHome()
            assertEquals(ReplyPage.HOME, navigation.current)
            assertNotEquals(ReplyPage.HISTORY, navigation.current)
        }
        assertTrue(navigationSource.contains("onRegenerate = ::regenerate"))
        val regenerate = navigationSource.substringAfter("private fun regenerate(").substringBefore("private fun reportRange(")
        assertTrue(regenerate.contains("showPage(ReplyPage.REPORT)"))
        assertTrue(regenerate.indexOf("reportHistory.exitFullscreen()") < regenerate.indexOf("showPage(ReplyPage.REPORT)"))
    }

    @Test fun normalAndFailedDetailExitFullscreenBeforeReturningToTheRetainedList() {
        val history = source("report/ReportHistoryDialog.kt")
        val signature = history.substringAfter("internal class ReportHistoryDialog(").substringBefore("private val scope =")
        assertTrue(signature.contains("private val onBackToList: () -> Unit"))
        assertTrue(signature.contains("private val onBackHome: () -> Unit"))
        assertFalse(Regex("\\bonBack\\b").containsMatchIn(history))
        assertEquals(2, Regex(Regex.escape("detailAction(\"‹ 返回\", click = ::backToList)")).findAll(history).count())
        val back = history.substringAfter("private fun backToList() {").substringBefore("private fun detailAction(")
        assertTrue(back.contains("exitFullscreen()") && back.contains("onBackToList()"))
        assertTrue(back.indexOf("exitFullscreen()") < back.indexOf("onBackToList()"))
        for (unwanted in listOf("onBackHome", "reload(", "selectScope(", "rows.replace(", "releasePage(", "show()")) {
            assertFalse(unwanted, back.contains(unwanted))
        }
        val navigation = source("hook/ReplyDrawerReportNavigation.kt")
        assertTrue(navigation.contains("pageHost.addPage(ReplyPage.HISTORY, reportHistory.content)"))
        val binding = navigation.substringAfter("onBackToList = {").substringBefore("}")
        assertEquals("showPage(ReplyPage.HISTORY)", binding.trim())
    }

    @Test fun historyListHeadingOnlyUsesTheHomeCallback() {
        val history = source("report/ReportHistoryDialog.kt")
        val content = history.substringAfter("val content = LinearLayout(activity)").substringBefore("fun show()")
        assertTrue(content.contains("theme.action(\"‹ 返回\", quiet = true, onClick = onBackHome)"))
        assertTrue(content.contains("theme.label(\"历史\", 14f, bold = true)"))
        assertTrue(content.contains("addView(listContent,"))
        assertFalse(content.contains("onBackToList") || content.contains("backToList") || content.contains("reload()"))
    }

    @Test fun drawerReportEventsAreAssembledAtTheActivityBoundary() {
        val root = File("src/main/java/dev/jev/wechatmood/hook")
        val host = File(root, "ReplyHostUi.kt").readText()
        val controller = File(root, "ReplyDrawerController.kt").readText()
        val view = File(root, "ReplyDrawerView.kt").readText()
        assertTrue(host.contains("ReplyDrawerReportNavigation(activity, owner, reportScope, owns, visible, navigate)"))
        assertTrue(controller.contains("reports.handle(ReplyDrawerReportEvent.REPORT)"))
        assertTrue(controller.contains("reports.handle(ReplyDrawerReportEvent.HISTORY)"))
        for (ui in listOf(controller, view)) {
            assertFalse(ui.contains("ReportStore") || ui.contains("ReportViewActivity") || ui.contains("ReportHistoryDialog("))
        }
    }

    @Test fun allHistoryCanOpenAnotherContactButStillRejectsMalformedIds() {
        val other = ReportId(AnalysisCacheKey.digest("other"), 9007199254740993L)
        assertEquals(other, ReportHistoryBridge.checkedId("friend", other.talkerHash, other.stamp.toString(), all = true))
        for (all in listOf(false, true)) {
            for ((hash, stamp) in listOf("../other" to "1", other.talkerHash to "-1", other.talkerHash to "01")) {
                assertThrows(IllegalArgumentException::class.java) { ReportHistoryBridge.checkedId("friend", hash, stamp, all) }
            }
        }
    }

    @Test fun completionNotificationSurvivesWorkerCleanupAndApplicationRecovery() {
        val notifications = File("src/main/java/dev/jev/wechatmood/report/ReportNotifications.kt").readText()
        val clear = notifications.substringAfter("fun clearProgress(").substringBefore("fun clearOrphans(")
        assertFalse(clear.contains("RESULTS"))
        val recover = notifications.substringAfter("fun clearOrphans(")
        assertFalse(recover.contains("RESULTS"))
        assertTrue(notifications.contains("setContentTitle(\"报告已生成\")"))
        assertTrue(notifications.contains("post(ctx, RESULTS, 0, resultTag(id))"))
    }

    private fun source(path: String) = File("src/main/java/dev/jev/wechatmood/$path").readText()
}
