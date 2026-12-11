package dev.jev.wechatmood.report

import dev.jev.wechatmood.usage.ChatKind
import dev.jev.wechatmood.usage.UsageScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReportWorkerTest {
    private val run = ReportRun(42, 42, ReportPhase.ACTIVE, "friend", "林", 301, "model")

    @Test fun uniqueWorkNameIsStablePerOwner() {
        assertEquals("relationship-report:owner-a", ReportWorker.uniqueName("owner-a"))
        assertTrue(ReportWorker.uniqueName("owner-a") != ReportWorker.uniqueName("owner-b"))
    }

    @Test fun requestCarriesOwnerAndTicketForModuleProcessExecution() {
        val data = ReportWorker.inputData("owner-a", run)
        assertEquals("owner-a", data.getString("owner"))
        assertEquals(42, data.getInt("ticket", 0))
    }

    @Test fun settingsTransportUsesSubmitProgressAndCancelChannels() {
        assertEquals("report_submit", ReportJobBridge.REPORT_SUBMIT)
        assertEquals("report_progress", ReportJobBridge.REPORT_PROGRESS)
        assertEquals("report_cancel", ReportJobBridge.REPORT_CANCEL)
        assertEquals(2, ReportWork.batchCount(301))
    }
}
