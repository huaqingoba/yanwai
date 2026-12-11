package dev.jev.wechatmood.report

import android.content.Context
import android.content.ContextWrapper
import androidx.work.Data
import androidx.work.ForegroundUpdater
import androidx.work.ListenableWorker
import androidx.work.ProgressUpdater
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.impl.utils.futures.SettableFuture
import androidx.work.impl.utils.taskexecutor.SerialExecutor
import androidx.work.impl.utils.taskexecutor.TaskExecutor
import dev.jev.wechatmood.reply.ReplyHttpClient
import dev.jev.wechatmood.reply.ReplyMessage
import dev.jev.wechatmood.reply.ReplySettings
import dev.jev.wechatmood.usage.ChatKind
import dev.jev.wechatmood.usage.UsageScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.UUID
import java.util.concurrent.Executor

/** Executes the real doWork(), with Android scheduling/notifications replaced at the boundary. */
class ReportWorkerExecutionTest {
    @get:Rule val temp = TemporaryFolder()
    private val run = ReportRun(83, 83, ReportPhase.ACTIVE, "friend", "林", 16, "model")
    private val context = ContextWrapper(null)
    private val serial = object : SerialExecutor {
        override fun execute(command: Runnable) = command.run()
        override fun hasPendingTasks() = false
    }
    private val executor = object : TaskExecutor {
        override fun getMainThreadExecutor(): Executor = serial
        override fun getSerialTaskExecutor(): SerialExecutor = serial
    }
    private fun complete() = SettableFuture.create<Void>().apply { set(null) }
    private fun parameters(attempt: Int, input: Data = ReportWorker.inputData("owner", run)) = WorkerParameters(
        UUID.randomUUID(), input, emptyList(), WorkerParameters.RuntimeExtras(), attempt, 0, serial, executor,
        WorkerFactory.getDefaultWorkerFactory(), ProgressUpdater { _, _, _ -> complete() },
        ForegroundUpdater { _, _, _ -> complete() })

    private inner class Host : ReportWorker.Host, ReportLifecycle.Host {
        var current: ReportRun? = run.copy(lastProgressAt = System.currentTimeMillis())
        var executions = 0
        var begins = 0
        var clears = 0
        var stops = 0
        val retryDelays = mutableListOf<Int>()
        val notices = mutableSetOf<Int>()
        val logs = mutableListOf<String>()
        val lifecycle = ReportLifecycle(this)
        var operation: suspend (suspend () -> Unit) -> ReportExecution = { ReportExecution.SUCCESS }
        override fun begin(owner: String, ticket: Int, attempt: Int): Boolean {
            begins++
            return lifecycle.begin(owner, ticket, attempt) != null
        }
        override suspend fun foreground(owner: String, ticket: Int) { notices += ticket }
        override suspend fun execute(owner: String, ticket: Int, progress: suspend () -> Unit): ReportExecution {
            executions++
            lifecycle.analyzing(owner, ticket)
            return operation(progress).also {
                if (it == ReportExecution.SUCCESS) current = null // The module has published and removed the job.
                if (it == ReportExecution.FAILURE) lifecycle.fail(owner, ticket, "failed", "execute")
            }
        }
        override fun fail(owner: String, ticket: Int, reason: String, stage: String) = lifecycle.fail(owner, ticket, reason, stage)
        override fun cancelled(owner: String, ticket: Int) { current = current?.copy(phase = ReportPhase.CANCELLED) }
        override fun clear(ticket: Int) { notices -= ticket; clears++ }
        override fun finished(owner: String, ticket: Int) = lifecycle.finishAttempt(owner, ticket) { notices += it.id }
        override suspend fun retryDelay(attempt: Int) {
            assertEquals(setOf(run.id), notices)
            assertEquals(0, clears)
            retryDelays += attempt
        }
        override fun read(owner: String) = current
        override fun save(owner: String, run: ReportRun) { current = ReportRun.read(run.json()) }
        override fun enqueue(owner: String, run: ReportRun) = error("Worker execution must not enqueue")
        override fun stop(owner: String, run: ReportRun) { stops++ }
        override fun progress(owner: String, run: ReportRun) { notices += run.id }
        override fun changed() {}
        override fun log(message: String) { logs += message }
    }

    @Test fun doWorkKeepsForegroundDuringBackoffAndClearsOnlyAfterThirdNetworkFailure() = runBlocking {
        val host = Host().apply { operation = { ReportExecution.RETRY } }
        assertEquals(ListenableWorker.Result.failure(), ReportWorker(context, parameters(0), host).doWork())
        assertTrue(host.notices.isEmpty())
        assertEquals(listOf(0, 1), host.retryDelays)
        assertEquals(3, host.executions)
        assertEquals(ReportPhase.FAILED, host.current!!.phase)
        assertEquals(ReportLifecycle.RETRY_EXHAUSTED, host.current!!.reason)
        assertEquals(1, host.logs.count { it.startsWith("REPORT_RUN stage=analyzing") })
        assertEquals(ListenableWorker.Result.failure(), ReportWorker(context, parameters(3), host).doWork())
        assertEquals(3, host.executions)
    }

    @Test fun closingDrawerOnlyCancelsStatusSubscriptionAndWorkerStillWritesReport() = runBlocking {
        val drawer = CoroutineScope(coroutineContext + SupervisorJob(coroutineContext[kotlinx.coroutines.Job]))
        var dismissed = 0
        val panel = ReportPanelSession(drawer) { dismissed++ }
        val watcher = panel.scope.launch(start = CoroutineStart.UNDISPATCHED) { awaitCancellation() }
        val started = CompletableDeferred<Unit>()
        val continueWork = CompletableDeferred<Unit>()
        val work = ReportWork(temp.newFolder())
        val files = temp.newFolder()
        val host = Host().apply {
            operation = { progress ->
                started.complete(Unit)
                continueWork.await()
                val input = ReportInput(ReportSample("friend", ReportRange.fixed.last(), 0, emptyList()), UsageScope.unknown)
                work.generate(input, ReplySettings.empty(), ReplyHttpClient(callFactoryNoNetwork)) { file, json ->
                    lifecycle.progress("owner", run.id) { ReportWork.write(file, json) }
                    progress()
                }
                ReportStore.receive(files, "a".repeat(64), work.result.readText())
                ReportExecution.SUCCESS
            }
        }
        val worker = async { ReportWorker(context, parameters(0), host).doWork() }
        started.await()
        panel.close()
        drawer.cancel()
        assertTrue(watcher.isCancelled)
        assertEquals(1, dismissed)
        assertTrue(worker.isActive)
        assertTrue(ReportWorker.isRunning(run.id))
        assertEquals(ReportPhase.ACTIVE, host.current!!.phase)
        assertEquals(0, host.clears)
        assertEquals(0, host.stops)
        assertEquals(setOf(run.id), host.notices)
        continueWork.complete(Unit)
        assertEquals(ListenableWorker.Result.success(), worker.await())
        assertEquals(1, ReportStore.list(files).size)
        assertTrue(work.result.isFile)
        assertEquals(1, host.clears)
        assertTrue(host.notices.isEmpty())
        assertFalse(ReportWorker.isRunning(run.id))
    }

    private val callFactoryNoNetwork = okhttp3.Call.Factory { error("unexpected network") }

    @Test fun doWorkWithInvalidInputNeverStartsExecutionOrNotification() = runBlocking {
        val host = Host()
        assertEquals(ListenableWorker.Result.failure(), ReportWorker(context, parameters(0, Data.EMPTY), host).doWork())
        assertEquals(0, host.begins)
        assertEquals(0, host.executions)
        assertTrue(host.notices.isEmpty())
    }

    @Test fun doWorkClearsNotificationAndPersistsFailureWhenExecutionThrows() = runBlocking {
        val host = Host().apply { operation = { throw IllegalStateException("disk unavailable") } }
        assertEquals(ListenableWorker.Result.failure(), ReportWorker(context, parameters(0), host).doWork())
        assertEquals(ReportPhase.FAILED, host.current!!.phase)
        assertTrue(host.notices.isEmpty())
    }

    @Test fun doWorkClearsNotificationOnCancellation() = runBlocking {
        val host = Host().apply { operation = { throw CancellationException("cancelled") } }
        try { ReportWorker(context, parameters(0), host).doWork(); fail("cancellation was swallowed") }
        catch (_: CancellationException) {}
        assertEquals(ReportPhase.CANCELLED, host.current!!.phase)
        assertTrue(host.notices.isEmpty())
    }

    @Test fun doWorkReadsFrozenSnapshotCallsLlmAndWritesResultForSixteenMessages() = runBlocking {
        val input = ReportInput(ReportSample("friend", ReportRange.fixed.last(), 16,
            (1L..16).map { ReplyMessage(it, if (it % 2 == 0L) "我" else "林", it, "周六见$it") }),
            UsageScope(ChatKind.PRIVATE, "contact-key", "林", "关系分析报告"))
        val work = ReportWork(temp.newFolder())
        ReportWork.write(work.input, input::writeTo)
        MockWebServer().use { server ->
            val reasons = JSONObject()
            val result = JSONObject().put("insufficient_reasons", reasons)
            for (key in listOf("initiative", "beloved", "cold", "symmetry", "power", "attachment", "sternberg", "danger", "advice")) {
                result.put(key, JSONObject.NULL)
                reasons.put(key, "双方没有就后续计划给出可以核对的回应")
            }
            result.put("summary", JSONObject().put("text", "双方在核对时间").put("evidence_ids", JSONArray().put("1")))
            server.enqueue(MockResponse().setBody(JSONObject().put("choices", JSONArray().put(JSONObject()
                .put("finish_reason", "stop").put("message", JSONObject().put("content", result.toString())))).toString()))
            val host = Host().apply {
                operation = { progress ->
                    assertEquals(setOf(83), notices)
                    val frozen = work.input.bufferedReader().use(ReportInput::readFrom)
                    val settings = ReplySettings.fromInput(server.url("/v1").toString(), "test-key", "chat-model")
                    work.generate(frozen, settings, ReplyHttpClient(recordUsage = { _, _ -> })) { file, json ->
                        lifecycle.progress("owner", 83) { ReportWork.write(file, json) }
                        progress()
                    }
                    ReportExecution.SUCCESS
                }
            }
            assertEquals(ListenableWorker.Result.success(), ReportWorker(context, parameters(0), host).doWork())
            assertEquals(1, host.executions)
            assertEquals(1, server.requestCount)
            assertEquals(16, JSONObject(work.result.readText()).getInt("actual_count"))
            assertTrue(host.notices.isEmpty())
        }
    }
}
