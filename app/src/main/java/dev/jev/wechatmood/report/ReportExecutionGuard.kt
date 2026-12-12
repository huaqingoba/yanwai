package dev.jev.wechatmood.report

import dev.jev.wechatmood.reply.ReplyFailureKind
import dev.jev.wechatmood.reply.ReplyRequestFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Independent of OkHttp's queue, coroutine dispatchers and the progress/checkpoint deadline. */
internal interface ReportTimer {
    fun now(): Long
    fun after(millis: Long, action: () -> Unit): Task
    fun interface Task { fun cancel() }
}

internal object ReportSystemTimer : ReportTimer {
    private val executor = ScheduledThreadPoolExecutor(1) { runnable ->
        Thread(runnable, "report-watchdog").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }
    override fun now() = System.nanoTime() / 1_000_000L
    override fun after(millis: Long, action: () -> Unit): ReportTimer.Task {
        val future = executor.schedule(action, millis, TimeUnit.MILLISECONDS)
        return ReportTimer.Task { future.cancel(false) }
    }
}

internal class ReportHardTimeout : Exception(REASON) {
    companion object {
        const val TIMEOUT_MS = 3 * 60 * 1000L
        const val REASON = "模型服务未在 3 分钟内返回，可换个模型或稍后重试"
    }
}

/**
 * Persist failure BEFORE cancellation. A structured withTimeout/coroutineScope alone would
 * wait for an uncooperative child to finish, leaving both the panel and the Worker stuck.
 * This boundary owns/cancels its operation without joining it. Late checkpoints/publication
 * must still pass ReportLifecycle.active(), so a failed ticket cannot publish a late result.
 */
internal suspend fun <T> withReportHardTimeout(timer: ReportTimer = ReportSystemTimer,
    onTimeout: () -> Unit, block: suspend () -> T): T = suspendCancellableCoroutine { continuation ->
    val settled = AtomicBoolean()
    val deadline = AtomicReference<ReportTimer.Task?>()
    val operation = SupervisorJob()
    val scope = CoroutineScope(continuation.context + Dispatchers.IO + operation)
    val work = scope.launch(start = CoroutineStart.LAZY) {
        val result = runCatching { block() }
        if (settled.compareAndSet(false, true)) {
            deadline.get()?.cancel()
            continuation.resumeWith(result)
        }
        operation.cancel()
    }
    val task = timer.after(ReportHardTimeout.TIMEOUT_MS) {
        if (settled.compareAndSet(false, true)) {
            val error = ReportHardTimeout()
            try { onTimeout() }
            catch (failure: Throwable) { error.addSuppressed(failure) }
            finally {
                continuation.resumeWith(Result.failure(error))
                operation.cancel()
            }
        }
    }
    deadline.set(task)
    continuation.invokeOnCancellation {
        settled.set(true)
        task.cancel()
        operation.cancel()
    }
    if (settled.get()) task.cancel() else work.start()
}

/** Android and offline tests use the same timeout, failure and deferred-network branches. */
internal suspend fun executeReportAttempt(fail: (reason: String, stage: String) -> Unit,
    networkDeferred: () -> Boolean, deferred: () -> Boolean, failureReason: (Exception) -> String,
    logError: (Exception) -> Unit, timer: ReportTimer = ReportSystemTimer,
    block: suspend () -> Unit): ReportExecution {
    try {
        withReportHardTimeout(timer, onTimeout = { fail(ReportHardTimeout.REASON, "hard_timeout") }, block = block)
        return ReportExecution.SUCCESS
    } catch (e: ReportHardTimeout) {
        logError(e)
        return ReportExecution.TIMEOUT
    } catch (e: ReportProgressTimeout) {
        fail(ReportLifecycle.TIMEOUT_REASON, "timeout")
        return ReportExecution.TIMEOUT
    } catch (e: CancellationException) { throw e }
    catch (e: Exception) {
        currentCoroutineContext().ensureActive()
        // Log before any retry/return; the old deferred-network branch discarded this evidence.
        logError(e)
        if (e is ReplyRequestFailure && e.kind == ReplyFailureKind.NETWORK && networkDeferred()) {
            return if (deferred()) ReportExecution.RETRY else ReportExecution.FAILURE
        }
        fail(failureReason(e), "execute")
        return ReportExecution.FAILURE
    }
}
