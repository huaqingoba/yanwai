package dev.jev.wechatmood.report

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import androidx.work.BackoffPolicy
import androidx.work.ListenableWorker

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

    @Test fun workRequestUsesThirtySecondExponentialBackoff() {
        val request = ReportWorker.request("owner-a", run)
        assertEquals(BackoffPolicy.EXPONENTIAL, request.workSpec.backoffPolicy)
        assertEquals(30_000L, request.workSpec.backoffDelayDuration)
        assertEquals(androidx.work.NetworkType.NOT_REQUIRED, request.workSpec.constraints.requiredNetworkType)
        assertEquals(ReportWorker.uniqueName("owner-a"), request.tags.first { it.startsWith("relationship-report:") })
    }

    @Test fun workerResultKeepsFailureDistinctFromSuccessAndStopsAfterThreeAttempts() {
        assertEquals(ListenableWorker.Result.success(), ReportWorker.result(ReportExecution.SUCCESS))
        assertEquals(ListenableWorker.Result.failure(), ReportWorker.result(ReportExecution.FAILURE))
        assertEquals(ListenableWorker.Result.failure(), ReportWorker.result(ReportExecution.TIMEOUT))
        assertEquals(ListenableWorker.Result.retry(), ReportWorker.result(ReportExecution.RETRY))
        assertEquals(listOf(true, true, false, false, false), (0..4).map(ReportLifecycle::shouldRetry))
    }
}
