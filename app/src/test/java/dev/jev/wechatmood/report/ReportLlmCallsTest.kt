package dev.jev.wechatmood.report

import dev.jev.wechatmood.reply.ReplyFailureKind
import dev.jev.wechatmood.reply.ReplyHttpClient
import dev.jev.wechatmood.reply.ReplyMessage
import dev.jev.wechatmood.reply.ReplyRequestFailure
import dev.jev.wechatmood.reply.ReplySettings
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Timeout
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.InterruptedIOException

class ReportLlmCallsTest {
    private val timer = FakeReportTimer()
    private val logs = mutableListOf<String>()
    private val calls = ReportLlmCalls(42, 2, logs::add, timer)
    private val settings = ReplySettings.fromInput("https://example.invalid/v1", "private-key", "model")

    @Test fun fakeClockEmitsEveryFifteenSecondsAndTracksHttpBodyAndParseSeparately() {
        var queued = 1
        val trace = calls.begin(1) { "running=5 queued=$queued" }
        trace.event("enqueue")
        timer.advanceBy(14_999)
        assertTrue(logs.none { it.startsWith("REPORT_HEARTBEAT") })
        timer.advanceBy(1)
        assertTrue(logs.last().contains("ticket=42 attempt=1 run_attempt=2 call=1 elapsed=15s phase=http running=5 queued=1"))
        queued = 0
        trace.event("headers http=200")
        timer.advanceBy(15_000)
        assertTrue(logs.last().contains("elapsed=30s phase=body running=5 queued=0"))
        trace.event("done http=200")
        timer.advanceBy(15_000)
        assertTrue(logs.last().contains("elapsed=45s phase=parse"))
        trace.close()
        val count = logs.size
        timer.advanceBy(60_000)
        assertEquals(count, logs.size)
        assertEquals(0, timer.pending())
    }

    @Test fun closingAttemptRemovesAllHeartbeatsAndSuppressesLateTransportEvents() {
        val trace = calls.begin(1) { "dispatcher=custom" }
        calls.begin(2) { "dispatcher=custom" }
        assertEquals(2, timer.pending())
        calls.close()
        val count = logs.size
        trace.event("done http=200")
        trace.error(IllegalStateException("late"))
        timer.advanceBy(ReportHardTimeout.TIMEOUT_MS)
        assertEquals(count, logs.size)
        assertEquals(0, timer.pending())
    }

    private fun client(action: (Call, Callback) -> Unit) = ReplyHttpClient(Call.Factory { request ->
        object : Call {
            override fun request() = request
            override fun execute(): Response = error("expected async enqueue")
            override fun enqueue(responseCallback: Callback) = action(this, responseCallback)
            override fun cancel() {}
            override fun isExecuted() = true
            override fun isCanceled() = false
            override fun timeout() = Timeout.NONE
            override fun clone(): Call = error("unexpected retry")
        }
    }, recordUsage = { _, _ -> }, observer = calls)

    private fun response(request: Request, body: String, code: Int = 200) = Response.Builder()
        .request(request).protocol(Protocol.HTTP_1_1).code(code).message("test")
        .body(body.toResponseBody("application/json".toMediaType())).build()

    @Test fun successfulExchangeLogsBeginHeadersDoneAndParsedInOrder() = runBlocking {
        val http = client { call, callback -> callback.onResponse(call, response(call.request(), "{\"ok\":true}")) }
        assertTrue(http.request(settings, JSONObject(), singleAttempt = true) { JSONObject(it).getBoolean("ok") })
        assertEquals(listOf("begin", "enqueue", "headers", "done", "parsed"),
            logs.map { it.substringAfter("stage=").substringBefore(' ') })
        assertEquals(0, timer.pending())
    }

    @Test fun returnedBodyWithInvalidReportLogsDoneThenParseErrorForBothExistingRetries() = runBlocking {
        val body = "{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"content\":\"{invalid}\"}}]}"
        var requests = 0
        val http = client { call, callback ->
            requests++
            callback.onResponse(call, response(call.request(), body))
        }
        val sample = ReportSample("friend", ReportRange.fixed.last(), 10,
            (1L..10).map { ReplyMessage(it, "我", it, "原始消息") })
        val error = try {
            ReportAnalyzer.analyze(sample, "林", settings, http)
            error("invalid report was accepted")
        } catch (e: ReplyRequestFailure) { e }
        assertEquals(ReplyFailureKind.REPORT_JSON, error.kind)
        assertEquals(1, error.retryCount)
        assertEquals(2, requests)
        assertEquals(2, logs.count { it.startsWith("REPORT_LLM_CALL stage=done http=200") })
        assertEquals(2, logs.count { it.contains("stage=error") && it.contains("phase=parse reason=REPORT_JSON") })
        assertTrue(logs.any { it.startsWith("REPORT_LLM_CALL stage=begin ticket=42 attempt=1 run_attempt=2 call=1") })
        assertTrue(logs.any { it.startsWith("REPORT_LLM_CALL stage=begin ticket=42 attempt=2 run_attempt=2 call=2") })
        assertEquals(0, timer.pending())
        assertTrue(logs.none { it.contains("private-key") || it.contains("invalid}") || it.contains("原始消息") })
    }

    @Test fun transportTimeoutKeepsIOExceptionTypeAndLogsErrorWithoutDoneOrParsing() = runBlocking {
        val cause = InterruptedIOException("timeout with private provider details")
        val http = client { call, callback -> callback.onFailure(call, cause) }
        val error = try {
            http.request(settings, JSONObject(), singleAttempt = true) { fail("unexpected parse") }
            error("network error swallowed")
        } catch (e: ReplyRequestFailure) { e }
        assertEquals(ReplyFailureKind.NETWORK, error.kind)
        assertSame(cause, error.cause)
        assertTrue(logs.last().contains("stage=error"))
        assertTrue(logs.last().contains("phase=http reason=NETWORK cause=InterruptedIOException"))
        assertTrue(logs.none { it.contains("stage=done") || it.contains("private provider details") })
        assertEquals(0, timer.pending())
    }

    @Test fun bodyReadTimeoutLogsBodyPhaseAndPreservesIOExceptionCause() = runBlocking {
        val cause = java.net.SocketTimeoutException("private upstream detail")
        val source = object : ForwardingSource(Buffer()) {
            override fun read(sink: Buffer, byteCount: Long): Long = throw cause
        }.buffer()
        val body = object : ResponseBody() {
            override fun contentType() = "application/json".toMediaType()
            override fun contentLength() = -1L
            override fun source() = source
        }
        val http = client { call, callback ->
            callback.onResponse(call, response(call.request(), "").newBuilder().body(body).build())
        }
        val error = try {
            http.request(settings, JSONObject(), singleAttempt = true) { fail("unexpected parse") }
            error("body timeout swallowed")
        } catch (e: ReplyRequestFailure) { e }
        assertSame(cause, error.cause)
        assertTrue(logs.last().contains("phase=body reason=NETWORK cause=SocketTimeoutException"))
        assertTrue(logs.none { it.contains("stage=done") || it.contains("private upstream detail") })
        assertEquals(0, timer.pending())
    }

    @Test fun httpRejectionLogsReceivedResponseAndResponseFailureWithoutParsing() = runBlocking {
        val http = client { call, callback -> callback.onResponse(call, response(call.request(), "service unavailable", 503)) }
        val error = try {
            http.request(settings, JSONObject(), singleAttempt = true) { fail("unexpected parse") }
            error("HTTP failure swallowed")
        } catch (e: ReplyRequestFailure) { e }
        assertEquals(ReplyFailureKind.SERVICE, error.kind)
        assertTrue(logs.any { it.contains("stage=done http=503") })
        assertTrue(logs.last().contains("phase=response reason=SERVICE http=503"))
        assertEquals(0, timer.pending())
    }
}
