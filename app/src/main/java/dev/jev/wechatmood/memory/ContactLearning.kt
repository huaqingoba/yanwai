package dev.jev.wechatmood.memory

import android.content.Context
import android.content.SharedPreferences
import android.os.Bundle
import android.os.SharedMemory
import dev.jev.wechatmood.core.AnalysisCacheKey
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.reply.ReplyHttpClient
import dev.jev.wechatmood.reply.ReplyFailureKind
import dev.jev.wechatmood.reply.ReplyRequestFailure
import dev.jev.wechatmood.usage.ModelPrice
import dev.jev.wechatmood.usage.PricingStorage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

enum class LearningTrack(
    val thresholdKey: String,
    val captureField: String,
    val queueField: String,
    val historyField: String,
    val lastOrganizedField: String,
    val noticeField: String,
) {
    PROFILE("profile_learn_threshold", "profileCaptureSince", "learning", "profileTidyHistory", "lastOrganized", "lastNotice"),
    STYLE("style_learn_threshold", "styleCaptureSince", "styleLearning", "styleTidyHistory", "styleLastOrganized", "styleLastNotice");
    internal val resultField get() = historyField + "Result"
    internal val progressField get() = historyField + "Progress"
    internal val planField get() = historyField + "Plan"
    internal val checkpointField get() = historyField + "Checkpoint"
    internal val skippedField get() = historyField + "Skipped"
    internal val bufferField get() = historyField + "Buffer"
}

/** Receives observed chat bubbles. Each job belongs to one conversation, track, and consent epoch. */
object ContactLearning {
    private val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // One worker per track. A manual-only run can also receive an independent automatic trigger.
    private class Run(val job: Job, var allowAutomatic: Boolean, var inFlight: ContactBatch? = null)
    private val runs = mutableMapOf<String, Run>()
    private const val SHARED_THRESHOLD = "shared_learn_threshold"

    private fun SharedPreferences.thresholdValue(key: String) =
        if (contains(key)) getInt(key, ConversationQueue.MIN_THRESHOLD) else null

    internal fun threshold(ctx: Context, track: LearningTrack): Int {
        val prefs = MemoryStorage.prefs(ctx)
        return threshold(track) { prefs.thresholdValue(it) }
    }

    internal fun threshold(track: LearningTrack, read: (String) -> Int?): Int {
        val sharedOrTrack = read(SHARED_THRESHOLD) ?: read(track.thresholdKey)
        if (sharedOrTrack == ConversationQueue.ALL_THRESHOLD) return sharedOrTrack
        val legacy = track.thresholdKey.replace("_learn_", "_learning_")
        return (sharedOrTrack ?: read(legacy) ?: read("learning_threshold") ?: ConversationQueue.MIN_THRESHOLD)
            .coerceIn(ConversationQueue.LOWEST_THRESHOLD, ConversationQueue.MAX_THRESHOLD)
    }

    /** Migrate the last effective shared value and the new selection in one preferences transaction. */
    internal fun storeThreshold(ctx: Context, track: LearningTrack, value: Int): Int = synchronized(MemoryStorage) {
        val prefs = MemoryStorage.prefs(ctx)
        val edit = prefs.edit()
        val saved = updateThreshold(track, value, { prefs.thresholdValue(it) }) { key, n ->
            if (n == null) edit.remove(key) else edit.putInt(key, n)
        }
        check(edit.commit())
        resume(ctx, track)
        saved
    }

    internal fun updateThreshold(track: LearningTrack, value: Int, read: (String) -> Int?, write: (String, Int?) -> Unit): Int {
        val saved = if (value == ConversationQueue.ALL_THRESHOLD) value else
            value.coerceIn(ConversationQueue.LOWEST_THRESHOLD, ConversationQueue.MAX_THRESHOLD)
        if (read(SHARED_THRESHOLD) != null) {
            for (other in LearningTrack.entries) if (other != track) write(other.thresholdKey, threshold(other, read))
            write(SHARED_THRESHOLD, null)
        }
        write(track.thresholdKey, saved)
        return saved
    }

    internal fun styleOnlyRows(rows: List<ContactSample>): List<ContactSample> =
        rows.filter { it.authored && it.sent.speaker == "我" && it.sent.image == null && !it.sent.voice }

    // Called under the MemoryStorage lock after opt-out reaches disk.
    internal fun cancelAll(ctx: Context) {
        MemoryStorage.taskGate.revokeAll()
        val active = runs.values.map { it.job }
        runs.clear()
        active.forEach { it.cancel() }
        ContactRecoveryJob.disarm(ctx)
    }

    internal fun trackCleared(ctx: Context, key: String, track: LearningTrack) {
        MemoryStorage.taskGate.revoke(key, track)
        runs.remove(jobKey(key, track))?.job?.cancel()
        refreshRecovery(ctx)
    }

    internal suspend fun recover(ctx: Context) {
        resume(ctx)
        val active = synchronized(MemoryStorage) { runs.values.map { it.job } }
        try {
            active.joinAll()
        } catch (cancelled: CancellationException) {
            active.forEach { it.cancel() }
            throw cancelled
        }
        synchronized(MemoryStorage) { refreshRecovery(ctx) }
    }

    /** A shared wakeup belongs to all contacts and tracks, even while one item is being cleared. */
    private fun refreshRecovery(ctx: Context) {
        ContactRecoveryJob.reconcile(ctx) {
            val global = MemoryStorage.since(ctx)
            global > 0 && (runs.isNotEmpty() || MemoryStorage.contactKeys(ctx).any { key ->
                val row = MemoryStorage.row(ctx, key) ?: return@any false
                LearningTrack.entries.any { track ->
                    hasWork(track, global, row, ConversationQueue.read(row.optJSONObject(track.queueField)), threshold(ctx, track))
                }
            })
        }
    }

    private fun historyEpoch(since: Long, key: String, track: LearningTrack) =
        "$since/${MemoryStorage.taskGate.generation(key, track)}"

    fun dispatch(ctx: Context, uid: Int, method: String, account: String?, extras: Bundle?): Bundle =
        synchronized(MemoryStorage) {
            require(method == "conversation_state" || method == "conversation_collect")
            val globalSince = MemoryStorage.since(ctx)
            if (globalSince <= 0) return@synchronized if (method == "conversation_state") captureStates(0, null) else Bundle()
            val args = requireNotNull(extras)
            val talker = requireNotNull(args.getString("talker"))
            require(!talker.startsWith("gh_") && talker !in setOf("filehelper", "weixin", "fmessage", "newsapp"))
            val key = MemoryStorage.key(uid, account, talker)
            val row = MemoryStorage.row(ctx, key) ?: newContact(uid, requireNotNull(account), talker, args)
                .also { MemoryStorage.save(ctx, key, it) }
            if (method == "conversation_state") {
                for (track in LearningTrack.entries) {
                    if (captureState(track, globalSince, row)) startIfReady(ctx.applicationContext, key, track, globalSince, row)
                }
                return@synchronized captureStates(globalSince, row)
            }
            val track = LearningTrack.entries.firstOrNull { it.name == args.getString("track") } ?: return@synchronized Bundle()
            val since = args.getLong("since")
            val collected = collectRows(track, globalSince, row, talker, since, args.getLong("until", -1),
                args.getString("rows")) { MemoryImages.store(ctx, key, it) } ?: return@synchronized Bundle()
            if (collected.changed) save(ctx, key, row, track, collected.queue)
            if (track == LearningTrack.PROFILE) MemoryImages.prune(ctx, key, collected.queue)
            startIfReady(ctx.applicationContext, key, track, globalSince, row, collected.queue)
            Bundle().apply {
                putBoolean("success", true)
                putLong("since", since)
                putLongArray("acceptedIds", collected.acceptedIds)
            }
        }

    internal class Collected(val queue: ConversationQueue, val changed: Boolean, val acceptedIds: LongArray)

    internal fun collectRows(track: LearningTrack, globalSince: Long, row: JSONObject, talker: String,
        since: Long, until: Long, payload: String?, storeImage: (String) -> String): Collected? {
        if (since <= 0 || since != MemoryStorage.captureSince(track, globalSince, row) || until < 0) return null
        require(payload != null && payload.length <= 250_000)
        val data = JSONArray(payload)
        require(data.length() <= 100)
        val samples = (0 until data.length()).mapNotNull { index ->
            val sample = data.getJSONObject(index)
            require(sample.getString("talker") == talker)
            if (sample.optLong("id") > until) return@mapNotNull null
            if (track == LearningTrack.PROFILE) sample.remove("candidateBeforeEdit")
            if (sample.optString("kind") == "image") {
                if (track == LearningTrack.STYLE) return@mapNotNull null
                require(sample.optLong("observedAt") >= since && sample.optLong("id") > 0)
                sample.put("image", storeImage(sample.getString("image")))
            }
            ContactSample.read(sample, since)
        }
        val rows = if (track == LearningTrack.STYLE) styleOnlyRows(samples) else samples
        val queue = ConversationQueue.read(row.optJSONObject(track.queueField))
        // A stale or ineligible row must not move this track's cursor past a later valid observation.
        val lastAccepted = rows.maxOfOrNull { it.sent.id }
        val next = if (lastAccepted == null) queue else {
            val processed = MemoryStorage.processed(row, track)
            val pending = queue.pending.mapTo(hashSetOf()) { it.sent.id }
            // Pending rows may gain complete text; legacy rows may bring a new neighbour of a known anchor.
            queue.append(lastAccepted, rows.filter { it.kind == null || it.sent.id in pending || it.sent.id !in processed })
        }
        val changed = next != queue
        if (changed && rows.isNotEmpty()) {
            val name = data.objects().firstOrNull { it.optString("name").isNotBlank() }?.optString("name")
            if (!name.isNullOrBlank()) row.put("name", name.trim().take(64))
            row.put("updated", maxOf(row.optLong("updated"), rows.maxOf { it.sent.time }))
        }
        return Collected(next, changed, rows.map { it.sent.id }.toLongArray())
    }

    internal fun captureState(track: LearningTrack, globalSince: Long, row: JSONObject?) =
        MemoryStorage.captureSince(track, globalSince, row) > 0

    internal fun hasWork(track: LearningTrack, global: Long, row: JSONObject, queue: ConversationQueue,
        threshold: Int, allowAutomatic: Boolean = true) =
        global > 0 && !(track == LearningTrack.PROFILE && ProfileTidyPreview.ready(row)) &&
            queue.hasAutoWork(threshold, row.has(track.historyField) || row.has(track.planField),
            allowAutomatic && captureState(track, global, row))

    fun dispatchCapture(ctx: Context, uid: Int, method: String, account: String?, extras: Bundle?): Bundle =
        synchronized(MemoryStorage) {
            require(method == "capture_get" || method == "capture_put")
            fun result(since: Long, available: Boolean, reason: String = "") = Bundle().apply {
                putLong("since", since); putBoolean("enabled", since > 0); putBoolean("available", available); putString("reason", reason)
            }
            val args = extras ?: Bundle()
            val track = LearningTrack.entries.firstOrNull { it.name == args.getString("track") }
                ?: return@synchronized result(0, false, "请选择口吻或档案")
            val talker = args.getString("talker")
            if (talker.isNullOrBlank()) return@synchronized result(0, false, "联系人未知，请重新打开面板")
            if (account.isNullOrBlank()) return@synchronized result(0, false, "账号尚未确认，请重新打开面板")
            val global = MemoryStorage.since(ctx)
            val key = runCatching { MemoryStorage.key(uid, account, talker) }.getOrNull()
                ?: return@synchronized result(0, false, "无法定位这个聊天")
            val existing = MemoryStorage.row(ctx, key)
            if (method == "capture_get") return@synchronized result(MemoryStorage.captureSince(track, global, existing), global > 0)
            if (global == 0L) return@synchronized result(0, false, "「口吻与档案」总开关还没打开")
            val want = args.getBoolean("enabled")
            existing ?: newContact(uid, account, talker, args)
                .also { MemoryStorage.save(ctx, key, it) }
            MemoryStorage.setCapture(ctx, track, key, want)
            val after = MemoryStorage.captureSince(track, global, MemoryStorage.row(ctx, key))
            if ((after > 0) != want) return@synchronized result(after, true, "切换未生效，请重试")
            result(after, true)
        }

    internal fun newContact(uid: Int, account: String, talker: String, args: Bundle) = JSONObject()
        .put("talker", talker).put("account", AnalysisCacheKey.digest(uid.toString(), account).take(8))
        .put("name", args.getString("name").orEmpty().take(64)).apply {
            for (track in LearningTrack.entries) put(track.captureField, 0L)
        }

    private fun captureStates(globalSince: Long, row: JSONObject?) = Bundle().apply {
        for (track in LearningTrack.entries) {
            putBundle(track.name, Bundle().apply {
                putLong("since", MemoryStorage.captureSince(track, globalSince, row))
                putLong("from", row?.optJSONObject(track.queueField)?.optLong("cursor") ?: 0L)
            })
        }
    }

    fun resume(ctx: Context, only: LearningTrack? = null) = synchronized(MemoryStorage) {
        val since = MemoryStorage.since(ctx)
        if (since == 0L) return@synchronized
        for (key in MemoryStorage.contactKeys(ctx)) {
            val row = MemoryStorage.row(ctx, key) ?: continue
            for (track in LearningTrack.entries) {
                if (only == null || only == track) startIfReady(ctx.applicationContext, key, track, since, row)
            }
        }
    }

    // Called under the storage lock after the selected track's new consent epoch is committed.
    internal fun captureChanged(ctx: Context, key: String, track: LearningTrack, global: Long, row: JSONObject) {
        if (!captureState(track, global, row)) {
            val id = jobKey(key, track)
            runs[id]?.let { run ->
                run.allowAutomatic = false
                if (run.inFlight?.manualSelection == false) {
                    runs.remove(id)
                    run.job.cancel()
                }
            }
        }
        startIfReady(ctx.applicationContext, key, track, global, row)
        refreshRecovery(ctx)
    }

    fun flush(ctx: Context, key: String, track: LearningTrack = LearningTrack.PROFILE) = synchronized(MemoryStorage) {
        val since = MemoryStorage.since(ctx)
        if (since == 0L) return@synchronized
        val row = MemoryStorage.row(ctx, key) ?: return@synchronized
        if (track == LearningTrack.PROFILE && ProfileTidyPreview.exists(row)) return@synchronized
        val queue = ConversationQueue.read(row.optJSONObject(track.queueField))
        if (queue.pending.isEmpty() && queue.supplement.isEmpty()) return@synchronized
        val reserved = runs[jobKey(key, track)]?.inFlight?.messages()?.mapTo(mutableSetOf()) { it.id }.orEmpty()
        val next = queue.flush(limit = 0, inFlight = reserved)
        val work = ManualTidy(next, emptyList())
        if (work.count == 0) return@synchronized
        TidyProgress.start(row, track, work.estimate(track).windows.size, work.count)
        val first = FullTidy.attach(row, track, work)
        save(ctx, key, row, track, first.queue)
        startIfReady(ctx.applicationContext, key, track, since, row, first.queue, allowAutomatic = false, startFull = true)
    }

    /** First try the queue. A short selection requests history from the verified host before starting any work. */
    fun dispatchFlush(ctx: Context, uid: Int, account: String?, extras: Bundle?): Bundle {
        val args = extras ?: Bundle()
        return TidyHistoryTransfer.openWindows(args).use { plan ->
            val talker = args.getString("talker")
            val key = runCatching { MemoryStorage.key(uid, account, talker) }.getOrNull()
                ?: return flushResult(false, "无法定位这个聊天")
            val track = LearningTrack.entries.firstOrNull { it.name == args.getString("track") } ?: LearningTrack.PROFILE
            TidyHistoryTransfer.open(args).use { region ->
                flushSelection(ctx, key, track, args, { newContact(uid, requireNotNull(account), requireNotNull(talker), args) }, plan) {
                    TidyHistoryTransfer.read(region, args)
                }
            }
        }
    }

    private fun flushResult(started: Boolean, reason: String = "", count: Int = 0) = Bundle().apply {
        putBoolean("started", started); putString("reason", reason); putInt("count", count)
    }

    /** Read-only bridge, scoped by the same UID/account/talker key as the manual submission. */
    fun dispatchProgress(ctx: Context, uid: Int, account: String?, extras: Bundle?): Bundle = synchronized(MemoryStorage) {
        val args = extras ?: Bundle()
        val key = runCatching { MemoryStorage.key(uid, account, args.getString("talker")) }.getOrNull()
            ?: return@synchronized flushResult(false, "无法定位这个聊天")
        val track = LearningTrack.entries.firstOrNull { it.name == args.getString("track") }
            ?: return@synchronized flushResult(false, "请选择口吻或档案")
        tidyProgress(ctx, key, track)
    }

    internal fun tidyProgress(ctx: Context, key: String, track: LearningTrack): Bundle = synchronized(MemoryStorage) {
        val since = MemoryStorage.since(ctx)
        if (since == 0L) return@synchronized Bundle().apply {
            putBoolean("busy", false); putString("reason", "「口吻与档案」总开关未开启")
        }
        progressStatus(key, track, MemoryStorage.row(ctx, key) ?: JSONObject(), historyEpoch(since, key, track))
    }

    private fun progressStatus(key: String, track: LearningTrack, row: JSONObject, epoch: String): Bundle {
        val preview = if (track == LearningTrack.PROFILE) ProfileTidyPreview.result(row) else null
        val effective = if (track == LearningTrack.PROFILE) ProfileTidyPreview.working(row) else row
        val queue = ConversationQueue.read(effective.optJSONObject(track.queueField))
        val workerActive = runs[jobKey(key, track)] != null
        val plan = FullTidy.read(effective, track)
        val progress = TidyProgress.snapshot(effective, track, workerActive)
        val work = ManualTidy.read(queue, effective, track)
        return Bundle().apply {
            putString("menuEpoch", epoch)
            putString("notice", FullTidy.notice(effective, track))
            putBoolean("busy", preview == null && (workerActive || progress?.busy == true))
            putBoolean("canRetry", preview == null && progress?.busy != true &&
                (work.canRetry || plan != null || (progress?.phase == TidyPhase.FAILED && work.count > 0)))
            putString("status", progress?.message(track) ?: if (plan != null && workerActive) plan.progress(row, track) else queue.status)
            progress?.let {
                putString("tidyProgress", it.json().toString())
                putString("runId", it.runId); putString("phase", it.phase.name)
                putInt("currentBatch", it.currentBatch); putInt("totalBatches", it.totalBatches)
                putInt("completedBatches", it.completedBatches); putInt("processedMessages", it.processedMessages)
                putInt("totalMessages", it.totalMessages)
                putInt("added", it.added); putInt("updated", it.updated); putInt("deleted", it.deleted)
                putString("failure", it.reason)
                putBoolean("canCancel", it.busy)
            }
            if (preview != null) {
                putString("resultPreview", preview.json().toString())
                val skipped = progress?.takeIf { it.skippedFacts > 0 }?.completionSummary()?.let { "$it · " }.orEmpty()
                putString("status", "${skipped}整理结果待确认写入 · ${preview.summary}")
                putBoolean("canCancel", false)
                // Success feedback is delivered only after the draft has actually been published.
                remove("tidyProgress")
            }
            if (plan != null && workerActive) putString("activeFullRun", plan.runId)
        }
    }

    internal fun flushSelection(ctx: Context, key: String, track: LearningTrack, args: Bundle,
        newRow: () -> JSONObject? = { null }, plan: SharedMemory? = TidyHistoryTransfer.openWindows(args),
        readHistory: () -> List<ContactSample>): Bundle = synchronized(MemoryStorage) {
        val limit = args.getInt("limit", 0)
        val recent = args.getBoolean("recent")
        val allHistory = args.getBoolean("allHistory")
        val validLimit = when {
            allHistory -> recent && plan != null
            recent -> limit in 1..ManualTidy.MAX_MESSAGES
            else -> limit in 0..ManualTidy.MAX_MESSAGES
        }
        if (!validLimit)
            return@synchronized flushResult(false, "整理条数无效")
        val since = MemoryStorage.since(ctx)
        if (since == 0L) return@synchronized flushResult(false, "总开关未开启")
        val epoch = historyEpoch(since, key, track)
        if (listOf("historyEpoch", "menuEpoch").any { args.containsKey(it) && args.getString(it) != epoch })
            return@synchronized flushResult(false, "整理状态已变化，请重新选择条数")
        val id = jobKey(key, track)
        val active = runs[id]
        val row = MemoryStorage.row(ctx, key) ?: newRow() ?: return@synchronized flushResult(false, "聊天记录已移除")
        val queue = ConversationQueue.read(row.optJSONObject(track.queueField))
        val fullRun = row.optJSONObject(track.planField)?.getString("runId")
        fun tidyStatus() = progressStatus(key, track, row, epoch).apply {
            // Older app entry points can still watch their full-history run.
            val outcome = row.optJSONObject(track.resultField)
            val watching = args.getString("watchRun")
            if (watching != null && watching != TidyProgress.read(row, track)?.runId && watching != fullRun) {
                putString("status", outcome?.takeIf { it.optString("runId") == watching }?.optString("message") ?: "这次整理已结束")
                putBoolean("busy", false); putBoolean("canRetry", false); putBoolean("canCancel", false)
            }
        }
        if (args.getBoolean("statusOnly")) return@synchronized tidyStatus()
        if (track == LearningTrack.PROFILE && (args.containsKey("confirmPreview") || args.containsKey("discardPreview"))) {
            val confirmed = args.getString("confirmPreview")
            if (confirmed != null) {
                val automatic = ProfileTidyPreview.confirm(row, confirmed, args.getStringArrayList("acceptedPending")?.toSet().orEmpty())
                MemoryStorage.save(ctx, key, row)
                MemoryImages.prune(ctx, key, ConversationQueue.read(row.optJSONObject(track.queueField)))
                startIfReady(ctx.applicationContext, key, track, since, row, allowAutomatic = automatic, startFull = true)
            } else {
                ProfileTidyPreview.discard(row, requireNotNull(args.getString("discardPreview")))
                MemoryStorage.save(ctx, key, row)
            }
            return@synchronized progressStatus(key, track, row, epoch).apply {
                putBoolean("previewResolved", true)
                putString("status", if (confirmed != null) "已确认写入整理结果" else "已放弃本次整理结果，原文仍可重跑")
            }
        }
        if (track == LearningTrack.PROFILE && ProfileTidyPreview.exists(row)) {
            if (args.containsKey("cancelRun") || args.containsKey("cancelFullRun")) {
                val target = args.getString("cancelRun") ?: args.getString("cancelFullRun")
                if (!ProfileTidyPreview.cancel(row, target))
                    return@synchronized flushResult(false, "这次整理已结束")
                runs.remove(id)?.job?.cancel()
                MemoryStorage.save(ctx, key, row)
                return@synchronized progressStatus(key, track, row, epoch).apply { putBoolean("cancelled", true) }
            }
            return@synchronized tidyStatus().apply { putString("reason", "请先确认或放弃本次整理结果") }
        }
        if (args.containsKey("cancelRun") || args.containsKey("cancelFullRun")) {
            val target = args.getString("cancelRun") ?: args.getString("cancelFullRun")
            val remaining = target?.let { ManualTidy.cancel(row, track, queue, it) }
                ?: return@synchronized flushResult(false, "这次整理已结束")
            save(ctx, key, row, track, remaining)
            if (active?.inFlight?.manualSelection != false) runs.remove(id)?.job?.cancel()
            return@synchronized progressStatus(key, track, row, epoch).apply { putBoolean("cancelled", true) }
        }
        if (active != null && fullRun != null && args.getBoolean("preview") && args.getBoolean("estimate"))
            return@synchronized tidyStatus()
        if ((queue.manualIds.isNotEmpty() || row.has(track.historyField) || row.has(track.planField)) && active != null)
            return@synchronized flushResult(false, "上一次手动整理正在进行")
        val reserved = active?.inFlight?.messages()?.mapTo(mutableSetOf()) { it.id }.orEmpty()
        fun requestHistory() = Bundle().apply {
            putString("historyEpoch", epoch)
            putLongArray("reserved", reserved.toLongArray())
        }
        if (args.getBoolean("retryUnfinished")) {
            val work = ManualTidy.read(queue, row, track)
            val interrupted = work.count > 0 && TidyProgress.read(row, track)?.let {
                it.busy || it.phase == TidyPhase.FAILED
            } == true
            if (active != null || (!work.canRetry && fullRun == null && !interrupted))
                return@synchronized flushResult(false, "未完成的整理已变化，请重新选择")
            if (!args.containsKey("historyEpoch")) {
                val incomplete = work.incompleteIds()
                if (incomplete.isNotEmpty()) return@synchronized requestHistory().apply {
                    putLongArray("refreshIds", incomplete.toLongArray())
                }
            }
            val refreshed = when {
                work.canRetry -> work.retry(readHistory())
                interrupted -> work.copy(queue = queue.pauseForRetry("整理已中断", emptyList())).retry(readHistory())
                else -> work.copy(queue = queue.copy(failures = 0, retryAt = 0, status = ""))
            }
            var rest = if (fullRun != null) refreshed.copy(queue = refreshed.queue.copy(retryBatchSize = 0)) else refreshed
            if (track == LearningTrack.PROFILE && args.containsKey("historyEpoch") &&
                rest.batch(threshold(ctx, track), track).messages().let { it.isNotEmpty() && it.all { !it.complete } }) {
                return@synchronized flushResult(false, "完整原文暂时读不到，未完成部分已保留")
            }
            rest.saveHistory(row, track)
            val batches = FullTidy.read(row, track)?.windows?.size ?: rest.estimate(track).windows.size
            val messages = FullTidy.read(row, track)?.windows?.sumOf { it.count } ?: rest.count
            TidyProgress.retry(row, track, batches, messages, fullRun)
            if (fullRun == null && rest.count > 0) rest = FullTidy.attach(row, track, rest)
            save(ctx, key, row, track, rest.queue)
            startIfReady(ctx.applicationContext, key, track, since, row, rest.queue, allowAutomatic = false, startFull = true)
            return@synchronized flushResult(true, count = messages).apply { putAll(progressStatus(key, track, row, epoch)) }
        }
        fun Bundle.putOrganizedCount(processed: ProcessedMessages) {
            putInt("processedCount", processed.count)
            putBoolean("processedLowerBound", processed.lowerBound || (processed.count == 0 && row.optLong(track.lastOrganizedField) > 0))
        }
        if (args.getBoolean("preview")) return@synchronized requestHistory().apply {
            if (track == LearningTrack.PROFILE) putInt("reviewableFacts",
                MemoryFreshness.reviewableCount(MemoryStorage.book(row).facts.values))
            if (!args.getBoolean("estimate")) {
                putLongArray("queued", queue.flush(0, reserved).manualIds.toLongArray())
                return@apply
            }
            val until = args.getLong("until", Long.MAX_VALUE)
            if (until == Long.MAX_VALUE) {
                putAll(tidyStatus())
                val processed = MemoryStorage.processed(row, track)
                putOrganizedCount(processed)
                FullTidy.checkpoint(row, track)?.takeIf { it.fresh(System.currentTimeMillis()) }?.let { cp ->
                    putString("checkpoint", cp.json().toString())
                    val before = args.getLong("seenBefore", Long.MAX_VALUE)
                    val ids = processed.through(cp.lastBatchUpTo).filter { it <= before }.sortedDescending().take(TidySize.PAGE)
                    putLongArray("checkpointSeen", ids.toLongArray())
                }
                if (args.containsKey("seenBefore")) return@apply
            }
            val captured = ContactBatch(queue.pending, queue.supplement)
            val sizes = captured.messages().asSequence()
                .filter { it.id <= until && it.id !in queue.receipts }
                .sortedByDescending { it.id }.take(TidySize.PAGE).map { TidySize.of(it, track, it.id in captured.authoredOwn) }.toList()
            TidySize.put(this, sizes)
            val model = MemorySettings.model(ctx)
            PricingStorage(ctx).prices()[ModelPrice.normalizeKey(model)]?.let { putString("price", it.toJson().toString()) }
        }
        fun repeatWarning(ids: List<Long>, estimate: () -> TidyEstimate): Bundle? {
            val processed = MemoryStorage.processed(row, track)
            val confirmed = if (args.containsKey("confirmedSelection")) args.getLong("confirmedSelection") else null
            val signature = processed.repeatConfirmation(ids, confirmed) ?: return null
            val cost = estimate()
            return Bundle().apply {
                putLong("repeatSelection", signature)
                putInt("calls", cost.windows.size)
                putLong("tokens", cost.tokens)
                putString("menuEpoch", epoch)
            }
        }
        if (plan != null) {
            val windows = TidyHistoryTransfer.windows(plan)
            val count = windows.sumOf { it.count }
            require(count == args.getInt("expectedCount") && windows.all { it.count in 1..TidyEstimate.BATCH_MESSAGES })
            // A preflight is read-only. Only the subsequent confirmed call can publish a multi-batch job.
            if (allHistory && FullTidy.needsConfirmation(windows, args.getBoolean("confirmedFull"))) {
                return@synchronized Bundle().apply {
                    putBoolean("confirmFull", true)
                    putString("menuEpoch", epoch)
                    putOrganizedCount(MemoryStorage.processed(row, track))
                    putString("reason", "请在整理菜单中确认分批调用模型")
                }
            }
            val selected = if (allHistory) emptyList() else requireNotNull(args.getLongArray("selectionIds")).toList()
            if (!allHistory) {
                require(recent && count in 1..limit && selected.size == count && selected == selected.distinct().sorted())
                check(selected.none { it in reserved }) { "待整理队列已变化，请重新选择" }
                var i = 0
                for (window in windows) {
                    require(TidyWindow.of(selected.subList(i, i + window.count)) == window)
                    i += window.count
                }
                repeatWarning(selected) { TidyEstimate(windows, args.getLong("estimatedTokens"),
                    outputTokens = args.getLong("estimatedOutputTokens")) }?.let { return@synchronized it }
            }
            val shownSeen = args.getString("checkpointSelection")?.let { TidyWindow.read(JSONArray(it)) }
                ?: args.getLongArray("shownSeen")?.let { TidyWindow.membership(it.toList()) }
            val run = FullTidy.start(row, track, windows, emptySet(), args.getBoolean("resume"),
                args.getLong("shownUpTo"), args.getLong("shownAt"), System.currentTimeMillis(),
                shownSeen, args.getInt("skipped"), selectedIds = if (allHistory) null else selected.toSet())
            val next = queue.copy(manualIds = emptySet(), failures = 0, retryAt = 0, status = "", retryBatchSize = 0)
            save(ctx, key, row, track, next)
            if (count > 0) startIfReady(ctx.applicationContext, key, track, since, row, next, allowAutomatic = false, startFull = true)
            return@synchronized flushResult(true, count = count).apply {
                putAll(progressStatus(key, track, row, epoch))
                putString("notice", FullTidy.notice(row, track))
                if (count > 0) putString("activeFullRun", run.runId)
            }
        }
        val next = queue.flush(if (recent) 0 else limit, reserved)
        if (recent && !args.containsKey("historyEpoch"))
            return@synchronized requestHistory()
        val history = if (recent) readHistory() else emptyList()
        val work = if (recent) ManualTidy.select(next, if (track == LearningTrack.STYLE) styleOnlyRows(history) else history,
            limit, reserved, databaseAvailable = !args.getBoolean("historyUnavailable")) else ManualTidy(next, emptyList())
        // An automatic request may have reserved some of the newest IDs during the host read.
        if (recent && !args.getBoolean("historyUnavailable") && work.needsOlderHistory(limit, history, reserved)) return@synchronized requestHistory()
        if (work.count == 0) return@synchronized flushResult(false, when {
            args.getBoolean("historyUnavailable") -> args.getString("historyFailure") ?: "本机聊天历史暂时读不到，请稍后重试"
            reserved.isNotEmpty() -> "这个聊天的可用消息正在整理中"
            limit > 0 -> "这个聊天最近 ${limit} 条里没有可整理的内容"
            else -> "这个聊天没有可整理的内容"
        })
        if (limit > 0) {
            val ids = work.queue.manualIds + work.history.map { it.sent.id }
            repeatWarning(ids.toList()) {
                val rows = work.batch(threshold(ctx, track)).samples.map { TidySize.of(it.sent, track, it.authored) }
                TidyEstimate.of(rows, track, if (track == LearningTrack.PROFILE)
                    MemoryFreshness.reviewableCount(MemoryStorage.book(row).facts.values) else 0)
            }?.let { return@synchronized it }
        }
        row.remove(track.planField)
        row.remove(track.noticeField)
        row.remove(track.skippedField)
        row.remove(track.resultField)
        TidyProgress.start(row, track, work.estimate(track).windows.size, work.count)
        val first = FullTidy.attach(row, track, work)
        save(ctx, key, row, track, first.queue)
        startIfReady(ctx.applicationContext, key, track, since, row, first.queue, allowAutomatic = false, startFull = true)
        flushResult(true, count = work.count).apply { putAll(progressStatus(key, track, row, epoch)) }
    }

    fun dispatchThreshold(ctx: Context, method: String, extras: Bundle?): Bundle = synchronized(MemoryStorage) {
        // The single picker in older drawers occupied the style row.
        val track = extras?.getString("track")?.let(LearningTrack::valueOf) ?: LearningTrack.STYLE
        if (method == "memory_threshold_get") return@synchronized Bundle().apply {
            putInt("value", threshold(ctx, track))
            for (entry in LearningTrack.entries) putInt(entry.name.lowercase(), threshold(ctx, entry))
        }
        require(method == "memory_threshold_put" && extras != null && extras.containsKey("value"))
        Bundle().apply { putInt("saved", storeThreshold(ctx, track, extras.getInt("value"))) }
    }

    private fun save(ctx: Context, key: String, row: JSONObject, track: LearningTrack, queue: ConversationQueue) {
        if (hasWork(track, MemoryStorage.since(ctx), row, queue, threshold(ctx, track))) ContactRecoveryJob.arm(ctx)
        row.put(track.queueField, queue.json())
        if (track == LearningTrack.PROFILE && ProfileTidyPreview.isWorking(row)) {
            val latest = MemoryStorage.row(ctx, key) ?: return
            ProfileTidyPreview.saveWorking(latest, row)
            MemoryStorage.save(ctx, key, latest)
        } else MemoryStorage.save(ctx, key, row)
    }

    private fun learningRow(ctx: Context, key: String, track: LearningTrack): JSONObject? =
        MemoryStorage.row(ctx, key)?.let { if (track == LearningTrack.PROFILE) ProfileTidyPreview.working(it) else it }

    private fun jobKey(key: String, track: LearningTrack) = "$key:${track.name}"

    private fun startIfReady(ctx: Context, key: String, track: LearningTrack, since: Long, row: JSONObject,
        queue: ConversationQueue = ConversationQueue.read(row.optJSONObject(track.queueField)), allowAutomatic: Boolean = true,
        startFull: Boolean = false) {
        val id = jobKey(key, track)
        if (track == LearningTrack.PROFILE && ProfileTidyPreview.exists(row)) {
            runs[id]?.let { active ->
                if (allowAutomatic && !active.allowAutomatic) {
                    active.allowAutomatic = true
                    ProfileTidyPreview.allowAutomatic(row)
                    MemoryStorage.save(ctx, key, row)
                }
            }
            // A recovered draft remains reviewable; it must never silently rerun a paid request.
            if (id !in runs && !ProfileTidyPreview.ready(row)) {
                ProfileTidyPreview.finish(row, interrupted = true)
                MemoryStorage.save(ctx, key, row)
            }
            return
        }
        // A process interruption must remain retryable and must not silently restart a paid manual request.
        val ready = if (!startFull && id !in runs && !queue.paused &&
            (row.has(track.planField) || TidyProgress.read(row, track)?.busy == true)) {
            val reason = "整理已中断，请重试未完成部分"
            TidyProgress.fail(row, track, reason)
            queue.pauseForRetry(reason, emptyList()).also { save(ctx, key, row, track, it) }
        } else queue
        val limit = threshold(ctx, track)
        if (!hasWork(track, since, row, ready, limit, allowAutomatic)) return
        ContactRecoveryJob.arm(ctx)
        if (System.currentTimeMillis() < ready.retryAt) return
        runs[id]?.let { active ->
            if (allowAutomatic) active.allowAutomatic = true
            return
        }
        if (track == LearningTrack.PROFILE && MemoryStorage.previewAfterTidy(ctx)) {
            ProfileTidyPreview.begin(row, enabled = true, allowAutomatic = allowAutomatic)
            MemoryStorage.save(ctx, key, row)
        }
        val authorization = MemoryStorage.taskGate.begin(key, track, since)
        val job = worker.launch(start = CoroutineStart.LAZY) {
            var drained = false
            try {
                drain(ctx, key, track, since, authorization)
                drained = true
            } catch (e: CancellationException) {
                synchronized(MemoryStorage) {
                    if (runs[id]?.job === coroutineContext[Job] && MemoryStorage.since(ctx) == since) {
                        learningRow(ctx, key, track)?.let { row ->
                            val reason = "整理已中断，请重试未完成部分"
                            val pending = ConversationQueue.read(row.optJSONObject(track.queueField))
                            if (row.has(track.planField)) pauseFull(ctx, key, row, track, pending, reason)
                            else if (TidyProgress.read(row, track)?.busy == true) {
                                TidyProgress.fail(row, track, reason)
                                save(ctx, key, row, track, pending.pauseForRetry(reason, emptyList()))
                            }
                        }
                    }
                }
                throw e
            } catch (e: Exception) {
                MoodLog.w("CONTACT_LEARNING_FAILED reason=UNKNOWN")
                synchronized(MemoryStorage) {
                    if (runs[id]?.job === coroutineContext[Job] && MemoryStorage.since(ctx) == since) {
                        learningRow(ctx, key, track)?.let { latest ->
                            val reason = TidyProgress.failureReason(e)
                            TidyProgress.fail(latest, track, reason)
                            val pending = ConversationQueue.read(latest.optJSONObject(track.queueField))
                            save(ctx, key, latest, track, pending.pauseForRetry(reason, emptyList()))
                        }
                    }
                }
            } finally {
                synchronized(MemoryStorage) {
                    val active = runs[id]
                    if (active != null && active.job === coroutineContext[Job] && MemoryStorage.since(ctx) == since) {
                        runs.remove(id)
                        if (track == LearningTrack.PROFILE) MemoryStorage.row(ctx, key)?.takeIf(ProfileTidyPreview::exists)?.let {
                            ProfileTidyPreview.finish(it)
                            MemoryStorage.save(ctx, key, it)
                        }
                        // A new batch can become ready between the final queue read and this cleanup.
                        if (drained) {
                            MemoryStorage.row(ctx, key)?.let { latest ->
                                startIfReady(ctx, key, track, since, latest, allowAutomatic = active.allowAutomatic, startFull = true)
                            }
                        }
                        refreshRecovery(ctx)
                    }
                }
            }
        }
        runs[id] = Run(job, allowAutomatic)
        job.start()
    }

    private data class Request(val batch: ContactBatch, val known: List<MemoryFact>, val own: String,
        val talker: String, val window: TidyWindow?)

    private fun pauseFull(ctx: Context, key: String, row: JSONObject, track: LearningTrack,
        queue: ConversationQueue, reason: String) {
        val plan = FullTidy.read(row, track) ?: return
        val message = plan.failure(row, track, reason)
        plan.recordResult(row, track, message)
        TidyProgress.fail(row, track, message)
        save(ctx, key, row, track, queue.pauseForRetry(reason, emptyList()))
    }

    /** Fetch the next frozen window outside the store lock, then verify the owner and membership again. */
    private suspend fun loadWindow(ctx: Context, key: String, id: String, track: LearningTrack, since: Long, job: Job?): Boolean {
        val (plan, talker) = synchronized(MemoryStorage) {
            if (runs[id]?.job !== job || MemoryStorage.since(ctx) != since) return false
            val row = learningRow(ctx, key, track) ?: return false
            val plan = FullTidy.read(row, track) ?: return true
            val queue = ConversationQueue.read(row.optJSONObject(track.queueField))
            if (queue.manualIds.isNotEmpty() || row.has(track.historyField)) return true
            val local = plan.selection(queue, FullTidy.buffered(row, track))
            if (local != null && local.batch(ConversationQueue.MIN_THRESHOLD).messages().all { it.complete || it.image != null }) {
                local.saveHistory(row, track)
                save(ctx, key, row, track, local.queue)
                return true
            }
            plan to row.getString("talker")
        }
        val window = plan.windows.first()
        try {
            return FullTidy.attempt(retry = true) {
                // Exclusions may span an entire previous run. Keep them in the settings process;
                // each Binder read carries only a page of this ID range.
                val rows = mutableListOf<ContactSample>()
                val pageSize = minOf(TidySize.PAGE, window.count + 1)
                var upper = window.upTo
                var unavailable: String? = null
                do {
                    val page = SettingsTidyHistory.read(ctx, key, talker, track, pageSize, emptySet(), plan.after, upper)
                    if (!page.available) {
                        unavailable = page.failure ?: "聊天历史暂不可用"
                        break
                    }
                    rows += page.rows.filter { plan.includes(it.sent.id) }
                    if (page.rows.size < pageSize || rows.size > window.count) break
                    upper = page.rows.minOf { it.sent.id } - 1
                } while (upper > plan.after)
                synchronized(MemoryStorage) {
                    if (runs[id]?.job !== job || MemoryStorage.since(ctx) != since) return@synchronized false
                    val row = learningRow(ctx, key, track) ?: return@synchronized false
                    if (FullTidy.read(row, track) != plan) return@synchronized false
                    val queue = ConversationQueue.read(row.optJSONObject(track.queueField))
                    val work = checkNotNull(plan.selection(queue, rows)) { unavailable ?: "聊天记录已变化，请重新选择" }
                    if (unavailable != null) check(work.batch(ConversationQueue.MIN_THRESHOLD).messages().all { it.complete || it.image != null }) {
                        unavailable
                    }
                    work.saveHistory(row, track)
                    save(ctx, key, row, track, work.queue)
                    true
                }
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            synchronized(MemoryStorage) {
                if (runs[id]?.job !== job || MemoryStorage.since(ctx) != since) return false
                val row = learningRow(ctx, key, track) ?: return false
                if (FullTidy.read(row, track) == plan)
                    pauseFull(ctx, key, row, track, ConversationQueue.read(row.optJSONObject(track.queueField)),
                        e.message ?: "无法读取本批聊天记录")
            }
            return false
        }
    }

    private suspend fun drain(ctx: Context, key: String, track: LearningTrack, since: Long,
        authorization: MemoryTaskGate.Ticket) {
        var skippedInRun = false
        val id = jobKey(key, track)
        val job = currentCoroutineContext()[Job]
        while (true) {
            currentCoroutineContext().ensureActive()
            MemoryStorage.withAuthorization(ctx, authorization) { Unit }
            if (!loadWindow(ctx, key, id, track, since, job)) return
            val task = synchronized(MemoryStorage) {
                val active = runs[id] ?: return
                if (active.job !== job || MemoryStorage.since(ctx) != since) return
                val row = learningRow(ctx, key, track) ?: return
                val queue = ConversationQueue.read(row.optJSONObject(track.queueField))
                val limit = threshold(ctx, track)
                val hasHistory = row.has(track.historyField)
                // A plan can be submitted between loadWindow and taking the worker lock.
                if (row.has(track.planField) && !hasHistory && queue.manualIds.isEmpty()) return@synchronized null
                if (System.currentTimeMillis() < queue.retryAt || !hasWork(track, since, row, queue, limit, active.allowAutomatic)) return
                val started = queue.started(limit, hasHistory)
                save(ctx, key, row, track, started)
                val talker = row.optString("talker")
                val work = ManualTidy.read(started, row, track)
                // A saved window can predate today's smaller default. Preserve its frozen membership.
                val batch = if (row.has(track.planField)) work.batch(limit).copy(compact = true) else work.batch(limit, track)
                active.inFlight = batch
                Request(batch, MemoryStorage.book(row).facts.values.toList(),
                    row.optString("ownStyle"), talker, FullTidy.forBatch(row, track, batch)?.windows?.first())
            } ?: continue
            var failure = "整理失败，稍后重试"
            var configurationFailure = false
            var skippedImages = false
            val result = try {
                currentCoroutineContext().ensureActive()
                val config = MemorySettings.settings(ctx)
                if (!config.isConfigured) throw MemoryRequestFailure("待配置回复模型")
                val capabilityKey = "image_unsupported." + AnalysisCacheKey.digest(config.endpoint, config.model, config.apiKey)
                val skipImages = track == LearningTrack.STYLE || MemoryStorage.prefs(ctx).getBoolean(capabilityKey, false)
                val request = ContactModelRequest.prepare(config, task.batch, task.known, task.own,
                    includeImages = !skipImages, track = track,
                    expiredFacts = if (track == LearningTrack.PROFILE && task.batch.manualSelection)
                        task.known.filter { MemoryFreshness.needsReview(it) }.take(5) else emptyList()) {
                    token -> MemoryImages.dataUri(ctx, key, token)
                }
                if (task.window != null) {
                    if (TidyWindow.membership(request.batch.samples.map { it.sent.id }) != task.window)
                        throw MemoryRequestFailure("本批记录已变化，请重新选择")
                    if (request.messages.any { !it.complete && it.image == null })
                        throw MemoryRequestFailure("本批有消息无法读取完整原文")
                }
                skippedImages = track == LearningTrack.PROFILE && skipImages && request.batch.messages().any { it.image != null }
                currentCoroutineContext().ensureActive()
                MemoryStorage.withAuthorization(ctx, authorization) { check(runs[id]?.job === job) }
                val insights = ConversationBatchProtocol.extract(ReplyHttpClient(), config, request, task.known, track,
                    singleAttempt = task.batch.manualSelection, onRetry = { number ->
                        synchronized(MemoryStorage) {
                            MemoryStorage.taskGate.requireCurrent(authorization, MemoryStorage.since(ctx))
                            if (runs[id]?.inFlight === task.batch && MemoryStorage.since(ctx) == since) {
                                learningRow(ctx, key, track)?.let { latest ->
                                    TidyProgress.retrying(latest, track, number)
                                    save(ctx, key, latest, track, ConversationQueue.read(latest.optJSONObject(track.queueField)))
                                }
                            }
                        }
                    })
                configurationFailure = insights.requestFailure?.kind in setOf(ReplyFailureKind.AUTH, ReplyFailureKind.QUOTA,
                    ReplyFailureKind.BAD_REQUEST, ReplyFailureKind.ENDPOINT, ReplyFailureKind.CONTEXT_LIMIT)
                request to insights
            } catch (e: TimeoutCancellationException) {
                failure = TidyProgress.failureReason(e)
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failure = TidyProgress.failureReason(e)
                configurationFailure = e is ReplyRequestFailure && e.kind in setOf(ReplyFailureKind.AUTH, ReplyFailureKind.QUOTA,
                    ReplyFailureKind.BAD_REQUEST, ReplyFailureKind.ENDPOINT, ReplyFailureKind.CONTEXT_LIMIT)
                MoodLog.w("CONTACT_LEARNING_REQUEST_FAILED " + e.javaClass.simpleName)
                null
            }
            synchronized(MemoryStorage) {
                val active = runs[id] ?: return
                if (MemoryStorage.since(ctx) != since || active.job !== job || active.inFlight !== task.batch) return
                MemoryStorage.taskGate.requireCurrent(authorization, MemoryStorage.since(ctx))
                active.inFlight = null
                val row = learningRow(ctx, key, track) ?: return
                val queue = ConversationQueue.read(row.optJSONObject(track.queueField))
                // A manual plan can arrive during an automatic call. Leave an unsuccessful automatic
                // batch pending and let the accepted plan load its own frozen selection.
                if (!task.batch.manualSelection && row.has(track.planField) && (result == null || result.second.unfinished != null))
                    return@synchronized
                if (result == null) {
                    if (task.window != null) {
                        if (configurationFailure) {
                            pauseFull(ctx, key, row, track, queue, failure)
                            return
                        }
                        val plan = FullTidy.read(row, track) ?: return
                        val rest = plan.defer(row, track, ManualTidy.read(queue, row, track), emptySet(), failure)
                        save(ctx, key, row, track, rest.queue)
                        if (rest.queue.paused) return
                        return@synchronized
                    }
                    val failed = if (task.batch.manualSelection) queue.pauseForRetry(failure, emptyList())
                        else queue.failed(System.currentTimeMillis(), failure)
                    if (task.batch.manualSelection) TidyProgress.fail(row, track, failure)
                    save(ctx, key, row, track, failed)
                    return
                }
                // A later observation can identify a candidate or a truncated source during a request.
                val (request, insights) = result
                val processed = request.batch
                val work = ManualTidy.read(queue, row, track)
                val captured = work.capturedPart(processed)
                val current = queue.pending.associateBy { it.sent.id }
                val revised = captured.samples.any { sample ->
                    val latest = current[sample.sent.id] ?: return@any false
                    (sample.authored && !latest.authored) || (sample.sent.complete && !latest.sent.complete)
                }
                if (revised) {
                    if (task.window != null) {
                        pauseFull(ctx, key, row, track, queue, "本批证据已变化，请重新选择")
                        return
                    }
                    return@synchronized
                }
                val now = System.currentTimeMillis()
                val remaining = if (track == LearningTrack.PROFILE) {
                    skippedInRun = skippedInRun || skippedImages
                    row.put(track.noticeField, if (skippedInRun) "当前模型不支持图片，已跳过本批图片。文字会继续整理。"
                        else if (processed.messages().all { it.image != null }) "图片已整理，暂无可引用的文字档案。"
                        else "")
                    work.finishProfile(row, request, insights, now, task.talker.endsWith("@chatroom"), task.batch,
                        continueUnfinished = task.window != null && !configurationFailure)
                } else {
                    val oldStyle = row.optString("ownStyle")
                    fun samples() = row.optJSONArray("ownSamples")?.let { arr ->
                        (0 until arr.length()).map { arr.optString(it) }
                    }.orEmpty()
                    val oldSamples = samples()
                    row.put("updated", now).put(track.lastOrganizedField, now)
                    val plan = FullTidy.forBatch(row, track, processed)
                    val tracksProgress = processed.manualSelection && (plan != null || !row.has(track.planField))
                    val styleProcessed = MemoryStorage.processed(row, track)
                    val facts = MemoryStorage.book(row).facts.values.toList()
                    if (insights.styleEvidence.any { plan?.fromStart == true || it !in styleProcessed } && row.optString("ownStyle") == task.own &&
                        !MemoryTurn.repeatsProfileInStyle(insights.ownStyle, facts)) {
                        row.put("ownStyle", insights.ownStyle)
                    }
                    val newSamples = request.messages.filter { it.id !in styleProcessed }
                        .filter { it.image == null && !it.voice && it.complete && it.speaker == "我" && it.id in processed.authoredOwn }
                        .map { it.text.trim() }
                        .filter { MemoryTurn.isGoodStyleSample(it) }
                    if (newSamples.isNotEmpty()) {
                        val existing = row.optJSONArray("ownSamples")?.let { arr ->
                            (0 until arr.length()).mapNotNull { arr.optString(it).takeIf(String::isNotBlank) }
                        }.orEmpty()
                        val merged = (existing + newSamples).distinct().takeLast(15)
                        row.put("ownSamples", JSONArray(merged))
                    }
                    row.put(track.noticeField, "")
                    styleProcessed.record(request.messages.map { it.id })
                    row.put("styleProcessed", JSONObject().also(styleProcessed::write))
                    if (tracksProgress) TidyProgress.addChanges(row, track,
                        TidyChanges.style(oldStyle, row.optString("ownStyle"), oldSamples, samples()))
                    work.finished(processed, captured).also { rest ->
                        plan?.finished(row, track, processed.samples.map { it.sent.id }, rest, now)
                        if (tracksProgress && plan == null)
                            TidyProgress.batchFinished(row, track, processed.samples.size, rest.estimate(track).windows.size)
                        rest.saveHistory(row, track)
                    }
                }
                val nextQueue = if (task.window != null && TidyProgress.read(row, track)?.phase == TidyPhase.FAILED)
                    remaining.queue.pauseForRetry(requireNotNull(TidyProgress.read(row, track)).reason, emptyList()) else remaining.queue
                save(ctx, key, row, track, nextQueue)
                if (track == LearningTrack.PROFILE && !ProfileTidyPreview.isWorking(row)) MemoryImages.prune(ctx, key, nextQueue)
                if (nextQueue.paused || (insights.unfinished != null && task.window == null)) return
            }
        }
    }
}
