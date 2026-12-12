package dev.jev.wechatmood.report

import dev.jev.wechatmood.reply.ReplyFailureKind
import dev.jev.wechatmood.reply.ReplyHttpClient
import dev.jev.wechatmood.reply.ReplyRequestFailure
import dev.jev.wechatmood.reply.ReplySettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Request
import okhttp3.Response
import okio.Timeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.Collections

class ReportExecutionGuardTest {
    private class Host(val timer: FakeReportTimer) : ReportLifecycle.Host {
        @Volatile var run = ReportRun(42, 42, ReportPhase.ACTIVE, "friend", "林", 82, "model", attempts = 1)
        val logs = Collections.synchronizedList(mutableListOf<String>())
        val errors = Collections.synchronizedList(mutableListOf<Exception>())
        val lifecycle = ReportLifecycle(this, timer::now)
        var offline = false
        override fun read(owner: String) = run
        override fun save(owner: String, run: ReportRun) { this.run = ReportRun.read(run.json()) }
        override fun enqueue(owner: String, run: ReportRun) = error("unexpected enqueue")
        override fun stop(owner: String, run: ReportRun) {}
        override fun clear(ticket: Int) {}
        override fun progress(owner: String, run: ReportRun) {}
        override fun changed() {}
        override fun log(message: String) { logs += message }
        suspend fun execute(block: suspend () -> Unit) = executeReportAttempt(
            fail = { reason, stage -> lifecycle.fail("owner", 42, reason, stage) },
            networkDeferred = { offline }, deferred = { lifecycle.deferred("owner", 42) },
            failureReason = { it.message ?: "failed" }, logError = { errors += it }, timer = timer
        ) { withReportProgressTimeout({ lifecycle.remaining("owner", 42) }, block) }
    }

    private class PendingCall(private val request: Request, private val started: CompletableDeferred<PendingCall>) : Call {
        lateinit var callback: Callback
        val cancelled = CompletableDeferred<Unit>()
        override fun request() = request
        override fun execute(): Response = error("expected enqueue")
        override fun enqueue(responseCallback: Callback) { callback = responseCallback; started.complete(this) }
        override fun cancel() { cancelled.complete(Unit) }
        override fun isExecuted() = ::callback.isInitialized
        override fun isCanceled() = cancelled.isCompleted
        override fun timeout() = Timeout.NONE
        override fun clone(): Call = error("unexpected retry")
    }

    @Test fun neverReturningHttpFailsAtThreeMinutesCancelsCallAndReturnsTimeout() = runBlocking<Unit> {
        val timer = FakeReportTimer()
        val host = Host(timer)
        val started = CompletableDeferred<PendingCall>()
        val calls = ReportLlmCalls(42, 1, host::log, timer)
        val http = ReplyHttpClient(Call.Factory { request -> PendingCall(request, started) },
            recordUsage = { _, _ -> }, observer = calls)
        val outcome = async {
            try { host.execute {
                http.request(ReplySettings.fromInput("https://example.invalid/v1", "fake-key", "model"),
                    JSONObject(), singleAttempt = true) { it }
            } } finally { calls.close() }
        }
        val pending = withTimeout(5000) { started.await() }
        timer.advanceBy(ReportHardTimeout.TIMEOUT_MS - 1)
        assertEquals(ReportPhase.ACTIVE, host.run.phase)
        assertFalse(outcome.isCompleted)
        assertEquals(11, host.logs.count { it.startsWith("REPORT_HEARTBEAT") })
        timer.advanceBy(1)
        // Failure was persisted on the timer thread, without waiting for HTTP cancellation/cleanup.
        assertEquals(ReportPhase.FAILED, host.run.phase)
        assertEquals(ReportHardTimeout.REASON, host.run.reason)
        assertEquals(ReportExecution.TIMEOUT, withTimeout(5000) { outcome.await() })
        withTimeout(5000) { pending.cancelled.await() }
        assertEquals(1, host.logs.count { it.startsWith("REPORT_FAILED stage=hard_timeout ticket=42") })
        assertTrue(host.errors.single() is ReportHardTimeout)
        assertEquals(0L, host.run.lastProgressAt)
        assertEquals(0, timer.pending())
        val count = host.logs.size
        pending.callback.onFailure(pending, java.io.IOException("late callback"))
        timer.advanceBy(ReportLifecycle.TIMEOUT_MS)
        assertEquals(count, host.logs.size)
        assertThrows(CancellationException::class.java) {
            host.lifecycle.progress("owner", 42) { fail("late checkpoint published") }
        }
    }

    @Test fun hardDeadlineDoesNotExtendWhenCheckpointsAndHeartbeatsContinue() = runBlocking {
        val timer = FakeReportTimer()
        val host = Host(timer)
        val started = CompletableDeferred<Unit>()
        val outcome = async { host.execute { started.complete(Unit); awaitCancellation() } }
        withTimeout(5000) { started.await() }
        repeat(2) {
            timer.advanceBy(60_000)
            host.lifecycle.progress("owner", 42) {}
        }
        assertEquals(ReportLifecycle.TIMEOUT_MS, host.lifecycle.remaining("owner", 42))
        timer.advanceBy(60_000)
        assertEquals(ReportExecution.TIMEOUT, withTimeout(5000) { outcome.await() })
        assertEquals(120_000L, host.run.lastProgressAt)
        assertEquals(ReportHardTimeout.REASON, host.run.reason)
    }

    @Test fun timeoutReturnsBeforeNonCancellableCleanupAndLatePublicationIsRejected() = runBlocking {
        val timer = FakeReportTimer()
        val host = Host(timer)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Unit>()
        val latePublication = CompletableDeferred<Result<ReportRun>>()
        val outcome = async { host.execute {
            try { withContext(NonCancellable) {
                started.complete(Unit)
                release.await()
                latePublication.complete(runCatching { host.lifecycle.active("owner", 42) })
            } } finally { finished.complete(Unit) }
        } }
        try {
            withTimeout(5000) { started.await() }
            timer.advanceBy(ReportHardTimeout.TIMEOUT_MS)
            assertEquals(ReportExecution.TIMEOUT, withTimeout(5000) { outcome.await() })
            assertFalse(finished.isCompleted)
            assertEquals(ReportPhase.FAILED, host.run.phase)
        } finally {
            release.complete(Unit)
            withTimeout(5000) { finished.await() }
        }
        assertTrue(withTimeout(5000) { latePublication.await() }.exceptionOrNull() is CancellationException)
    }

    @Test fun ordinaryNetworkAndParseErrorsAlwaysPersistAndLogFailure() = runBlocking {
        for (error in listOf(IllegalStateException("disk unavailable"),
            ReplyRequestFailure(ReplyFailureKind.NETWORK), ReplyRequestFailure(ReplyFailureKind.REPORT_JSON))) {
            val timer = FakeReportTimer()
            val host = Host(timer)
            assertEquals(ReportExecution.FAILURE, host.execute { throw error })
            assertEquals(ReportPhase.FAILED, host.run.phase)
            assertEquals(1, host.errors.size)
            assertEquals(error.javaClass, host.errors.single().javaClass)
            assertEquals(error.message, host.errors.single().message)
            assertEquals(1, host.logs.count { it.startsWith("REPORT_FAILED stage=execute") })
            assertEquals(0, timer.pending())
        }
    }

    @Test fun deferredNetworkBranchLogsErrorAndRetryAndEventuallyFailureWithoutChangingRetryPolicy() = runBlocking {
        val host = Host(FakeReportTimer()).apply { offline = true }
        val error = ReplyRequestFailure(ReplyFailureKind.NETWORK)
        assertEquals(ReportExecution.RETRY, host.execute { throw error })
        assertEquals(listOf(error), host.errors)
        assertTrue(host.logs.any { it.startsWith("REPORT_RETRY stage=network_deferred") })
        assertTrue(host.logs.any { it.startsWith("REPORT_FAILED stage=network_deferred") && it.contains("terminal=false") })
        assertEquals(ReportPhase.ACTIVE, host.run.phase)
        host.run = host.run.copy(attempts = ReportLifecycle.MAX_ATTEMPTS)
        assertEquals(ReportExecution.FAILURE, host.execute { throw error })
        assertEquals(2, host.errors.size)
        assertEquals(ReportPhase.FAILED, host.run.phase)
        assertTrue(host.logs.any { it.startsWith("REPORT_FAILED stage=retry_exhausted") })
    }

    @Test fun successAndExternalCancellationRemoveDeadlineWithoutReportingFailure() = runBlocking {
        val timer = FakeReportTimer()
        val host = Host(timer)
        assertEquals(ReportExecution.SUCCESS, host.execute {})
        assertEquals(0, timer.pending())
        val started = CompletableDeferred<Unit>()
        val outcome = async { host.execute { started.complete(Unit); awaitCancellation() } }
        withTimeout(5000) { started.await() }
        outcome.cancelAndJoin()
        timer.advanceBy(ReportHardTimeout.TIMEOUT_MS)
        assertEquals(0, timer.pending())
        assertTrue(host.logs.isEmpty())
        assertTrue(host.errors.isEmpty())
    }

    @Test fun progressTimeoutRetainsSeparateTimeoutStageAndSemantics() = runBlocking {
        val host = Host(FakeReportTimer())
        assertEquals(ReportExecution.TIMEOUT, host.execute { throw ReportProgressTimeout() })
        assertEquals(ReportLifecycle.TIMEOUT_REASON, host.run.reason)
        assertTrue(host.logs.single().startsWith("REPORT_FAILED stage=timeout"))
    }
}
