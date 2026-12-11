package dev.jev.wechatmood.report

import android.app.job.JobParameters
import android.app.job.JobService
import android.content.Context
import android.net.ConnectivityManager
import android.os.PowerManager
import dev.jev.wechatmood.core.MoodLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * Compatibility shell for installs that still have the old manifest/job record. New reports
 * never schedule this service; WorkManager starts [ReportWorker] in the module app process.
 */
class ReportJobService : JobService() {
    override fun onStartJob(params: JobParameters): Boolean = false
    override fun onStopJob(params: JobParameters): Boolean = false

    companion object {
        private val fallbackScope = kotlinx.coroutines.CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val fallback = ConcurrentHashMap<Int, Job>()

        internal fun isRunning(id: Int) = ReportWorker.isRunning(id) || fallback.containsKey(id)
        internal fun isFallback(id: Int) = fallback.containsKey(id)

        internal fun cancelRunning(id: Int) {
            fallback[id]?.cancel()
        }

        /** WorkManager is the primary scheduler; this is only the documented degradation path. */
        internal fun startFallback(ctx: Context, owner: String, run: ReportRun) {
            if (fallback.containsKey(run.id)) return
            val job = fallbackScope.launch(start = CoroutineStart.LAZY) {
                try {
                    for (attempt in 0 until ReportLifecycle.MAX_ATTEMPTS) {
                        val current = ReportJobs.begin(ctx, owner, run.id, attempt) ?: break
                        ReportJobs.showFallbackProgress(ctx, owner, current.id)
                        val outcome = try { ReportJobs.execute(ctx, owner, run.id) }
                        finally { ReportJobs.finishAttempt(ctx, owner, run.id) }
                        if (outcome != ReportExecution.RETRY) break
                        if (!ReportLifecycle.shouldRetry(attempt)) {
                            ReportJobs.fail(ctx, owner, run.id, ReportLifecycle.RETRY_EXHAUSTED, "retry_exhausted")
                            break
                        }
                        // Keep this Job registered during the delay so cancel also cancels the retry.
                        delay((ReportLifecycle.BACKOFF_SECONDS * 1000L) shl attempt)
                    }
                } catch (e: CancellationException) {
                    ReportJobs.cancelledBySystem(ctx, owner, run.id)
                    throw e
                } catch (e: Exception) {
                    ReportJobs.fail(ctx, owner, run.id, "报告后台执行失败，请重试", "fallback")
                    MoodLog.e("REPORT_EXECUTION_ERROR ticket=${run.id} stage=fallback", e)
                } finally {
                    fallback.remove(run.id)
                    ReportJobs.finishAttempt(ctx, owner, run.id)
                }
            }
            if (fallback.putIfAbsent(run.id, job) != null) { job.cancel(); return }
            job.start()
        }

        /** Kept as a pure compatibility helper for older callers and unit tests. */
        internal fun scheduleWithQuota(sdk: Int, submit: (expedited: Boolean) -> Boolean): Boolean =
            (sdk >= 31 && submit(true)) || submit(false)

        internal fun networkDeferred(ctx: Context) = ctx.getSystemService(ConnectivityManager::class.java).activeNetwork == null ||
            ctx.getSystemService(PowerManager::class.java).isDeviceIdleMode
    }
}
