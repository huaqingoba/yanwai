package dev.jev.wechatmood.report

import android.content.Context
import android.os.Binder
import android.os.Bundle
import android.os.ParcelFileDescriptor
import androidx.core.os.BundleCompat
import dev.jev.wechatmood.core.AnalysisCacheKey
import dev.jev.wechatmood.core.SettingsTransport
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

internal data class ReportHistoryEntry(val id: ReportId, val title: String, val range: String, val count: Int, val summary: String) {
    fun json() = JSONObject().put("hash", id.talkerHash).put("stamp", id.stamp).put("title", title)
        .put("range", range).put("count", count).put("summary", summary)

    companion object {
        fun from(report: StoredReport) = ReportHistoryEntry(report.id, report.title, report.range, report.count, report.summary)
        fun read(json: JSONObject) = ReportHistoryEntry(ReportId(json.getString("hash"), json.getLong("stamp")),
            json.getString("title"), json.getString("range"), json.getInt("count"), json.getString("summary"))
    }
}

/** The module keeps ownership of report files; the host receives text through descriptors. */
internal object ReportHistoryBridge {
    const val LIST = "report_history_list"
    const val PAGE = "report_history_page"
    const val READ = "report_history_read"
    const val DELETE = "report_history_delete"
    const val EXPORT = "report_history_export"

    private fun call(ctx: Context, talker: String, method: String, id: ReportId? = null, dark: Boolean = false,
        all: Boolean = false): Bundle =
        checkNotNull(SettingsTransport.call(ctx, method, talker, Bundle().apply {
            if (id != null) { putString("hash", id.talkerHash); putString("stamp", id.stamp.toString()) }
            putBoolean("dark", dark)
            putBoolean("all", all)
        })) { "报告读取失败" }

    private fun text(reply: Bundle): String {
        val fd = checkNotNull(BundleCompat.getParcelable(reply, "text", ParcelFileDescriptor::class.java))
        return ParcelFileDescriptor.AutoCloseInputStream(fd).bufferedReader(Charsets.UTF_8).use { it.readText() }
    }

    fun list(ctx: Context, talker: String, all: Boolean = false): List<ReportHistoryEntry> {
        val rows = JSONArray(text(call(ctx, talker, LIST, all = all)))
        return (0 until rows.length()).map { ReportHistoryEntry.read(rows.getJSONObject(it)) }
    }

    fun page(ctx: Context, talker: String, id: ReportId, dark: Boolean, all: Boolean = false) = text(call(ctx, talker, PAGE, id, dark, all))
    fun markRead(ctx: Context, talker: String, id: ReportId, all: Boolean = false) { call(ctx, talker, READ, id, all = all) }
    fun delete(ctx: Context, talker: String, id: ReportId, all: Boolean = false) { call(ctx, talker, DELETE, id, all = all) }
    fun export(ctx: Context, talker: String, id: ReportId, all: Boolean = false): String =
        checkNotNull(call(ctx, talker, EXPORT, id, all = all).getString("path"))

    internal fun checkedId(talker: String, hash: String?, stamp: String?, all: Boolean = false): ReportId =
        requireNotNull(ReportId.parse(hash, stamp)?.takeIf { all || it.talkerHash == AnalysisCacheKey.digest(talker) }) { "报告不属于本对话" }

    /** SettingsProvider validates the caller UID before entering either transport. */
    fun dispatch(ctx: Context, talker: String, method: String, args: Bundle): Bundle {
        require(talker.isNotBlank())
        val identity = Binder.clearCallingIdentity()
        try {
            val all = args.getBoolean("all")
            if (method == LIST) return descriptor(ctx, JSONArray(ReportStore.list(ctx.filesDir, talker.takeUnless { all })
                .map { ReportHistoryEntry.from(it).json() }).toString())
            val id = checkedId(talker, args.getString("hash"), args.getString("stamp"), all)
            return when (method) {
                PAGE -> descriptor(ctx, ReportStore.forDisplay(ctx.filesDir, id, args.getBoolean("dark")).second)
                READ -> Bundle().apply { ReportJobs.markRead(ctx, id) }
                DELETE -> Bundle().apply { ReportStore.delete(ctx.filesDir, id); ReportJobs.markRead(ctx, id) }
                EXPORT -> Bundle().apply { putString("path", ReportDownloads.save(ctx, ReportStore.open(ctx.filesDir, id))) }
                else -> error("未知报告操作")
            }
        } finally { Binder.restoreCallingIdentity(identity) }
    }

    private fun descriptor(ctx: Context, value: String): Bundle {
        val file = File.createTempFile("report-history-", ".txt", ctx.cacheDir)
        try {
            file.writeText(value)
            return Bundle().apply { putParcelable("text", ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)) }
        } finally { file.delete() }
    }
}
