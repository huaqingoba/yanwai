package dev.jev.wechatmood.report

import android.content.Context
import android.os.Binder
import android.os.Bundle
import android.os.ParcelFileDescriptor
import androidx.core.os.BundleCompat
import dev.jev.wechatmood.core.AnalysisCacheKey
import dev.jev.wechatmood.core.SettingsProvider
import dev.jev.wechatmood.core.SettingsTransport
import java.io.File

internal object ReportJobBridge {
    val changes by lazy { SettingsProvider.URI.buildUpon().appendPath("report-jobs").build() }
    /** Calls cross the WeChat/module boundary; the module owns all scheduling and state. */
    const val REPORT_SUBMIT = "report_submit"
    const val REPORT_PROGRESS = "report_progress"
    const val REPORT_CANCEL = "report_cancel"
    const val START = REPORT_SUBMIT
    const val STATUS = REPORT_PROGRESS
    const val CANCEL = REPORT_CANCEL
    const val RESUME = "relationship_report_resume"
    const val OPEN = "relationship_report_open_unread"

    // Accept requests from an already running host while it is upgraded in place.
    private const val LEGACY_START = "relationship_report_start"
    private const val LEGACY_STATUS = "relationship_report_status"
    private const val LEGACY_CANCEL = "relationship_report_cancel"

    fun owner(account: String?, talker: String) = AnalysisCacheKey.digest(account.orEmpty(), talker)

    fun call(ctx: Context, owner: String, method: String, ticket: Int = 0): Bundle =
        checkNotNull(SettingsTransport.call(ctx, method, owner, Bundle().apply { putInt("ticket", ticket) }))

    fun submit(ctx: Context, owner: String, ticket: Int, input: ReportInput): Bundle {
        val draft = File.createTempFile("yanwai-report-", ".json", ctx.cacheDir)
        try {
            return ParcelFileDescriptor.open(draft, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
                draft.bufferedWriter().use { writer ->
                    check(draft.delete()) { "无法准备报告快照" }
                    input.writeTo(writer)
                }
                val args = Bundle().apply {
                    putParcelable("input", fd)
                    putInt("ticket", ticket)
                    putInt("batch_count", ReportWork.batchCount(input.sample.messages.size))
                }
                checkNotNull(SettingsTransport.call(ctx, REPORT_SUBMIT, owner, args)) { "言外未确认接收报告任务" }
            }
        } finally { draft.delete() }
    }

    /** SettingsProvider checked this UID before either transport enters here. Schedule as the module. */
    fun dispatch(ctx: Context, caller: Int, key: String, method: String, args: Bundle): Bundle {
        require(ReportId.hashPattern.matches(key))
        val owner = AnalysisCacheKey.digest(caller.toString(), key)
        val identity = Binder.clearCallingIdentity()
        try {
            val ticket = args.getInt("ticket")
            when (method) {
                REPORT_SUBMIT, LEGACY_START -> {
                    val fd = requireNotNull(BundleCompat.getParcelable(args, "input", ParcelFileDescriptor::class.java))
                    val input = ParcelFileDescriptor.AutoCloseInputStream(fd).bufferedReader(Charsets.UTF_8).use(ReportInput::readFrom)
                    ReportJobs.submit(ctx, owner, ticket, input)
                }
                REPORT_CANCEL, LEGACY_CANCEL -> ReportJobs.cancel(ctx, owner, ticket)
                RESUME -> ReportJobs.resume(ctx, owner, ticket)
                OPEN -> return ReportJobs.unreadIntent(ctx, owner)
                REPORT_PROGRESS, LEGACY_STATUS -> Unit
                else -> error("未知报告操作")
            }
            return ReportJobs.status(ctx, owner)
        } finally { Binder.restoreCallingIdentity(identity) }
    }
}
