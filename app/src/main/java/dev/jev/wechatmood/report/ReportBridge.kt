package dev.jev.wechatmood.report

import android.app.Activity
import android.app.ActivityOptions
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import androidx.core.os.BundleCompat
import dev.jev.wechatmood.core.AnalysisCacheKey
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.core.SettingsConnectionUnavailableException
import dev.jev.wechatmood.core.SettingsTransport
import dev.jev.wechatmood.ui.ReportListActivity
import dev.jev.wechatmood.ui.ReportViewActivity
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

internal object ReportBridge {
    const val SAVE = "relationship_report_save"
    const val HISTORY = "relationship_report_history"
    private const val LEGACY_STAMP = "legacy_stamp"
    private val legacyScheduled = AtomicBoolean()

    /** Called on the host's IO worker. Only the descriptor travels in the Binder transaction. */
    fun save(context: Context, report: ReportResult): PendingIntent {
        val draft = File.createTempFile("yanwai-report-", ".json", context.cacheDir)
        try {
            draft.writeText(report.toJson().toString())
            val result = submit(context, AnalysisCacheKey.digest(report.talker), draft, null)
            return viewIntent(result)
        } finally {
            draft.delete()
        }
    }

    /** Yearly recaps are already complete locally and use the same local-only report store. */
    fun saveWrapped(context: Context, talker: String, json: org.json.JSONObject): PendingIntent {
        require(WrappedReportData.isWrapped(json))
        val draft = File.createTempFile("yanwai-wrapped-", ".json", context.cacheDir)
        try {
            draft.writeText(json.toString())
            val result = submit(context, AnalysisCacheKey.digest(talker), draft, null)
            return viewIntent(result)
        } finally { draft.delete() }
    }

    /** Relationship temperature snapshots stay in the same local report store as their readable card. */
    fun saveTemperature(context: Context, talker: String, json: org.json.JSONObject): PendingIntent {
        require(TemperatureReport.isTemperature(json))
        val draft = File.createTempFile("yanwai-temperature-", ".json", context.cacheDir)
        try {
            draft.writeText(json.toString())
            val result = submit(context, AnalysisCacheKey.digest(talker), draft, null)
            return viewIntent(result)
        } finally { draft.delete() }
    }

    fun requestHistory(context: Context, talker: String): PendingIntent =
        viewIntent(SettingsTransport.call(context, HISTORY, talker, null))

    fun viewIntent(reply: Bundle?): PendingIntent =
        checkNotNull(reply?.let { BundleCompat.getParcelable(it, "view", PendingIntent::class.java) }) { "未收到报告打开凭据" }

    private fun pending(context: Context, intent: Intent) = PendingIntent.getActivity(context, 0, intent,
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT)

    fun view(context: Context, id: ReportId) = Bundle().apply {
        putParcelable("view", pending(context, ReportViewActivity.intent(context, id)))
    }

    fun history(context: Context, talker: String): Bundle {
        require(talker.isNotBlank())
        // Extras alone do not distinguish PendingIntents for two different conversations.
        val intent = Intent(context, ReportListActivity::class.java)
            .setData(Uri.fromParts("yanwai-report-history", AnalysisCacheKey.digest(talker), null))
            .putExtra(ReportListActivity.EXTRA_TALKER, talker)
        return Bundle().apply { putParcelable("view", pending(context, intent)) }
    }

    private fun submit(context: Context, hash: String, file: File, legacyStamp: Long?): Bundle =
        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { descriptor ->
            val args = Bundle().apply {
                putParcelable("json", descriptor)
                if (legacyStamp != null) putLong(LEGACY_STAMP, legacyStamp)
            }
            val reply = SettingsTransport.call(context, SAVE, hash, args)
            checkNotNull(reply?.takeIf { it.getBoolean("saved") }) { "言外未确认保存报告" }
        }

    /** Runs in the module after SettingsProvider has checked the caller UID on either transport. */
    fun receive(context: Context, hash: String, args: Bundle): Bundle {
        val descriptor = requireNotNull(BundleCompat.getParcelable(args, "json", ParcelFileDescriptor::class.java))
        return ParcelFileDescriptor.AutoCloseInputStream(descriptor).bufferedReader(Charsets.UTF_8).use { reader ->
            val reply = Bundle().apply { putBoolean("saved", true) }
            if (args.containsKey(LEGACY_STAMP)) {
                val id = ReportId(hash, args.getLong(LEGACY_STAMP))
                val receipts = context.getSharedPreferences("report_4a_imports", Context.MODE_PRIVATE)
                val key = "${id.talkerHash}/${id.stamp}"
                // Even after deletion in the module, a lost acknowledgement cannot resurrect a 4A report.
                if (!receipts.getBoolean(key, false)) {
                    ReportStore.receive(context.filesDir, hash, reader.readText())
                    check(receipts.edit().putBoolean(key, true).commit()) { "旧报告迁移回执写入失败" }
                }
            } else {
                val id = ReportStore.receive(context.filesDir, hash, reader.readText())
                reply.putAll(view(context, id))
            }
            reply
        }
    }

    fun open(activity: Activity, pending: PendingIntent) {
        val options = if (Build.VERSION.SDK_INT >= 34) ActivityOptions.makeBasic().apply {
            pendingIntentBackgroundActivityStartMode = ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
        }.toBundle() else null
        activity.startIntentSender(pending.intentSender, null, 0, 0, 0, options)
    }

    /** 4A wrote pairs under the WeChat UID. Only that process can hand them to the module. */
    fun migrateLegacy(context: Context) {
        if (!legacyScheduled.compareAndSet(false, true)) return
        val app = context.applicationContext
        Thread({
            try {
                var retry = false
                for (entry in ReportStore.list(app.filesDir)) {
                    try {
                        submit(app, entry.id.talkerHash, entry.id.file(app.filesDir, "json"), entry.id.stamp)
                        ReportStore.delete(app.filesDir, entry.id)
                    } catch (e: SettingsConnectionUnavailableException) { throw e }
                    catch (e: Exception) {
                        MoodLog.w("REPORT_MIGRATION_PENDING ${e.javaClass.simpleName}")
                        retry = true
                    }
                }
                if (retry) legacyScheduled.set(false)
            } catch (e: Exception) {
                MoodLog.w("REPORT_MIGRATION_PENDING ${e.javaClass.simpleName}")
                legacyScheduled.set(false) // Retry on the next host resume.
            }
        }, "yanwai-report-migration").start()
    }
}
