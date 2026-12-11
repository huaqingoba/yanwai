package dev.jev.wechatmood.report

import dev.jev.wechatmood.support.replyDrawerSources
import dev.jev.wechatmood.core.AnalysisCacheKey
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
}
