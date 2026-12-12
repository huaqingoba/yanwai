package dev.jev.wechatmood.report

import androidx.work.OneTimeWorkRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class ReportLifecycleTest {
    private class Host : ReportLifecycle.Host {
        val runs = mutableMapOf<String, ReportRun>()
        val requests = mutableListOf<OneTimeWorkRequest>()
        val notices = mutableSetOf<Int>()
        val logs = mutableListOf<String>()
        var changes = 0
        var writes = 0
        var stops = 0
        override fun read(owner: String) = runs[owner]
        override fun save(owner: String, run: ReportRun) { runs[owner] = ReportRun.read(run.json()); writes++ }
        override fun enqueue(owner: String, run: ReportRun) { requests += ReportWorker.request(owner, run) }
        override fun stop(owner: String, run: ReportRun) { stops++ }
        override fun clear(ticket: Int) { notices.remove(ticket) }
        override fun progress(owner: String, run: ReportRun) { notices += run.id }
        override fun changed() { changes++ }
        override fun log(message: String) { logs += message }
    }
    private val host = Host()
    private var now = 10_000L
    private val lifecycle = ReportLifecycle(host) { now }
    private fun newRun(id: Int = 42, talker: String = "friend", range: String = "all:all") =
        ReportRun(id, id, ReportPhase.ACTIVE, talker, "林", 16, "model", rangeKey = range)
    private fun submit(owner: String = "owner", id: Int = 42) =
        lifecycle.submit(owner, 0, "friend", "all:all") { newRun(id) }

    @Test fun duplicateSubmissionCreatesOnlyOneWorkRequestAndNoNotificationBeforeExecution() {
        val accepted = submit()
        repeat(50) {
            assertEquals(accepted, lifecycle.submit("owner", 0, "friend", "all:all") { error("duplicate prepared another snapshot") })
        }
        assertEquals(1, host.requests.size)
        assertEquals(1, host.writes)
        assertEquals(1, host.changes)
        assertTrue(host.notices.isEmpty())
    }

    @Test fun statusPollingNeverEnqueuesWritesNotifiesOrExtendsDeadline() {
        val accepted = submit()
        val writes = host.writes
        val changes = host.changes
        now += ReportLifecycle.TIMEOUT_MS + 1
        repeat(100) { assertEquals(accepted, lifecycle.status("owner")) }
        assertEquals(1, host.requests.size)
        assertEquals(writes, host.writes)
        assertEquals(changes, host.changes)
        assertEquals(accepted.lastProgressAt, lifecycle.status("owner")!!.lastProgressAt)
        assertTrue(host.notices.isEmpty())
    }

    @Test fun openingPanelWithoutGenerateHasZeroEnqueuesAndZeroNotifications() {
        // The drawer's initial watch, focus refresh and reconnect all use the same read-only operation.
        repeat(100) { assertNull(lifecycle.status("owner")) }
        assertTrue(host.requests.isEmpty())
        assertTrue(host.notices.isEmpty())
        assertEquals(0, host.writes)
        assertEquals(0, host.changes)
        val panel = File("src/main/java/dev/jev/wechatmood/report/ReportPanel.kt").readText()
        val watch = panel.substringAfter("fun watch(").substringBefore("fun press(")
        assertTrue(watch.contains("ReportJobBridge.STATUS"))
        assertFalse(watch.contains("ReportSubmission.") || watch.contains("enqueue") || watch.contains("ReportNotifications."))
        val jobs = File("src/main/java/dev/jev/wechatmood/report/ReportJobs.kt").readText()
            .substringAfter("fun status(").substringBefore("private fun unread(")
        assertFalse(jobs.contains("schedule(") || jobs.contains("notifyChange(") || jobs.contains("recover(") || jobs.contains("expire("))
    }

    @Test fun separateOwnersDoNotShareActiveSubmissionButAnotherRangeCannotReplaceRunningJob() {
        submit()
        submit("other-account", 43)
        assertEquals(2, host.requests.size)
        assertThrows(IllegalStateException::class.java) {
            lifecycle.submit("owner", 42, "friend", "custom:100") { newRun(44) }
        }
        assertEquals(2, host.requests.size)
        assertNotEquals(ReportLifecycle.rangeKey(requireNotNull(ReportRange.custom("100"))),
            ReportLifecycle.rangeKey(requireNotNull(ReportRange.custom("200"))))
    }

    @Test fun threeNetworkFailuresStopRetriesAndPersistExplicitFailure() {
        submit()
        val retry = mutableListOf<Boolean>()
        repeat(3) { attempt ->
            assertNotNull(lifecycle.begin("owner", 42, attempt))
            lifecycle.analyzing("owner", 42)
            retry += lifecycle.deferred("owner", 42)
            now += (ReportLifecycle.BACKOFF_SECONDS * 1000L) shl attempt
        }
        assertEquals(listOf(true, true, false), retry)
        val failed = lifecycle.status("owner")!!
        assertEquals(ReportPhase.FAILED, failed.phase)
        assertEquals(3, failed.attempts)
        assertEquals(ReportLifecycle.RETRY_EXHAUSTED, failed.reason)
        assertEquals(1, host.requests.size)
        assertEquals(1, host.logs.count { it.startsWith("REPORT_RUN stage=analyzing") })
        assertEquals(2, host.logs.count { it.startsWith("REPORT_RETRY") })
        assertEquals(2, host.logs.count { it.startsWith("REPORT_FAILED stage=network_deferred") && it.contains("terminal=false") })
        assertEquals(1, host.logs.count { it.startsWith("REPORT_FAILED stage=retry_exhausted") })
        assertTrue(host.notices.isEmpty())
    }

    @Test fun persistedAttemptsSurviveRecreatedLifecycleAndPreventFourthExecution() {
        submit()
        repeat(3) { assertNotNull(lifecycle.begin("owner", 42, 0)) }
        val restored = ReportLifecycle(host) { now }
        assertNull(restored.begin("owner", 42, 0))
        assertEquals(3, restored.status("owner")!!.attempts)
        assertEquals(ReportPhase.FAILED, restored.status("owner")!!.phase)
    }

    @Test fun timeoutFailsWithoutStatusPollingAndLateCheckpointCannotWrite() {
        submit()
        lifecycle.begin("owner", 42, 0)
        host.notices += 42
        now += ReportLifecycle.TIMEOUT_MS
        assertTrue(lifecycle.expire("owner", 42))
        assertEquals(ReportPhase.FAILED, lifecycle.status("owner")!!.phase)
        assertEquals(ReportLifecycle.TIMEOUT_REASON, lifecycle.status("owner")!!.reason)
        assertTrue(host.notices.isEmpty())
        assertFalse(lifecycle.expire("owner", 42))
        assertThrows(CancellationException::class.java) {
            lifecycle.progress("owner", 42) { error("late result was written") }
        }
        assertEquals(1, host.logs.count { it.startsWith("REPORT_FAILED stage=timeout") })
    }

    @Test fun onlySuccessfulCheckpointExtendsFiveMinuteDeadline() {
        submit()
        now += ReportLifecycle.TIMEOUT_MS - 1
        lifecycle.begin("owner", 42, 0)
        assertEquals(10_000L, lifecycle.status("owner")!!.lastProgressAt)
        lifecycle.progress("owner", 42) {}
        assertEquals(now, lifecycle.status("owner")!!.lastProgressAt)
        now += ReportLifecycle.TIMEOUT_MS - 1
        assertFalse(lifecycle.expire("owner", 42))
        now++
        assertTrue(lifecycle.expire("owner", 42))
    }

    @Test fun cancelAndResumeRequireExplicitCommandsAndClearNotifications() {
        submit()
        host.notices += 42
        lifecycle.cancel("owner", 42)
        assertTrue(host.notices.isEmpty())
        repeat(20) { lifecycle.status("owner") }
        assertEquals(1, host.requests.size)
        lifecycle.resume("owner", 42) { it.copy(id = 43) }
        assertEquals(2, host.requests.size)
        assertTrue(host.notices.isEmpty())
        assertEquals(0, lifecycle.status("owner")!!.attempts)
        lifecycle.cancel("owner", 42)
        assertEquals(ReportPhase.ACTIVE, lifecycle.status("owner")!!.phase)
    }

    @Test fun failedOutputDoesNotAdvanceProgressAndResumeKeepsDraftWhileRegenerateReplacesIt() {
        submit()
        now += 1000
        lifecycle.progress("owner", 42) {}
        val lastCheckpoint = lifecycle.status("owner")!!.lastProgressAt
        now += 1000
        lifecycle.fail("owner", 42, "报告 JSON 语法解析失败", "execute")
        assertEquals(lastCheckpoint, lifecycle.status("owner")!!.lastProgressAt)
        val resumed = lifecycle.resume("owner", 42) { it.copy(id = 43) }!!
        assertEquals(42, resumed.draft)
        lifecycle.cancel("owner", 43)
        val restarted = lifecycle.submit("owner", 43, "friend", "all:all") { newRun(44) }
        assertEquals(44, restarted.draft)
        assertEquals(listOf(42, 43, 44), host.requests.map { it.workSpec.input.getInt("ticket", 0) })
        assertTrue(ReportRetryActions.explanation.contains("只重试未完成部分"))
        assertTrue(ReportRetryActions.explanation.contains("从第一批开始"))
    }

    @Test fun attemptCleanupRetainsActiveNotificationAndOnlyClearsFinishedTask() {
        submit()
        host.notices += 42
        repeat(5) { lifecycle.finishAttempt("owner", 42) { host.notices += it.id } }
        assertEquals(setOf(42), host.notices)
        assertEquals(0, host.stops)
        lifecycle.fail("owner", 42, "报告字段缺失", "execute")
        lifecycle.finishAttempt("owner", 42) { error("finished task was republished") }
        assertTrue(host.notices.isEmpty())
    }

    @Test fun watchdogCancelsSuspendedExecutionAndRunsCleanup() = runBlocking {
        var cleanedUp = false
        val error = try {
            withReportProgressTimeout(remaining = { 0L }) {
                try { awaitCancellation() } finally { cleanedUp = true }
            }
            null
        } catch (e: ReportProgressTimeout) { e }
        assertNotNull(error)
        assertTrue(cleanedUp)
    }

    @Test fun watchdogAllowsCompletedExecution() = runBlocking {
        assertEquals("saved", withReportProgressTimeout(remaining = { ReportLifecycle.TIMEOUT_MS }) { "saved" })
    }

    @Test fun watchdogDelayContinuesWhileExecutionIsSuspendedWaitingForCallback() = runBlocking {
        var checks = 0
        var cleanedUp = false
        val error = try {
            kotlinx.coroutines.withTimeout(5000) {
                withReportProgressTimeout(remaining = { if (checks++ == 0) 20L else 0L }) {
                    try { awaitCancellation() } finally { cleanedUp = true }
                }
            }
            null
        } catch (e: ReportProgressTimeout) { e }
        assertNotNull(error)
        assertEquals(2, checks)
        assertTrue(cleanedUp)
    }
}
