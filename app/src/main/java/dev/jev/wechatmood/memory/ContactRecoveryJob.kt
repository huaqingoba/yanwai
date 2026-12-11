package dev.jev.wechatmood.memory

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import dev.jev.wechatmood.core.MoodLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class RecoveryScheduleResult(val code: String) {
    ARMED("ARMED"), IDLE("IDLE"), PERMISSION_DENIED("PERMISSION_DENIED"),
    SCHEDULE_REJECTED("SCHEDULE_REJECTED"), QUEUE_ERROR("QUEUE_ERROR")
}

/** Keep permission failures, scheduler refusal, and unreadable queue state independently observable. */
internal object RecoveryScheduling {
    fun schedule(action: () -> Boolean, log: (String) -> Unit): RecoveryScheduleResult = try {
        if (action()) RecoveryScheduleResult.ARMED else RecoveryScheduleResult.SCHEDULE_REJECTED.also {
            log("CONTACT_LEARNING_WAKEUP_SCHEDULE_REJECTED code=${it.code}")
        }
    } catch (error: SecurityException) {
        RecoveryScheduleResult.PERMISSION_DENIED.also {
            log("CONTACT_LEARNING_WAKEUP_PERMISSION_DENIED code=${it.code} type=${error.javaClass.simpleName}")
        }
    } catch (error: Exception) {
        queueError(error, log)
    }

    fun reconcile(hasWork: () -> Boolean, arm: () -> RecoveryScheduleResult, disarm: () -> Unit,
        log: (String) -> Unit): RecoveryScheduleResult {
        val pending = try { hasWork() } catch (error: Exception) { return queueError(error, log) }
        return if (pending) arm() else schedule({ disarm(); true }, log).let {
            if (it == RecoveryScheduleResult.ARMED) RecoveryScheduleResult.IDLE else it
        }
    }

    private fun queueError(error: Exception, log: (String) -> Unit) = RecoveryScheduleResult.QUEUE_ERROR.also {
        log("CONTACT_LEARNING_WAKEUP_QUEUE_ERROR code=${it.code} type=${error.javaClass.simpleName}")
    }
}

/** Keeps a network-constrained recovery opportunity while consented model work is outstanding. */
class ContactRecoveryJob : JobService() {
    private var work: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        work = CoroutineScope(Dispatchers.Main).launch {
            try {
                withContext(Dispatchers.IO) { ContactLearning.recover(applicationContext) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                MoodLog.w("CONTACT_LEARNING_RECOVERY_FAILED " + e.javaClass.simpleName)
            }
            jobFinished(params, false)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        work?.cancel()
        return MemoryStorage.enabled(this)
    }

    companion object {
        private const val ID = 0x594c01
        private const val INTERVAL = 15 * 60_000L
        private var armed = false

        // All callers hold the module-process MemoryStorage lock. No message data enters the job.
        internal fun arm(ctx: Context): RecoveryScheduleResult {
            if (armed) return RecoveryScheduleResult.ARMED
            val result = RecoveryScheduling.schedule({
                val scheduler = checkNotNull(ctx.getSystemService(JobScheduler::class.java))
                scheduler.getPendingJob(ID) != null || scheduler.schedule(
                    JobInfo.Builder(ID, ComponentName(ctx, ContactRecoveryJob::class.java))
                        .setPersisted(true).setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                        .setPeriodic(INTERVAL).build()
                ) == JobScheduler.RESULT_SUCCESS
            }, MoodLog::w)
            armed = result == RecoveryScheduleResult.ARMED
            return result
        }

        internal fun reconcile(ctx: Context, hasWork: () -> Boolean): RecoveryScheduleResult =
            RecoveryScheduling.reconcile(hasWork, { arm(ctx) }, { disarm(ctx) }, MoodLog::w)

        internal fun disarm(ctx: Context) {
            ctx.getSystemService(JobScheduler::class.java).cancel(ID)
            armed = false
        }
    }
}
