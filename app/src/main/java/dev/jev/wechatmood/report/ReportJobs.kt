package dev.jev.wechatmood.report

import android.app.job.JobScheduler
import android.content.Context
import android.os.Bundle
import dev.jev.wechatmood.core.AnalysisCacheKey
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.memory.MemorySettings
import dev.jev.wechatmood.reply.ReplyFailureKind
import dev.jev.wechatmood.reply.ReplyHttpClient
import dev.jev.wechatmood.reply.ReplyRequestFailure
import dev.jev.wechatmood.reply.ReplySettings
import dev.jev.wechatmood.usage.TokenUsageMonitor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject
import java.io.File

internal enum class ReportPhase { ACTIVE, CANCELLED, FAILED }

internal data class ReportRun(val id: Int, val draft: Int, val phase: ReportPhase, val talker: String,
    val contact: String, val count: Int, val destination: String, val reason: String = "") {
    fun json() = JSONObject().put("id", id).put("draft", draft).put("phase", phase.name)
        .put("talker", talker).put("contact", contact).put("count", count).put("destination", destination)
        .put("reason", reason).toString()
    fun accepts(ticket: Int) = id == ticket && phase == ReportPhase.ACTIVE

    companion object {
        fun read(raw: String) = JSONObject(raw).let { ReportRun(it.getInt("id"), it.getInt("draft"),
            ReportPhase.valueOf(it.getString("phase")), it.getString("talker"), it.getString("contact"),
            it.getInt("count"), it.getString("destination"), it.getString("reason")) }
    }
}

/** One module process owns all writes. Only snapshot preparation and Binder transport run in WeChat. */
internal object ReportJobs {
    const val PREFS = "relationship_report_jobs"
    const val UNREAD = "unread."
    private const val JOB = "job."
    private const val SEQUENCE = "last_run"
    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun run(ctx: Context, owner: String) = prefs(ctx).getString(JOB + owner, null)?.let(ReportRun::read)
    private fun work(ctx: Context, run: ReportRun) = ReportWork(File(ctx.filesDir, "report-work/${run.draft}"))
    private fun nextId(ctx: Context) = Math.addExact(prefs(ctx).getInt(SEQUENCE, 0x52000000), 1)
    private fun save(ctx: Context, owner: String, run: ReportRun) {
        check(prefs(ctx).edit().putString(JOB + owner, run.json()).commit()) { "报告任务状态写入失败" }
    }
    private fun destination(settings: ReplySettings) = AnalysisCacheKey.digest(settings.endpoint, settings.model)
    private fun settings(ctx: Context) = runCatching { MemorySettings.settings(ctx) }.getOrElse { ReplySettings.empty() }

    private fun changed(ctx: Context) {
        runCatching { ctx.contentResolver.notifyChange(ReportJobBridge.changes, null, 0) }
    }

    private class ReportProblem(message: String) : Exception(message)
    private const val MISSING_SETTINGS = "请先在言外的回复设置中保存地址、API Key 和模型名"

    private var cleaned = false
    @Synchronized private fun cleanOrphans(ctx: Context) {
        if (cleaned) return
        val live = prefs(ctx).all.filterKeys { it.startsWith(JOB) }.values.map { ReportRun.read(it as String).draft }.toSet()
        File(ctx.filesDir, "report-work").listFiles()?.filter { it.name.toIntOrNull() !in live }?.forEach { it.deleteRecursively() }
        cleaned = true
    }

    @Synchronized fun submit(ctx: Context, owner: String, expected: Int, input: ReportInput) {
        cleanOrphans(ctx)
        val old = run(ctx, owner)
        if (old?.phase == ReportPhase.ACTIVE || (old?.id ?: 0) != expected) return
        val id = nextId(ctx)
        val target = settings(ctx)
        val run = ReportRun(id, id, ReportPhase.ACTIVE, input.sample.talker, input.contact, input.sample.messages.size,
            if (target.isConfigured) destination(target) else "")
        val draft = work(ctx, run)
        draft.dir.mkdirs()
        try {
            ReportWork.write(draft.input, input.encode().toString())
            register(ctx, owner, run)
        } catch (e: Exception) {
            if (run(ctx, owner)?.id != id) draft.dir.deleteRecursively()
            throw e
        }
        old?.let { work(ctx, it).dir.deleteRecursively(); ReportNotifications.clear(ctx, it.id) }
        schedule(ctx, owner, run)
    }

    private fun register(ctx: Context, owner: String, run: ReportRun) {
        check(prefs(ctx).edit().putInt(SEQUENCE, run.id).putString(JOB + owner, run.json()).commit()) { "报告任务写入失败" }
    }

    private fun schedule(ctx: Context, owner: String, run: ReportRun) {
        if (run.count >= ReportAnalyzer.MIN_MESSAGES && run.destination.isBlank()) {
            fail(ctx, owner, run, MISSING_SETTINGS)
        } else if (ReportJobService.schedule(ctx, owner, run, network = run.count >= ReportAnalyzer.MIN_MESSAGES && !work(ctx, run).result.isFile)) {
            progress(ctx, owner, run)
        } else fail(ctx, owner, run, "系统暂未接受后台任务，请在面板重试")
    }

    @Synchronized fun resume(ctx: Context, owner: String, ticket: Int) {
        val old = run(ctx, owner) ?: return
        if (old.id != ticket || old.phase == ReportPhase.ACTIVE) return
        val target = settings(ctx)
        val run = old.copy(id = nextId(ctx), phase = ReportPhase.ACTIVE, reason = "",
            destination = old.destination.ifBlank { if (target.isConfigured) destination(target) else "" })
        register(ctx, owner, run)
        ReportNotifications.clear(ctx, old.id)
        schedule(ctx, owner, run)
    }

    @Synchronized fun cancel(ctx: Context, owner: String, ticket: Int) {
        val run = run(ctx, owner)?.takeIf { it.accepts(ticket) } ?: return
        save(ctx, owner, run.copy(phase = ReportPhase.CANCELLED))
        ReportJobService.cancelRunning(ticket)
        ctx.getSystemService(JobScheduler::class.java).cancel(ticket)
        ReportNotifications.clear(ctx, ticket)
        changed(ctx)
    }

    @Synchronized fun status(ctx: Context, owner: String): Bundle {
        cleanOrphans(ctx)
        val current = run(ctx, owner)
        if (current?.phase == ReportPhase.ACTIVE && !ReportJobService.isRunning(current.id) &&
            ctx.getSystemService(JobScheduler::class.java).getPendingJob(current.id) == null) {
            // Jobs survive process death. Re-arm an interrupted handoff or a non-persisted job after reboot.
            schedule(ctx, owner, current)
        }
        val run = run(ctx, owner)
        return Bundle().apply {
            if (run != null) {
                putInt("ticket", run.id)
                putString("phase", run.phase.name)
                putString("detail", description(ctx, run))
            }
            putBoolean("unread", unread(ctx, owner) != null)
            putBoolean("notifications", ReportNotifications.resultsEnabled(ctx))
        }
    }

    private fun unread(ctx: Context, owner: String): ReportId? {
        val marker = prefs(ctx).getString(UNREAD + owner, null) ?: return null
        return ReportId.parse(marker.substringBefore('/'), marker.substringAfter('/'))
    }

    @Synchronized fun unreadIntent(ctx: Context, owner: String): Bundle =
        ReportBridge.view(ctx, checkNotNull(unread(ctx, owner)) { "这份报告已读，可在历史中查看" })

    @Synchronized fun markRead(ctx: Context, id: ReportId) {
        val keys = readMarkers(prefs(ctx).all, id)
        if (keys.isEmpty()) return
        if (prefs(ctx).edit().apply { keys.forEach(::remove) }.commit()) changed(ctx)
        else MoodLog.w("REPORT_READ_MARKER_WRITE_FAILED")
    }

    internal fun readMarkers(values: Map<String, *>, id: ReportId) =
        values.filter { (key, value) -> key.startsWith(UNREAD) && value == marker(id) }.keys

    internal fun marker(id: ReportId) = "${id.talkerHash}/${id.stamp}"

    private fun description(ctx: Context, run: ReportRun): String {
        val draft = work(ctx, run)
        val done = draft.completed(run.count)
        val total = ReportWork.batchCount(run.count)
        return when {
            run.phase == ReportPhase.FAILED -> "${run.reason} · 已完成 $done/$total 批"
            run.phase == ReportPhase.CANCELLED -> "已取消 · 已完成 $done/$total 批"
            !ReportJobService.isRunning(run.id) -> "等待系统执行 · 已完成 $done/$total 批"
            draft.result.isFile -> "正在保存报告 · 已完成 $done/$total 批"
            done == total -> "正在综合各批结论 · 已完成 $done/$total 批"
            else -> "正在生成关系报告 ${done + 1}/$total"
        }
    }

    @Synchronized fun progress(ctx: Context, owner: String, ticket: Int) {
        run(ctx, owner)?.takeIf { it.accepts(ticket) }?.let { progress(ctx, owner, it) }
    }

    private fun progress(ctx: Context, owner: String, run: ReportRun) {
        ReportNotifications.progress(ctx, owner, run, description(ctx, run), work(ctx, run).completed(run.count))
        changed(ctx)
    }

    private fun fail(ctx: Context, owner: String, run: ReportRun, reason: String) {
        save(ctx, owner, run.copy(phase = ReportPhase.FAILED, reason = reason))
        ReportNotifications.failed(ctx, run, reason)
        changed(ctx)
    }

    private fun active(ctx: Context, owner: String, ticket: Int): ReportRun =
        run(ctx, owner)?.takeIf { it.accepts(ticket) } ?: throw CancellationException("任务已结束")

    /** True asks JobScheduler to retry once connectivity or a system execution window returns. */
    suspend fun execute(ctx: Context, owner: String, ticket: Int): Boolean {
        val run = synchronized(this) { active(ctx, owner, ticket) }
        val draft = work(ctx, run)
        try {
            progress(ctx, owner, ticket)
            if (!draft.result.isFile) {
                val input = ReportInput.decode(JSONObject(draft.input.readText()))
                val config = settings(ctx)
                if (run.count >= ReportAnalyzer.MIN_MESSAGES) {
                    if (!config.isConfigured) throw ReportProblem(MISSING_SETTINGS)
                    if (destination(config) != run.destination) throw ReportProblem("回复模型或地址已变化，请重新生成报告")
                }
                TokenUsageMonitor.init(ctx)
                draft.generate(input, config, ReplyHttpClient(recordUsage = input.usage.recorder())) { file, json ->
                    synchronized(this) {
                        active(ctx, owner, ticket)
                        ReportWork.write(file, json)
                        progress(ctx, owner, run)
                    }
                }
            }
            currentCoroutineContext().ensureActive()
            synchronized(this) {
                active(ctx, owner, ticket)
                val id = ReportStore.receive(ctx.filesDir, AnalysisCacheKey.digest(run.talker), draft.result.readText())
                ReportNotifications.complete(ctx, run, id)
                check(prefs(ctx).edit().putString(UNREAD + owner, marker(id)).remove(JOB + owner).commit())
                draft.dir.deleteRecursively()
                changed(ctx)
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (e is ReplyRequestFailure && e.kind == ReplyFailureKind.NETWORK && ReportJobService.networkDeferred(ctx)) return true
            val reason = when (e) {
                is ReplyRequestFailure -> e.message ?: e.kind.guidance
                is ReportProblem -> requireNotNull(e.message)
                else -> "报告读取或写入失败，请重试"
            }
            synchronized(this) { fail(ctx, owner, active(ctx, owner, ticket), reason) }
        }
        return false
    }
}
