package dev.jev.wechatmood.report

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dev.jev.wechatmood.core.MoodLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** WorkManager binds this class in the module process; WeChat only submits a frozen snapshot. */
class ReportWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {
    internal interface Host {
        fun begin(owner: String, ticket: Int, attempt: Int): Boolean
        suspend fun foreground(owner: String, ticket: Int)
        suspend fun execute(owner: String, ticket: Int, progress: suspend () -> Unit): ReportExecution
        fun fail(owner: String, ticket: Int, reason: String, stage: String)
        fun cancelled(owner: String, ticket: Int)
        fun finished(owner: String, ticket: Int)
        suspend fun retryDelay(attempt: Int) { delay((ReportLifecycle.BACKOFF_SECONDS * 1000L) shl attempt) }
    }

    private var host: Host = object : Host {
        private var manualNotification = false
        override fun begin(owner: String, ticket: Int, attempt: Int) = ReportJobs.begin(applicationContext, owner, ticket, attempt) != null
        override suspend fun foreground(owner: String, ticket: Int) {
            if (!manualNotification) {
                try {
                    setForeground(ReportJobs.foregroundInfo(applicationContext, owner, ticket))
                    ReportNotifications.foregroundStarted(applicationContext, ticket)
                }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    MoodLog.w("REPORT_FOREGROUND_UNAVAILABLE ticket=$ticket reason=${e.javaClass.simpleName}")
                    manualNotification = true
                }
            }
            if (manualNotification) ReportJobs.showFallbackProgress(applicationContext, owner, ticket)
        }
        override suspend fun execute(owner: String, ticket: Int, progress: suspend () -> Unit) =
            ReportJobs.execute(applicationContext, owner, ticket, progress)
        override fun fail(owner: String, ticket: Int, reason: String, stage: String) = ReportJobs.fail(applicationContext, owner, ticket, reason, stage)
        override fun cancelled(owner: String, ticket: Int) = ReportJobs.cancelledBySystem(applicationContext, owner, ticket)
        override fun finished(owner: String, ticket: Int) = ReportJobs.finishAttempt(applicationContext, owner, ticket)
    }
    internal constructor(appContext: Context, params: WorkerParameters, host: Host) : this(appContext, params) { this.host = host }

    override suspend fun doWork(): Result {
        val owner = inputData.getString(OWNER)?.takeIf { it.isNotBlank() } ?: return Result.failure()
        val ticket = inputData.getInt(TICKET, 0)
        if (ticket <= 0) return Result.failure()
        if (!running.add(ticket)) return Result.failure()
        var foreground = false
        try {
            var attempt = runAttemptCount
            while (true) {
                if (!host.begin(owner, ticket, attempt)) return Result.failure()
                // Android may refuse a foreground service from the background. Execution must still
                // reach the reader/LLM; do not strand an ACTIVE task at setForeground().
                try {
                    host.foreground(owner, ticket)
                    foreground = true
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    MoodLog.w("REPORT_FOREGROUND_UNAVAILABLE ticket=$ticket reason=${e.javaClass.simpleName}")
                }
                val outcome = host.execute(owner, ticket) {
                    if (foreground) {
                        try { host.foreground(owner, ticket) }
                        catch (e: CancellationException) { throw e }
                        catch (e: Exception) { MoodLog.w("REPORT_FOREGROUND_UPDATE_FAILED ticket=$ticket reason=${e.javaClass.simpleName}") }
                    }
                }
                if (outcome != ReportExecution.RETRY) return result(outcome)
                if (!ReportLifecycle.shouldRetry(attempt)) {
                    host.fail(owner, ticket, ReportLifecycle.RETRY_EXHAUSTED, "retry_exhausted")
                    return Result.failure()
                }
                // Keep the foreground service alive during network backoff. A retry is still the
                // same task; WorkManager must not remove its foreground notification between batches.
                host.retryDelay(attempt++)
            }
        } catch (e: CancellationException) {
            host.cancelled(owner, ticket)
            throw e
        } catch (e: Exception) {
            host.fail(owner, ticket, "报告执行失败，请重试", "worker")
            MoodLog.e("REPORT_EXECUTION_ERROR ticket=$ticket stage=worker", e)
            return Result.failure()
        } finally {
            running.remove(ticket)
            host.finished(owner, ticket)
        }
    }

    companion object {
        private const val OWNER = "owner"
        private const val TICKET = "ticket"
        private const val WORK_PREFIX = "relationship-report:"
        private val running = ConcurrentHashMap.newKeySet<Int>()
        internal fun uniqueName(owner: String) = WORK_PREFIX + owner
        private fun uniqueName(owner: String, ticket: Int) = "${uniqueName(owner)}:$ticket"
        internal fun isRunning(ticket: Int) = running.contains(ticket)
        internal fun result(outcome: ReportExecution): Result = when (outcome) {
            ReportExecution.SUCCESS -> Result.success()
            ReportExecution.FAILURE, ReportExecution.TIMEOUT -> Result.failure()
            ReportExecution.RETRY -> Result.retry()
        }

        internal fun enqueue(ctx: Context, owner: String, run: ReportRun) {
            // Ticket-scoped KEEP also avoids racing an old ticket's asynchronous cancellation.
            WorkManager.getInstance(ctx.applicationContext)
                .enqueueUniqueWork(uniqueName(owner, run.id), ExistingWorkPolicy.KEEP, request(owner, run))
        }
        internal fun cancel(ctx: Context, owner: String, ticket: Int) {
            // Also cancel the old owner-only name left by an in-place upgrade.
            WorkManager.getInstance(ctx.applicationContext).cancelUniqueWork(uniqueName(owner, ticket))
            WorkManager.getInstance(ctx.applicationContext).cancelUniqueWork(uniqueName(owner))
        }
        internal fun request(owner: String, run: ReportRun): OneTimeWorkRequest =
            OneTimeWorkRequestBuilder<ReportWorker>()
                .setInputData(inputData(owner, run))
                .addTag(uniqueName(owner))
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, ReportLifecycle.BACKOFF_SECONDS, TimeUnit.SECONDS)
                .build()
        internal fun inputData(owner: String, run: ReportRun) =
            Data.Builder().putString(OWNER, owner).putInt(TICKET, run.id).build()
    }
}
