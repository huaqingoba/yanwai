package dev.jev.wechatmood.report

import android.content.Context
import android.os.Bundle
import androidx.work.ForegroundInfo
import dev.jev.wechatmood.core.AnalysisCacheKey
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.memory.MemorySettings
import dev.jev.wechatmood.reply.ReplyHttpClient
import dev.jev.wechatmood.reply.ReplyRequestFailure
import dev.jev.wechatmood.reply.ReplySettings
import dev.jev.wechatmood.usage.TokenUsageMonitor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File

internal enum class ReportPhase { ACTIVE, CANCELLED, FAILED }
internal enum class ReportExecution { SUCCESS, FAILURE, RETRY, TIMEOUT }

internal data class ReportRun(val id: Int, val draft: Int, val phase: ReportPhase, val talker: String,
    val contact: String, val count: Int, val destination: String, val reason: String = "", val rangeKey: String = "",
    val lastProgressAt: Long = 0, val attempts: Int = 0, val analyzingLogged: Boolean = false) {
    fun json() = JSONObject().put("id", id).put("draft", draft).put("phase", phase.name)
        .put("talker", talker).put("contact", contact).put("count", count).put("destination", destination)
        .put("reason", reason).put("range", rangeKey).put("last_progress_at", lastProgressAt)
        .put("attempts", attempts).put("analyzing_logged", analyzingLogged).toString()
    fun accepts(ticket: Int) = id == ticket && phase == ReportPhase.ACTIVE

    companion object {
        fun read(raw: String) = JSONObject(raw).let { ReportRun(it.getInt("id"), it.getInt("draft"),
            ReportPhase.valueOf(it.getString("phase")), it.getString("talker"), it.getString("contact"),
            it.getInt("count"), it.getString("destination"), it.getString("reason"), it.optString("range", ""),
            it.optLong("last_progress_at"), it.optInt("attempts"), it.optBoolean("analyzing_logged")) }
    }
}

/** One module process owns all writes. Only snapshot preparation and Binder transport run in WeChat. */
internal object ReportJobs {
    const val PREFS = "relationship_report_jobs"
    const val UNREAD = "unread."
    private const val JOB = "job."
    private const val SEQUENCE = "last_run"
    private const val MISSING_SETTINGS = "请先在言外的模型配置中保存整理与报告模型，或配置回复模型以沿用"
    private class ReportProblem(message: String) : Exception(message)
    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun run(ctx: Context, owner: String) = prefs(ctx).getString(JOB + owner, null)?.let(ReportRun::read)
    private fun work(ctx: Context, run: ReportRun) = ReportWork(File(ctx.filesDir, "report-work/${run.draft}"))
    private fun nextId(ctx: Context) = Math.addExact(prefs(ctx).getInt(SEQUENCE, 0x52000000), 1)
    private fun save(ctx: Context, owner: String, run: ReportRun) {
        check(prefs(ctx).edit().putInt(SEQUENCE, maxOf(prefs(ctx).getInt(SEQUENCE, 0x52000000), run.id))
            .putString(JOB + owner, run.json()).commit()) { "报告任务状态写入失败" }
    }
    internal fun destination(settings: ReplySettings) = settings.connectionFingerprint
    /** Keep pre-fingerprint reply-model jobs resumable; independent configurations always require a new ticket. */
    internal fun destinationMatches(settings: ReplySettings, destination: String) =
        destination == destination(settings) || (settings.configurationScope == "reply" &&
            destination == AnalysisCacheKey.digest(settings.endpoint, settings.model))
    private fun settings(ctx: Context) = runCatching { MemorySettings.settings(ctx) }.getOrElse { ReplySettings.empty() }
    private fun changed(ctx: Context) {
        runCatching { ctx.contentResolver.notifyChange(ReportJobBridge.changes, null, 0) }
    }

    private val monitorScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val monitors = mutableMapOf<Int, Job>()
    private fun monitor(ctx: Context, owner: String, ticket: Int) {
        if (monitors.containsKey(ticket)) return
        monitors[ticket] = monitorScope.launch {
            while (true) {
                val remaining = synchronized(this@ReportJobs) {
                    val current = run(ctx, owner)?.takeIf { it.accepts(ticket) } ?: return@launch
                    if (lifecycle(ctx).expire(owner, ticket)) {
                        stop(ctx, owner, current)
                        return@launch
                    }
                    lifecycle(ctx).remaining(owner, ticket)
                }
                delay(remaining.coerceAtLeast(1L))
            }
        }
    }
    private fun stopMonitor(ticket: Int) { monitors.remove(ticket)?.cancel() }
    private fun stop(ctx: Context, owner: String, run: ReportRun) {
        stopMonitor(run.id)
        ReportJobService.cancelRunning(run.id)
        runCatching { ReportWorker.cancel(ctx, owner, run.id) }
    }

    private fun lifecycle(ctx: Context) = ReportLifecycle(object : ReportLifecycle.Host {
        override fun read(owner: String) = run(ctx, owner)
        override fun save(owner: String, run: ReportRun) = save(ctx, owner, run)
        override fun enqueue(owner: String, run: ReportRun) = schedule(ctx, owner, run)
        override fun stop(owner: String, run: ReportRun) {
            stop(ctx, owner, run)
            if (run(ctx, owner)?.draft != run.draft) work(ctx, run).dir.deleteRecursively()
        }
        override fun clear(ticket: Int) { stopMonitor(ticket); ReportNotifications.clearProgress(ctx, ticket) }
        override fun progress(owner: String, run: ReportRun) {
            if (ReportJobService.isFallback(run.id)) {
                ReportNotifications.progress(ctx, owner, run, description(ctx, run), work(ctx, run).completed(run.count))
            }
        }
        override fun changed() = changed(ctx)
        override fun log(message: String) {
            if (message.startsWith("REPORT_FAILED")) MoodLog.e(message) else MoodLog.i(message)
        }
    })

    private var cleaned = false
    @Synchronized private fun cleanOrphans(ctx: Context) {
        if (cleaned) return
        val live = prefs(ctx).all.filterKeys { it.startsWith(JOB) }.values.map { ReportRun.read(it as String).draft }.toSet()
        File(ctx.filesDir, "report-work").listFiles()?.filter { it.name.toIntOrNull() !in live }?.forEach { it.deleteRecursively() }
        cleaned = true
    }

    /** Application-start recovery never enqueues or shows a notification. WorkManager owns recovery. */
    @Synchronized fun recover(ctx: Context) {
        val app = ctx.applicationContext
        cleanOrphans(app)
        val runs = prefs(app).all.filterKeys { it.startsWith(JOB) }.map { (key, value) ->
            key.removePrefix(JOB) to ReportRun.read(value as String)
        }
        runs.forEach { (owner, current) ->
            if (current.phase == ReportPhase.ACTIVE) {
                if (lifecycle(app).expire(owner, current.id)) stop(app, owner, current)
                else monitor(app, owner, current.id)
            }
        }
        val active = runs.mapNotNull { (owner, _) -> run(app, owner)?.takeIf { it.phase == ReportPhase.ACTIVE }?.id }.toSet()
        ReportNotifications.clearOrphans(app, active)
    }

    @Synchronized fun submit(ctx: Context, owner: String, expected: Int, input: ReportInput) {
        cleanOrphans(ctx)
        lifecycle(ctx).submit(owner, expected, input.sample.talker, ReportLifecycle.rangeKey(input.sample.range)) {
            val id = nextId(ctx)
            val target = settings(ctx)
            val run = ReportRun(id, id, ReportPhase.ACTIVE, input.sample.talker, input.contact, input.sample.messages.size,
                if (target.isConfigured) destination(target) else "", rangeKey = ReportLifecycle.rangeKey(input.sample.range))
            val draft = work(ctx, run)
            check(draft.dir.mkdirs()) { "无法创建报告快照目录" }
            try { ReportWork.write(draft.input, input::writeTo) }
            catch (e: Exception) { draft.dir.deleteRecursively(); throw e }
            MoodLog.i("REPORT_START stage=submit owner=$owner range=${run.rangeKey} count=${run.count} ticket=$id")
            run
        }
    }

    private fun schedule(ctx: Context, owner: String, run: ReportRun) {
        if (run.count >= ReportAnalyzer.MIN_MESSAGES && run.destination.isBlank()) {
            lifecycle(ctx).fail(owner, run.id, MISSING_SETTINGS, "settings")
            return
        }
        monitor(ctx.applicationContext, owner, run.id)
        try {
            ReportWorker.enqueue(ctx, owner, run)
            MoodLog.i("REPORT_START stage=scheduled ticket=${run.id}")
        } catch (e: Exception) {
            MoodLog.w("REPORT_START stage=schedule_fallback ticket=${run.id} reason=${e.javaClass.simpleName}")
            ReportJobService.startFallback(ctx.applicationContext, owner, run)
        }
    }

    @Synchronized fun resume(ctx: Context, owner: String, ticket: Int) {
        lifecycle(ctx).resume(owner, ticket) { old ->
            val target = settings(ctx)
            old.copy(id = nextId(ctx), destination = old.destination.ifBlank { if (target.isConfigured) destination(target) else "" })
        }
    }
    @Synchronized fun cancel(ctx: Context, owner: String, ticket: Int) { lifecycle(ctx).cancel(owner, ticket) }

    @Synchronized fun status(ctx: Context, owner: String): Bundle {
        val current = lifecycle(ctx).status(owner)
        return Bundle().apply {
            if (current != null) {
                putInt("ticket", current.id)
                putString("phase", current.phase.name)
                putString("detail", description(ctx, current))
            }
            val result = unread(ctx, owner)
            putBoolean("unread", result != null)
            result?.let { putString("report_hash", it.talkerHash); putString("report_stamp", it.stamp.toString()) }
            putBoolean("notifications", ReportNotifications.progressEnabled(ctx))
            putBoolean("fallback", current?.let { ReportJobService.isFallback(it.id) } == true)
        }
    }
    private fun unread(ctx: Context, owner: String): ReportId? {
        val marker = prefs(ctx).getString(UNREAD + owner, null) ?: return null
        return ReportId.parse(marker.substringBefore('/'), marker.substringAfter('/'))
    }
    @Synchronized fun unreadIntent(ctx: Context, owner: String): Bundle =
        ReportBridge.view(ctx, checkNotNull(unread(ctx, owner)) { "这份报告已读，可在历史中查看" })

    @Synchronized fun markRead(ctx: Context, id: ReportId) {
        ReportNotifications.read(ctx, id)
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
            draft.result.isFile -> "正在保存报告 · 已完成 $done/$total 批"
            done == total -> "正在综合各批结论 · 已完成 $done/$total 批"
            else -> "正在生成关系报告 ${done + 1}/$total"
        }
    }

    @Synchronized internal fun begin(ctx: Context, owner: String, ticket: Int, runAttemptCount: Int): ReportRun? =
        lifecycle(ctx).begin(owner, ticket, runAttemptCount)
    @Synchronized internal fun showFallbackProgress(ctx: Context, owner: String, ticket: Int) {
        val current = lifecycle(ctx).active(owner, ticket)
        ReportNotifications.progress(ctx, owner, current, description(ctx, current), work(ctx, current).completed(current.count))
    }
    @Synchronized internal fun foregroundInfo(ctx: Context, owner: String, ticket: Int): ForegroundInfo {
        val current = lifecycle(ctx).active(owner, ticket)
        return ReportNotifications.foregroundInfo(ctx, owner, current, description(ctx, current), work(ctx, current).completed(current.count))
    }
    /** Attempt cleanup follows persisted task state, never the lifetime of a panel or coroutine attempt. */
    @Synchronized internal fun finishAttempt(ctx: Context, owner: String, ticket: Int) {
        lifecycle(ctx).finishAttempt(owner, ticket) { current ->
            ReportNotifications.progress(ctx, owner, current, "等待重试 · ${description(ctx, current)}",
                work(ctx, current).completed(current.count))
        }
    }
    @Synchronized internal fun fail(ctx: Context, owner: String, ticket: Int, reason: String, stage: String) {
        lifecycle(ctx).fail(owner, ticket, reason, stage)
    }
    @Synchronized internal fun cancelledBySystem(ctx: Context, owner: String, ticket: Int) {
        val current = run(ctx, owner)?.takeIf { it.accepts(ticket) } ?: return
        save(ctx, owner, current.copy(phase = ReportPhase.CANCELLED, reason = "系统已停止报告任务"))
        stopMonitor(ticket)
        ReportNotifications.clearProgress(ctx, ticket)
        changed(ctx)
    }

    /** All I/O and HTTP calls stay in the module Worker; only a persisted checkpoint advances the deadline. */
    suspend fun execute(ctx: Context, owner: String, ticket: Int, updateForeground: suspend () -> Unit = {}): ReportExecution {
        val current = synchronized(this) { lifecycle(ctx).active(owner, ticket) }
        val calls = ReportLlmCalls(ticket, current.attempts, MoodLog::i)
        return try {
            executeReportAttempt(
                fail = { reason, stage -> fail(ctx, owner, ticket, reason, stage) },
                networkDeferred = { ReportJobService.networkDeferred(ctx) },
                deferred = { synchronized(this) { lifecycle(ctx).deferred(owner, ticket) } },
                failureReason = { error -> when (error) {
                    is ReplyRequestFailure -> error.message ?: error.kind.guidance
                    is ReportProblem -> requireNotNull(error.message)
                    else -> "报告读取或写入失败，请重试"
                } },
                logError = { MoodLog.e("REPORT_EXECUTION_ERROR ticket=$ticket", it) }
            ) {
                val draft = work(ctx, current)
                withReportProgressTimeout(remaining = { synchronized(this) { lifecycle(ctx).remaining(owner, ticket) } }) {
                    if (!draft.result.isFile) {
                        val input = draft.input.bufferedReader().use(ReportInput::readFrom)
                        require(input.sample.talker == current.talker && input.sample.messages.size == current.count) { "报告快照与任务不一致" }
                        MoodLog.i("REPORT_PICK_RANGE ticket=$ticket selected=${input.sample.messages.size}")
                        val config = settings(ctx)
                        if (current.count >= ReportAnalyzer.MIN_MESSAGES) {
                            if (!config.isConfigured) throw ReportProblem(MISSING_SETTINGS)
                            if (!destinationMatches(config, current.destination)) throw ReportProblem("整理与报告模型配置已变化，请重新生成报告")
                        }
                        TokenUsageMonitor.init(ctx)
                        synchronized(this) { lifecycle(ctx).analyzing(owner, ticket) }
                        MoodLog.i("REPORT_LLM_CALL ticket=$ticket stage=generate batches=${ReportWork.batchCount(input.sample.messages.size)}")
                        draft.generate(input, config, ReplyHttpClient(recordUsage = input.usage.recorder(),
                            observer = calls)) { file, json ->
                            synchronized(this) {
                                lifecycle(ctx).progress(owner, ticket) {
                                    ReportWork.write(file, json)
                                    MoodLog.i("REPORT_RENDER ticket=$ticket file=${file.name}")
                                }
                            }
                            updateForeground()
                        }
                    }
                    currentCoroutineContext().ensureActive()
                    synchronized(this) {
                        lifecycle(ctx).active(owner, ticket)
                        if (lifecycle(ctx).expire(owner, ticket)) throw ReportProgressTimeout()
                        val id = ReportStore.receive(ctx.filesDir, AnalysisCacheKey.digest(current.talker), draft.result.readText())
                        // Publish completion only after the closed, committed pair can actually be read.
                        ReportStore.open(ctx.filesDir, id)
                        MoodLog.i("REPORT_RENDER ticket=$ticket stage=store id=${id.stamp}")
                        check(prefs(ctx).edit().putString(UNREAD + owner, marker(id)).remove(JOB + owner).commit())
                        stopMonitor(ticket)
                        ReportNotifications.clearProgress(ctx, ticket)
                        ReportNotifications.completed(ctx, current, id)
                        draft.dir.deleteRecursively()
                        changed(ctx)
                        MoodLog.i("REPORT_DONE ticket=$ticket id=${id.stamp}")
                    }
                }
            }
        } finally { calls.close() }
    }
}
