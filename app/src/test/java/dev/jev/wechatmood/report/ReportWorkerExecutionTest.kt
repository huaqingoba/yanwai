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
            return operation(progress)
        }
        override fun fail(owner: String, ticket: Int, reason: String, stage: String) = lifecycle.fail(owner, ticket, reason, stage)
        override fun cancelled(owner: String, ticket: Int) { current = current?.copy(phase = ReportPhase.CANCELLED) }
        override fun clear(ticket: Int) { notices -= ticket }
        override fun read(owner: String) = current
        override fun save(owner: String, run: ReportRun) { current = ReportRun.read(run.json()) }
        override fun enqueue(owner: String, run: ReportRun) = error("Worker execution must not enqueue")
        override fun stop(owner: String, run: ReportRun) {}
        override fun progress(owner: String, run: ReportRun) { notices += run.id }
        override fun changed() {}
        override fun log(message: String) { logs += message }
    }

    @Test fun doWorkRetriesTwiceThenFailsOnThirdNetworkFailureAndClearsEveryNotification() = runBlocking {
        val host = Host().apply { operation = { ReportExecution.RETRY } }
        val results = (0..2).map { attempt ->
            ReportWorker(context, parameters(attempt), host).doWork().also { assertTrue(host.notices.isEmpty()) }
        }
        assertEquals(listOf(ListenableWorker.Result.retry(), ListenableWorker.Result.retry(), ListenableWorker.Result.failure()), results)
        assertEquals(3, host.executions)
        assertEquals(ReportPhase.FAILED, host.current!!.phase)
        assertEquals(ReportLifecycle.RETRY_EXHAUSTED, host.current!!.reason)
        assertEquals(1, host.logs.count { it.startsWith("REPORT_RUN stage=analyzing") })
        assertEquals(ListenableWorker.Result.failure(), ReportWorker(context, parameters(3), host).doWork())
        assertEquals(3, host.executions)
    }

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
