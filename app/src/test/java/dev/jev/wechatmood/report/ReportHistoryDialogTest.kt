package dev.jev.wechatmood.report

import dev.jev.wechatmood.core.AnalysisCacheKey
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class ReportHistoryDialogTest {
    @Test fun historyEntryRoundTripKeepsExactReportIdentityAndVisibleMetadata() {
        val entry = ReportHistoryEntry(ReportId(AnalysisCacheKey.digest("friend"), 9007199254740993L),
            "林 · 2026-12-11", "最近 300 条", 81, "双方在核对时间")
        assertEquals(entry, ReportHistoryEntry.read(JSONObject(entry.json().toString())))
        assertEquals(entry.id, ReportHistoryBridge.checkedId("friend", entry.id.talkerHash, entry.id.stamp.toString()))
        assertThrows(IllegalArgumentException::class.java) {
            ReportHistoryBridge.checkedId("other", entry.id.talkerHash, entry.id.stamp.toString())
        }
    }

    @Test fun historyAndReportDetailStayInHostDialogsWithoutLaunchingActivityOrDismissingDrawer() {
        val host = File("src/main/java/dev/jev/wechatmood/hook/ReplyHostUi.kt").readText()
        val launch = host.substringAfter("fun openReportHistory()").substringBefore("val reportHeading =")
        assertTrue(launch.contains("ReportHistoryDialog(activity, selectedTalker, drawerScope)"))
        assertFalse(launch.contains("ReportBridge.open") || launch.contains("startActivity") || launch.contains("window.dismiss"))
        val history = File("src/main/java/dev/jev/wechatmood/report/ReportHistoryDialog.kt").readText()
        assertTrue(history.contains("ReportHistoryBridge.page("))
        assertTrue(history.contains("WebView(activity)"))
        assertTrue(history.contains("返回面板") && history.contains("返回列表"))
        assertFalse(history.contains("startActivity") || history.contains("ReportBridge.open"))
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
