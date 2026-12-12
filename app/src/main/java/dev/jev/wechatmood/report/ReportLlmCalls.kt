package dev.jev.wechatmood.report

import dev.jev.wechatmood.reply.ReplyHttpClient
import dev.jev.wechatmood.reply.ReplyRequestFailure
import kotlinx.coroutines.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** Only local types, status codes and dispatcher counts enter diagnostics; never model text/keys. */
internal class ReportLlmCalls(private val ticket: Int, private val runAttempt: Int,
    private val log: (String) -> Unit, private val timer: ReportTimer = ReportSystemTimer) : ReplyHttpClient.Observer, AutoCloseable {
    private val sequence = AtomicInteger()
    private val traces = ConcurrentHashMap.newKeySet<Trace>()
    private var closed = false

    @Synchronized override fun begin(attempt: Int, dispatchState: () -> String): ReplyHttpClient.Observer.Trace {
        if (closed) throw CancellationException("报告调用已结束")
        return Trace("ticket=$ticket attempt=$attempt run_attempt=$runAttempt call=${sequence.incrementAndGet()}", dispatchState)
            .also { traces += it }
    }

    @Synchronized override fun close() {
        closed = true
        traces.toList().forEach {
            it.error(CancellationException("报告调用已结束"))
            it.close()
        }
    }

    private inner class Trace(private val identity: String, private val dispatchState: () -> String) : ReplyHttpClient.Observer.Trace {
        private val started = timer.now()
        private var phase = "request"
        private var closed = false
        private var terminal = false
        private var heartbeat: ReportTimer.Task? = null
        init {
            log("REPORT_LLM_CALL stage=begin $identity ${dispatchState()}")
            scheduleHeartbeat()
        }
        private fun elapsed() = (timer.now() - started).coerceAtLeast(0L) / 1000
        private fun scheduleHeartbeat() {
            heartbeat = timer.after(HEARTBEAT_MS) {
                synchronized(this) {
                    if (!closed && !terminal) {
                        log("REPORT_HEARTBEAT $identity elapsed=${elapsed()}s phase=$phase ${dispatchState()}")
                        scheduleHeartbeat()
                    }
                }
            }
        }
        @Synchronized override fun event(stage: String) {
            if (closed || terminal) return
            phase = when (stage.substringBefore(' ')) {
                "enqueue" -> "http"
                "headers" -> "body"
                "done" -> "parse"
                else -> phase
            }
            log("REPORT_LLM_CALL stage=$stage $identity elapsed=${elapsed()}s")
            if (stage == "parsed") terminal = true
        }
        @Synchronized override fun error(error: Throwable) {
            if (closed || terminal) return
            terminal = true
            val reason = if (error is ReplyRequestFailure) error.diagnostic else "reason=${error.javaClass.simpleName}"
            val cause = error.cause?.let { " cause=${it.javaClass.simpleName}" }.orEmpty()
            val failedPhase = if (error is ReplyRequestFailure && error.httpStatus != null) "response" else phase
            log("REPORT_LLM_CALL stage=error $identity phase=$failedPhase $reason$cause elapsed=${elapsed()}s")
        }
        @Synchronized override fun close() {
            closed = true
            heartbeat?.cancel()
            traces -= this
        }
    }

    companion object { const val HEARTBEAT_MS = 15_000L }
}
