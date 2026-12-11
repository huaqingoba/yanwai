package dev.jev.wechatmood.report

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.work.ForegroundInfo
import dev.jev.wechatmood.R
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.ui.ReportListActivity
import dev.jev.wechatmood.ui.ReportViewActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

internal object ReportNotifications {
    const val PROGRESS = "relationship_report_progress"
    const val RESULTS = "relationship_report_results"
    private const val FLAGS = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT

    private fun manager(ctx: Context) = ctx.getSystemService(NotificationManager::class.java)
    fun resultsEnabled(ctx: Context): Boolean {
        val manager = manager(ctx)
        return manager.areNotificationsEnabled() &&
            manager.getNotificationChannel(RESULTS)?.importance != NotificationManager.IMPORTANCE_NONE
    }

    fun channels(ctx: Context) {
        manager(ctx).createNotificationChannels(listOf(
            NotificationChannel(PROGRESS, "关系报告进度", NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) },
            NotificationChannel(RESULTS, "关系报告结果", NotificationManager.IMPORTANCE_DEFAULT)))
    }

    private fun post(ctx: Context, channel: String, run: ReportRun, build: Notification.Builder.() -> Unit) {
        // Permission or channel settings can change between a check and notify(). Disk state is authoritative.
        runCatching {
            channels(ctx)
            val manager = manager(ctx)
            if (manager.areNotificationsEnabled()) {
                val notification = Notification.Builder(ctx, channel).setSmallIcon(R.drawable.ic_analysis)
                    .setVisibility(Notification.VISIBILITY_PRIVATE).setOnlyAlertOnce(true).apply(build).build()
                manager.notify(channel, run.id, notification)
            }
        }.onFailure { MoodLog.w("REPORT_NOTIFY_FAILED ${it.javaClass.simpleName}") }
    }

    fun progress(ctx: Context, owner: String, run: ReportRun, stage: String, done: Int) {
        post(ctx, PROGRESS, run) {
            val cancel = cancelIntent(ctx, owner, run)
            setContentTitle(stage).setContentText("${run.contact} · ${run.count} 条")
            setOngoing(true).setProgress(ReportWork.batchCount(run.count), done, false)
            addAction(Notification.Action.Builder(null, "取消", PendingIntent.getBroadcast(ctx, run.id, cancel, FLAGS)).build())
        }
    }

    /** The WorkManager foreground service uses the same progress notification as the module app. */
    fun foregroundInfo(ctx: Context, owner: String, run: ReportRun, stage: String, done: Int): ForegroundInfo {
        channels(ctx)
        val notification = Notification.Builder(ctx, PROGRESS).setSmallIcon(R.drawable.ic_analysis)
            .setVisibility(Notification.VISIBILITY_PRIVATE).setOnlyAlertOnce(true)
            .setContentTitle(stage).setContentText("${run.contact} · ${run.count} 条")
            .setOngoing(true).setProgress(ReportWork.batchCount(run.count), done, false)
            .addAction(Notification.Action.Builder(null, "取消", PendingIntent.getBroadcast(
                ctx, run.id, cancelIntent(ctx, owner, run), FLAGS)).build()).build()
        return ForegroundInfo(run.id, notification)
    }

    private fun cancelIntent(ctx: Context, owner: String, run: ReportRun) = Intent(ctx, ReportCancelReceiver::class.java)
        .setData(Uri.fromParts("yanwai-report-cancel", run.id.toString(), null))
        .putExtra("owner", owner).putExtra("ticket", run.id)

    fun complete(ctx: Context, run: ReportRun, id: ReportId) {
        clear(ctx, run.id)
        post(ctx, RESULTS, run) {
            setContentTitle("报告已生成 · ${run.contact} · ${run.count} 条").setAutoCancel(true)
            setContentIntent(PendingIntent.getActivity(ctx, run.id, ReportViewActivity.intent(ctx, id), FLAGS))
        }
    }

    fun failed(ctx: Context, run: ReportRun, reason: String) {
        clear(ctx, run.id)
        post(ctx, RESULTS, run) {
            setContentTitle("报告生成失败 · ${run.contact}").setContentText(reason)
            setStyle(Notification.BigTextStyle().bigText(reason)).setAutoCancel(true)
            val history = Intent(ctx, ReportListActivity::class.java).putExtra(ReportListActivity.EXTRA_TALKER, run.talker)
            setContentIntent(PendingIntent.getActivity(ctx, run.id, history, FLAGS))
        }
    }

    fun clear(ctx: Context, ticket: Int) {
        runCatching {
            val manager = manager(ctx)
            manager.cancel(PROGRESS, ticket)
            manager.cancel(RESULTS, ticket)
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
