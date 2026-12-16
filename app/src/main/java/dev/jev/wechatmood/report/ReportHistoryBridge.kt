package dev.jev.wechatmood.report

import android.content.Context
import android.os.Binder
import android.os.Bundle
import android.os.ParcelFileDescriptor
import androidx.core.os.BundleCompat
import dev.jev.wechatmood.core.AnalysisCacheKey
import dev.jev.wechatmood.core.SettingsTransport
import dev.jev.wechatmood.core.MoodLog
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

internal data class ReportHistoryEntry(val id: ReportId, val title: String, val range: String, val count: Int, val summary: String,
    val contact: String = title.substringBeforeLast(" · "), val wrapped: Boolean = false, val temperature: Boolean = false) {
    fun json() = JSONObject().put("hash", id.talkerHash).put("stamp", id.stamp).put("title", title)
        .put("range", range).put("count", count).put("summary", summary).put("contact", contact).put("wrapped", wrapped)
        .put("temperature", temperature)

    companion object {
        fun from(report: StoredReport) = ReportHistoryEntry(report.id, report.title, report.range, report.count, report.summary,
            report.contact, report.wrapped, report.temperature)
        fun read(json: JSONObject) = ReportHistoryEntry(ReportId(json.getString("hash"), json.getLong("stamp")),
            json.getString("title"), json.getString("range"), json.getInt("count"), json.getString("summary"),
            json.optString("contact", json.getString("title").substringBeforeLast(" · ")), json.optBoolean("wrapped"),
            json.optBoolean("temperature"))
    }
}

/** The module keeps ownership of report paths; the host receives bounded text through the Provider. */
internal object ReportHistoryBridge {
    const val LIST = "report_history_list"
    const val PAGE = "report_history_page"
    const val ENTRY = "report_history_entry"
    const val READ = "report_history_read"
    const val DELETE = "report_history_delete"
    const val EXPORT = "report_history_export"
    const val OPEN = "report_history_open"
    const val SKIN_GET = "report_skin_get"
    const val SKIN_PUT = "report_skin_put"
    const val TEMPERATURES = "report_temperature_history"

    private fun call(ctx: Context, talker: String, method: String, id: ReportId? = null, dark: Boolean = false,
        all: Boolean = false, offset: Int = 0, skin: ReportSkin? = null, scope: String? = null): Bundle {
        val reply = SettingsTransport.call(ctx, method, talker, Bundle().apply {
            if (id != null) { putString("hash", id.talkerHash); putString("stamp", id.stamp.toString()) }
            putBoolean("dark", dark)
            putBoolean("all", all)
            putBoolean("text_v2", true)
            putInt("offset", offset)
            skin?.let { putString(ReportSkin.KEY, it.id) }
            scope?.let { putString("scope", it) }
        }) ?: throw ReportReadException(ReportReadProblem.CONNECTION)
        reply.getString("read_error")?.let { code ->
            throw ReportReadException(ReportReadProblem.entries.firstOrNull { it.name == code } ?: ReportReadProblem.IO)
        }
        return reply
    }

    fun temperatureSnapshots(ctx: Context, talker: String, scope: String): List<TemperatureSnapshot> {
        val rows = JSONArray(text { offset -> call(ctx, talker, TEMPERATURES, offset = offset, scope = scope) })
        return (0 until rows.length()).map { TemperatureSnapshot.read(rows.getJSONObject(it)) }
    }

    private fun text(fetch: (Int) -> Bundle): String {
        val first = fetch(0)
        // Compatibility with a module process still serving the previous descriptor protocol.
        if (!first.containsKey("chunk")) {
            val fd = BundleCompat.getParcelable(first, "text", ParcelFileDescriptor::class.java)
                ?: throw ReportReadException(ReportReadProblem.TRANSFER)
            return ParcelFileDescriptor.AutoCloseInputStream(fd).bufferedReader(Charsets.UTF_8).use { it.readText() }
                .also { if (it.isBlank()) throw ReportReadException(ReportReadProblem.EMPTY) }
        }
        return ReportTextTransfer.read { offset ->
            val reply = if (offset == 0) first else fetch(offset)
            ReportTextPage(reply.getString("chunk") ?: throw ReportReadException(ReportReadProblem.TRANSFER),
                reply.getInt("next", -1), reply.getInt("total", -1), reply.getString("digest").orEmpty())
        }
    }

    fun list(ctx: Context, talker: String, all: Boolean = false): List<ReportHistoryEntry> {
        val rows = JSONArray(text { offset -> call(ctx, talker, LIST, all = all, offset = offset) })
        return (0 until rows.length()).map { ReportHistoryEntry.read(rows.getJSONObject(it)) }
    }

    fun entry(ctx: Context, talker: String, id: ReportId): ReportHistoryEntry =
        ReportHistoryEntry.read(JSONObject(text { offset -> call(ctx, talker, ENTRY, id, offset = offset) }))
    fun page(ctx: Context, talker: String, id: ReportId, dark: Boolean, all: Boolean = false,
        skin: ReportSkin? = null): String {
        // Every transfer chunk must render the same skin even if another viewer changes the preference.
        val selected = skin ?: skin(ctx, talker)
        return text { offset -> call(ctx, talker, PAGE, id, dark, all, offset, selected) }
    }
    fun skin(ctx: Context, talker: String) = ReportSkin.resolve(call(ctx, talker, SKIN_GET).getString(ReportSkin.KEY))
    fun selectSkin(ctx: Context, talker: String, skin: ReportSkin) {
        check(call(ctx, talker, SKIN_PUT, skin = skin).getString(ReportSkin.KEY) == skin.id) { "报告样式未能保存，请重试" }
    }
    fun markRead(ctx: Context, talker: String, id: ReportId, all: Boolean = false) { call(ctx, talker, READ, id, all = all) }
    fun delete(ctx: Context, talker: String, id: ReportId, all: Boolean = false) { call(ctx, talker, DELETE, id, all = all) }
    fun export(ctx: Context, talker: String, id: ReportId, all: Boolean = false, skin: ReportSkin? = null): String =
        checkNotNull(call(ctx, talker, EXPORT, id, all = all, skin = skin).getString("path"))
    fun viewerIntent(ctx: Context, talker: String, id: ReportId, all: Boolean = false) =
        ReportBridge.viewIntent(call(ctx, talker, OPEN, id, all = all))

    internal fun checkedId(talker: String, hash: String?, stamp: String?, all: Boolean = false): ReportId =
        requireNotNull(ReportId.parse(hash, stamp)?.takeIf { all || it.talkerHash == AnalysisCacheKey.digest(talker) }) { "报告不属于本对话" }

    /** SettingsProvider validates the caller UID before entering either transport. */
    fun dispatch(ctx: Context, talker: String, method: String, args: Bundle): Bundle {
        require(talker.isNotBlank())
        val identity = Binder.clearCallingIdentity()
        try {
            if (method == SKIN_GET || method == SKIN_PUT) {
                if (method == SKIN_PUT) {
                    val selected = requireNotNull(ReportSkin.entries.firstOrNull { it.id == args.getString(ReportSkin.KEY) })
                    ReportSkinSettings.save(ctx, selected)
                }
                return Bundle().apply { putString(ReportSkin.KEY, ReportSkinSettings.load(ctx).id) }
            }
            val all = args.getBoolean("all")
            if (method == TEMPERATURES) {
                require(!all && args.getString("scope")?.matches(Regex("[0-9a-f]{64}")) == true)
                val snapshots = ReportStore.temperatureSnapshots(ctx.filesDir, talker, requireNotNull(args.getString("scope")))
                return textReply(ctx, JSONArray(snapshots.map(TemperatureSnapshot::toJson)).toString(), args)
            }
            if (method == LIST) return textReply(ctx, JSONArray(ReportStore.list(ctx.filesDir, talker.takeUnless { all })
                .map { ReportHistoryEntry.from(it).json() }).toString(), args)
            val id = checkedId(talker, args.getString("hash"), args.getString("stamp"), all)
            return when (method) {
                OPEN -> {
                    ReportStore.open(ctx.filesDir, id)
                    ReportBridge.view(ctx, id)
                }
                ENTRY -> textReply(ctx, ReportHistoryEntry.from(ReportStore.open(ctx.filesDir, id)).json().toString(), args)
                // Inline under the module UID; the host never needs a module asset Context.
                PAGE -> textReply(ctx, ReportWebContent.forEmbeddedDisplay(ctx,
                    ReportStore.forDisplay(ctx.filesDir, id, args.getBoolean("dark"),
                        args.getString(ReportSkin.KEY)?.let(ReportSkin::resolve) ?: ReportSkinSettings.load(ctx)).second), args)
                READ -> Bundle().apply { ReportJobs.markRead(ctx, id) }
                DELETE -> Bundle().apply { ReportStore.delete(ctx.filesDir, id); ReportJobs.markRead(ctx, id) }
                EXPORT -> Bundle().apply { putString("path", ReportDownloads.save(ctx, ReportStore.open(ctx.filesDir, id),
                    args.getString(ReportSkin.KEY)?.let(ReportSkin::resolve) ?: ReportSkinSettings.load(ctx))) }
                else -> error("未知报告操作")
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            MoodLog.e("REPORT_READ_FAILED stage=provider method=$method hash=${args.getString("hash")} stamp=${args.getString("stamp")}", e)
            if (!args.getBoolean("text_v2")) throw e
            return Bundle().apply { putString("read_error", ReportReading.problem(e).name) }
        } finally { Binder.restoreCallingIdentity(identity) }
    }

    private fun textReply(ctx: Context, value: String, args: Bundle): Bundle {
        if (!args.getBoolean("text_v2")) return descriptor(ctx, value)
        val page = ReportTextTransfer.page(value, args.getInt("offset"))
        return Bundle().apply {
            putString("chunk", page.text); putInt("next", page.next)
            putInt("total", page.total); putString("digest", page.digest)
        }
    }

    private fun descriptor(ctx: Context, value: String): Bundle {
        val file = File.createTempFile("report-history-", ".txt", ctx.cacheDir)
        try {
            file.writeText(value)
            return Bundle().apply { putParcelable("text", ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)) }
        } finally { file.delete() }
    }
}
