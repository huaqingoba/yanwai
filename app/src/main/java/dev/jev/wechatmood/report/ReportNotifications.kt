package dev.jev.wechatmood.report

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import androidx.work.ForegroundInfo
import dev.jev.wechatmood.R
import dev.jev.wechatmood.core.MoodLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

internal object ReportNotifications {
    const val PROGRESS = "relationship_report_progress"
    const val RESULTS = "relationship_report_results"
    private const val FLAGS = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT

    private fun manager(ctx: Context) = ctx.getSystemService(NotificationManager::class.java)
    fun progressEnabled(ctx: Context): Boolean {
        val manager = manager(ctx)
        return manager.areNotificationsEnabled() &&
            manager.getNotificationChannel(PROGRESS)?.importance != NotificationManager.IMPORTANCE_NONE
    }

    fun channels(ctx: Context) {
        manager(ctx).createNotificationChannel(
            NotificationChannel(PROGRESS, "关系报告进度", NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) })
        manager(ctx).createNotificationChannel(
            NotificationChannel(RESULTS, "关系报告完成", NotificationManager.IMPORTANCE_DEFAULT))
    }

    private fun post(ctx: Context, channel: String, ticket: Int, tag: String = channel, build: Notification.Builder.() -> Unit) {
        // Permission or channel settings can change between a check and notify(). Disk state is authoritative.
        runCatching {
            channels(ctx)
            val manager = manager(ctx)
            if (manager.areNotificationsEnabled()) {
                val notification = Notification.Builder(ctx, channel).setSmallIcon(R.drawable.ic_analysis)
                    .setVisibility(Notification.VISIBILITY_PRIVATE).setOnlyAlertOnce(true).apply(build).build()
                manager.notify(tag, ticket, notification)
            }
        }.onFailure { MoodLog.w("REPORT_NOTIFY_FAILED ${it.javaClass.simpleName}") }
    }

    fun progress(ctx: Context, owner: String, run: ReportRun, stage: String, done: Int) {
        post(ctx, PROGRESS, run.id) {
            val cancel = cancelIntent(ctx, owner, run)
            setContentTitle(stage).setContentText("${run.contact} · ${run.count} 条")
            setOngoing(true).setProgress(ReportWork.batchCount(run.count), done, false)
            addAction(Notification.Action.Builder(null, "取消", PendingIntent.getBroadcast(ctx, run.id, cancel, FLAGS)).build())
        }
    }

    fun completed(ctx: Context, run: ReportRun, id: ReportId) {
        post(ctx, RESULTS, 0, resultTag(id)) {
            setContentTitle("报告已生成").setContentText("${run.contact} · ${run.count} 条")
            setAutoCancel(true).setContentIntent(ReportBridge.viewIntent(ReportBridge.view(ctx, id)))
        }
    }

    private fun resultTag(id: ReportId) = "$RESULTS:${ReportJobs.marker(id)}"

    fun read(ctx: Context, id: ReportId) {
        runCatching { manager(ctx).cancel(resultTag(id), 0) }
            .onFailure { MoodLog.w("REPORT_NOTIFY_CLEAR_FAILED ${it.javaClass.simpleName}") }
    }

    /** Once foreground ownership is confirmed, remove only the tagged retry/fallback copy. */
    fun foregroundStarted(ctx: Context, ticket: Int) {
        runCatching { manager(ctx).cancel(PROGRESS, ticket) }
            .onFailure { MoodLog.w("REPORT_NOTIFY_CLEAR_FAILED ${it.javaClass.simpleName}") }
    }

    /** The WorkManager foreground service owns the untagged progress notification. */
    fun foregroundInfo(ctx: Context, owner: String, run: ReportRun, stage: String, done: Int): ForegroundInfo {
        channels(ctx)
        val notification = Notification.Builder(ctx, PROGRESS).setSmallIcon(R.drawable.ic_analysis)
            .setVisibility(Notification.VISIBILITY_PRIVATE).setOnlyAlertOnce(true)
            .setContentTitle(stage).setContentText("${run.contact} · ${run.count} 条")
            .setOngoing(true).setProgress(ReportWork.batchCount(run.count), done, false)
            .addAction(Notification.Action.Builder(null, "取消", PendingIntent.getBroadcast(
                ctx, run.id, cancelIntent(ctx, owner, run), FLAGS)).build()).build()
        return if (Build.VERSION.SDK_INT >= 29) ForegroundInfo(run.id, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else ForegroundInfo(run.id, notification)
    }

    private fun cancelIntent(ctx: Context, owner: String, run: ReportRun) = Intent(ctx, ReportCancelReceiver::class.java)
        .setData(Uri.fromParts("yanwai-report-cancel", run.id.toString(), null))
        .putExtra("owner", owner).putExtra("ticket", run.id)

    fun clearProgress(ctx: Context, ticket: Int) {
        runCatching {
            val manager = manager(ctx)
            manager.cancel(ticket)
            manager.cancel(PROGRESS, ticket)
        }.onFailure { MoodLog.w("REPORT_NOTIFY_CLEAR_FAILED ${it.javaClass.simpleName}") }
    }

    /** Remove notifications written by the old status/enqueue feedback loop, without posting any. */
    fun clearOrphans(ctx: Context, activeTickets: Set<Int>) {
        runCatching {
            val manager = manager(ctx)
            manager.activeNotifications.filter {
                it.notification.channelId == PROGRESS && it.id !in activeTickets
            }.forEach { manager.cancel(it.tag, it.id) }
        }.onFailure { MoodLog.w("REPORT_NOTIFY_CLEAR_FAILED ${it.javaClass.simpleName}") }
    }
}

class ReportCancelReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val owner = intent.getStringExtra("owner") ?: return
        val ticket = intent.getIntExtra("ticket", 0)
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try { ReportJobs.cancel(context.applicationContext, owner, ticket) }
            catch (e: Exception) { MoodLog.w("REPORT_CANCEL_FAILED ${e.javaClass.simpleName}") }
            finally { pending.finish() }
        }
    }
}
