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
                var retry = false
                try { retry = ReportJobs.execute(ctx.applicationContext, owner, run.id) }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) { MoodLog.e("REPORT_FAILED stage=fallback", e) }
                finally { fallback.remove(run.id) }
                if (retry) {
                    delay(30_000L)
                    startFallback(ctx.applicationContext, owner, run)
                }
            }
            fallback[run.id] = job
            job.start()
        }

        /** Kept as a pure compatibility helper for older callers and unit tests. */
        internal fun scheduleWithQuota(sdk: Int, submit: (expedited: Boolean) -> Boolean): Boolean =
            (sdk >= 31 && submit(true)) || submit(false)

        internal fun networkDeferred(ctx: Context) = ctx.getSystemService(ConnectivityManager::class.java).activeNetwork == null ||
            ctx.getSystemService(PowerManager::class.java).isDeviceIdleMode
    }
}
