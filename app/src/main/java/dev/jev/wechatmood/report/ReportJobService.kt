package dev.jev.wechatmood.report

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import android.os.PersistableBundle
import android.os.PowerManager
import dev.jev.wechatmood.core.MoodLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

class ReportJobService : JobService() {
    private val scope = MainScope()
    private val workers = mutableMapOf<Int, Job>()

    override fun onStartJob(params: JobParameters): Boolean {
        val owner = params.extras.getString("owner") ?: return false
        val id = params.jobId
        val worker = scope.launch(start = CoroutineStart.LAZY) {
            var retry = false
            try {
                retry = withContext(Dispatchers.IO) { ReportJobs.execute(applicationContext, owner, id) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                MoodLog.w("REPORT_JOB_INTERRUPTED ${e.javaClass.simpleName}")
                retry = true
            } finally {
                // A stop/restart can supply new parameters for the same scheduler ID.
                if (workers[id] === coroutineContext[Job]) {
                    workers.remove(id)
                    running.remove(id)
                    jobFinished(params, retry)
                    if (retry) scope.launch(Dispatchers.IO) { ReportJobs.progress(applicationContext, owner, id) }
                }
            }
        }
        workers[id] = worker
        running[id] = worker
        worker.start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        workers.remove(params.jobId)?.cancel()
        running.remove(params.jobId)
        val owner = params.extras.getString("owner")
        if (owner != null) scope.launch(Dispatchers.IO) { ReportJobs.progress(applicationContext, owner, params.jobId) }
        return true
    }

    override fun onDestroy() {
        workers.keys.forEach(running::remove)
        workers.clear()
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private val running = ConcurrentHashMap<Int, Job>()
        internal fun isRunning(id: Int) = running.containsKey(id)
        internal fun cancelRunning(id: Int) { running[id]?.cancel() }

        internal fun schedule(ctx: Context, owner: String, run: ReportRun, network: Boolean): Boolean {
            val scheduler = ctx.getSystemService(JobScheduler::class.java)
            val builder = JobInfo.Builder(run.id, ComponentName(ctx, ReportJobService::class.java))
                .setExtras(PersistableBundle().apply { putString("owner", owner) })
            if (network) builder.setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            return scheduleWithQuota(Build.VERSION.SDK_INT) { expedited ->
                if (Build.VERSION.SDK_INT >= 31) builder.setExpedited(expedited)
                runCatching { scheduler.schedule(builder.build()) == JobScheduler.RESULT_SUCCESS }.getOrDefault(false)
            }
        }

        internal fun scheduleWithQuota(sdk: Int, submit: (expedited: Boolean) -> Boolean): Boolean =
            (sdk >= 31 && submit(true)) || submit(false)

        internal fun networkDeferred(ctx: Context) = ctx.getSystemService(ConnectivityManager::class.java).activeNetwork == null ||
            ctx.getSystemService(PowerManager::class.java).isDeviceIdleMode
    }
}
