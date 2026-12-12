package dev.jev.wechatmood.report

import kotlinx.coroutines.CancellationException

/** State transitions shared by the Android adapter and the offline lifecycle tests. */
internal class ReportLifecycle(private val host: Host, private val now: () -> Long = System::currentTimeMillis) {
    interface Host {
        fun read(owner: String): ReportRun?
        fun save(owner: String, run: ReportRun)
        fun enqueue(owner: String, run: ReportRun)
        fun stop(owner: String, run: ReportRun)
        fun clear(ticket: Int)
        fun progress(owner: String, run: ReportRun)
        fun changed()
        fun log(message: String)
    }

    // A status read must have no side effects, including timeout recovery or notification writes.
    fun status(owner: String): ReportRun? = host.read(owner)

    fun finishAttempt(owner: String, ticket: Int, waiting: (ReportRun) -> Unit) {
        val run = host.read(owner)?.takeIf { it.accepts(ticket) }
        if (run == null) host.clear(ticket) else waiting(run)
    }

    fun submit(owner: String, expected: Int, talker: String, range: String, prepare: (ReportRun?) -> ReportRun): ReportRun {
        val old = host.read(owner)
        if (old?.phase == ReportPhase.ACTIVE && old.talker == talker && old.rangeKey == range) return old
        check(old?.phase != ReportPhase.ACTIVE && (old?.id ?: 0) == expected) { "报告状态已变化，请重新打开面板" }
        val run = prepare(old).copy(lastProgressAt = now())
        host.save(owner, run)
        old?.let { host.stop(owner, it); host.clear(it.id) }
        host.enqueue(owner, run)
        host.changed()
        return run
    }

    fun resume(owner: String, ticket: Int, prepare: (ReportRun) -> ReportRun): ReportRun? {
        val old = host.read(owner) ?: return null
        if (old.id != ticket || old.phase == ReportPhase.ACTIVE) return old
        val run = prepare(old).copy(phase = ReportPhase.ACTIVE, reason = "", attempts = 0,
            analyzingLogged = false, lastProgressAt = now())
        host.save(owner, run)
        host.stop(owner, old)
        host.clear(old.id)
        host.enqueue(owner, run)
        host.changed()
        return run
    }

    fun cancel(owner: String, ticket: Int) {
        val run = host.read(owner)?.takeIf { it.accepts(ticket) } ?: return
        host.save(owner, run.copy(phase = ReportPhase.CANCELLED))
        host.stop(owner, run)
        host.clear(ticket)
        host.changed()
    }

    fun active(owner: String, ticket: Int): ReportRun =
        host.read(owner)?.takeIf { it.accepts(ticket) } ?: throw CancellationException("任务已结束")

    fun begin(owner: String, ticket: Int, runAttemptCount: Int): ReportRun? {
        val run = host.read(owner)?.takeIf { it.accepts(ticket) } ?: return null
        if (expire(owner, ticket)) return null
        val previous = maxOf(run.attempts, runAttemptCount)
        if (previous >= MAX_ATTEMPTS) {
            fail(owner, ticket, RETRY_EXHAUSTED, "retry_exhausted")
            return null
        }
        return run.copy(attempts = previous + 1).also { host.save(owner, it) }
    }

    fun deferred(owner: String, ticket: Int): Boolean {
        val run = active(owner, ticket)
        if (run.attempts >= MAX_ATTEMPTS) {
            fail(owner, ticket, RETRY_EXHAUSTED, "retry_exhausted")
            return false
        }
        // This attempt failed, but the persisted task remains ACTIVE for the existing retry policy.
        host.log("REPORT_FAILED stage=network_deferred ticket=$ticket attempt=${run.attempts} reason=NETWORK terminal=false")
        host.log("REPORT_RETRY stage=network_deferred ticket=$ticket attempt=${run.attempts} backoff_seconds=${BACKOFF_SECONDS shl (run.attempts - 1)}")
        return true
    }

    fun remaining(owner: String, ticket: Int) = TIMEOUT_MS - (now() - active(owner, ticket).lastProgressAt)

    fun analyzing(owner: String, ticket: Int) {
        val run = active(owner, ticket)
        if (run.analyzingLogged) return
        host.save(owner, run.copy(analyzingLogged = true))
        host.log("REPORT_RUN stage=analyzing ticket=$ticket count=${run.count}")
    }

    fun progress(owner: String, ticket: Int, checkpoint: () -> Unit) {
        val run = active(owner, ticket)
        if (expire(owner, ticket)) throw ReportProgressTimeout()
        checkpoint()
        val advanced = run.copy(lastProgressAt = now())
        host.save(owner, advanced)
        host.progress(owner, advanced)
        host.changed()
    }

    fun fail(owner: String, ticket: Int, reason: String, stage: String) {
        val run = host.read(owner)?.takeIf { it.accepts(ticket) } ?: return
        host.save(owner, run.copy(phase = ReportPhase.FAILED, reason = reason))
        host.clear(ticket)
        host.log("REPORT_FAILED stage=$stage ticket=$ticket reason=$reason")
        host.changed()
    }

    fun expire(owner: String, ticket: Int): Boolean {
        val run = host.read(owner)?.takeIf { it.accepts(ticket) } ?: return false
        if (now() - run.lastProgressAt < TIMEOUT_MS) return false
        fail(owner, ticket, TIMEOUT_REASON, "timeout")
        return true
    }

    companion object {
        const val MAX_ATTEMPTS = 3
        const val BACKOFF_SECONDS = 30L
        const val TIMEOUT_MS = 5 * 60 * 1000L
        const val TIMEOUT_REASON = "报告连续 5 分钟没有进展，任务已停止，可重试未完成的批次"
        const val RETRY_EXHAUSTED = "网络或后台执行持续不可用，已执行 3 次，任务已停止"
        fun shouldRetry(runAttemptCount: Int) = runAttemptCount < MAX_ATTEMPTS - 1
        fun rangeKey(range: ReportRange) = "${range.key}:${range.requested ?: "all"}"
    }
}
