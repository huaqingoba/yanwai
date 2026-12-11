package dev.jev.wechatmood.report

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * The report executor is deliberately a Worker: WorkManager always binds this class in the
 * module application's process. Nothing in the WeChat process is eligible to execute it.
 */
class ReportWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val owner = inputData.getString(OWNER) ?: return Result.failure()
        val ticket = inputData.getInt(TICKET, 0)
        if (ticket == 0) return Result.failure()
        running.add(ticket)
        try {
            setForeground(ReportJobs.foregroundInfo(applicationContext, owner, ticket))
            return if (ReportJobs.execute(applicationContext, owner, ticket)) Result.retry() else Result.success()
        } finally {
            running.remove(ticket)
        }
    }

    companion object {
        private const val OWNER = "owner"
        private const val TICKET = "ticket"
        private const val WORK_PREFIX = "relationship-report:"
        private val running = ConcurrentHashMap.newKeySet<Int>()

        internal fun uniqueName(owner: String) = WORK_PREFIX + owner
        internal fun isRunning(ticket: Int) = running.contains(ticket)

        internal fun enqueue(ctx: Context, owner: String, run: ReportRun, network: Boolean) {
            val constraints = Constraints.Builder().apply {
                if (network) setRequiredNetworkType(NetworkType.CONNECTED)
            }.build()
            val request = OneTimeWorkRequestBuilder<ReportWorker>()
                .setInputData(inputData(owner, run))
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(ctx.applicationContext)
                .enqueueUniqueWork(uniqueName(owner), ExistingWorkPolicy.KEEP, request)
        }

        internal fun cancel(ctx: Context, owner: String) {
            WorkManager.getInstance(ctx.applicationContext).cancelUniqueWork(uniqueName(owner))
        }

        internal fun requestForTest(owner: String, run: ReportRun, network: Boolean): OneTimeWorkRequest {
            val constraints = Constraints.Builder().apply {
                if (network) setRequiredNetworkType(NetworkType.CONNECTED)
            }.build()
            return OneTimeWorkRequestBuilder<ReportWorker>()
                .setInputData(inputData(owner, run))
                .setConstraints(constraints).build()
        }

        internal fun inputData(owner: String, run: ReportRun) =
            Data.Builder().putString(OWNER, owner).putInt(TICKET, run.id).build()
    }
}
