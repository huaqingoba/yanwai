package dev.jev.wechatmood.memory

import android.content.Context
import android.os.Bundle
import android.os.SharedMemory
import dev.jev.wechatmood.core.AnalysisCacheKey
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.reply.ReplyHttpClient
import dev.jev.wechatmood.usage.ModelPrice
import dev.jev.wechatmood.usage.PricingStorage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

enum class LearningTrack(
    val captureField: String,
    val queueField: String,
    val historyField: String,
    val lastOrganizedField: String,
    val noticeField: String,
) {
    PROFILE("profileCaptureSince", "learning", "profileTidyHistory", "lastOrganized", "lastNotice"),
    STYLE("styleCaptureSince", "styleLearning", "styleTidyHistory", "styleLastOrganized", "styleLastNotice");
    internal val planField get() = historyField + "Plan"
    internal val checkpointField get() = historyField + "Checkpoint"
    internal val skippedField get() = historyField + "Skipped"
}

/** Receives observed chat bubbles. Each job belongs to one conversation, track, and consent epoch. */
object ContactLearning {
    private val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // One worker per track. A manual-only run can also receive an independent automatic trigger.
    private class Run(val job: Job, var allowAutomatic: Boolean, var inFlight: ContactBatch? = null)
    private val runs = mutableMapOf<String, Run>()
    private var historyGeneration = UUID.randomUUID()
    private const val THRESHOLD_KEY = "shared_learn_threshold"
    private val legacyThresholdKeys = listOf("style_learn_threshold", "style_learning_threshold",
        "profile_learn_threshold", "profile_learning_threshold", "learning_threshold")

    internal fun threshold(ctx: Context): Int {
        val prefs = MemoryStorage.prefs(ctx)
        return sharedThreshold { key -> if (prefs.contains(key)) prefs.getInt(key, ConversationQueue.MIN_THRESHOLD) else null }
    }

    /** The old drawer displayed the style value. Preserve it first when the two settings differed. */
    internal fun sharedThreshold(read: (String) -> Int?): Int {
        val shared = read(THRESHOLD_KEY)
        if (shared == ConversationQueue.ALL_THRESHOLD) return shared
        return (shared ?: legacyThresholdKeys.firstNotNullOfOrNull(read) ?: ConversationQueue.MIN_THRESHOLD)
            .coerceIn(ConversationQueue.LOWEST_THRESHOLD, ConversationQueue.MAX_THRESHOLD)
    }

    /** 宿主面板写阈值：立即落盘并让新阈值参与已有队列的再判定，不用等下一次采集。 */
    internal fun storeThreshold(ctx: Context, value: Int): Int = synchronized(MemoryStorage) {
        val clamped = if (value == ConversationQueue.ALL_THRESHOLD) value else
            value.coerceIn(ConversationQueue.LOWEST_THRESHOLD, ConversationQueue.MAX_THRESHOLD)
        val prefs = MemoryStorage.prefs(ctx)
        check(prefs.edit().putInt(THRESHOLD_KEY, clamped).commit())
        resume(ctx)
        clamped
    }

    internal fun styleOnlyRows(rows: List<ContactSample>): List<ContactSample> =
        rows.filter { it.authored && it.sent.speaker == "我" && it.sent.image == null && !it.sent.voice }

    // Called under the MemoryStorage lock after opt-out reaches disk.
    internal fun cancelAll(ctx: Context) {
        historyGeneration = UUID.randomUUID()
        val active = runs.values.map { it.job }
        runs.clear()
        active.forEach { it.cancel() }
        ContactRecoveryJob.disarm(ctx)
    }

    internal fun trackCleared(key: String, track: LearningTrack) {
        historyGeneration = UUID.randomUUID()
        runs.remove(jobKey(key, track))?.job?.cancel()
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
        synchronized(MemoryStorage) {
            val global = MemoryStorage.since(ctx)
            val more = MemoryStorage.prefs(ctx).all.any { (key, value) ->
                if (!key.startsWith("book.") || value !is String) return@any false
                val row = JSONObject(value)
                LearningTrack.entries.any { track ->
                    hasWork(track, global, row, ConversationQueue.read(row.optJSONObject(track.queueField)), threshold(ctx))
                }
            }
            if (!more) ContactRecoveryJob.disarm(ctx)
        }
    }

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
        global > 0 && queue.hasAutoWork(threshold, row.has(track.historyField) || row.has(track.planField),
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

    fun resume(ctx: Context) = synchronized(MemoryStorage) {
        val since = MemoryStorage.since(ctx)
        if (since == 0L) return@synchronized
        for ((key, value) in MemoryStorage.prefs(ctx).all) {
            if (!key.startsWith("book.") || value !is String) continue
            val row = JSONObject(value)
            for (track in LearningTrack.entries) {
                startIfReady(ctx.applicationContext, key, track, since, row)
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
    }

    fun flush(ctx: Context, key: String, track: LearningTrack = LearningTrack.PROFILE) = synchronized(MemoryStorage) {
        val since = MemoryStorage.since(ctx)
        if (since == 0L) return@synchronized
        val row = MemoryStorage.row(ctx, key) ?: return@synchronized
        val queue = ConversationQueue.read(row.optJSONObject(track.queueField))
        if (queue.pending.isEmpty() && queue.supplement.isEmpty()) return@synchronized
        val reserved = runs[jobKey(key, track)]?.inFlight?.messages()?.mapTo(mutableSetOf()) { it.id }.orEmpty()
        val next = queue.flush(limit = 0, inFlight = reserved)
        save(ctx, key, row, track, next)
        startIfReady(ctx.applicationContext, key, track, since, row, next, allowAutomatic = false)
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

    internal fun flushSelection(ctx: Context, key: String, track: LearningTrack, args: Bundle,
        newRow: () -> JSONObject? = { null }, plan: SharedMemory? = TidyHistoryTransfer.openWindows(args),
        readHistory: () -> List<ContactSample>): Bundle = synchronized(MemoryStorage) {
        val limit = args.getInt("limit", 0)
        val recent = args.getBoolean("recent")
        val allHistory = args.getBoolean("allHistory")
        val validLimit = when {
            allHistory -> recent && limit == ManualTidy.ALL_HISTORY_LIMIT
            recent -> limit in 1..ManualTidy.MAX_MESSAGES
            else -> limit >= 0
        }
        if (!validLimit)
            return@synchronized flushResult(false, "整理条数无效")
        val since = MemoryStorage.since(ctx)
        if (since == 0L) return@synchronized flushResult(false, "总开关未开启")
        val epoch = "$since/$historyGeneration"
        if (listOf("historyEpoch", "menuEpoch").any { args.containsKey(it) && args.getString(it) != epoch })
            return@synchronized flushResult(false, "整理状态已变化，请重新选择条数")
        val id = jobKey(key, track)
        val active = runs[id]
        if (args.getBoolean("statusOnly") && active != null) return@synchronized Bundle().apply { putBoolean("busy", true) }
        val row = MemoryStorage.row(ctx, key) ?: newRow() ?: return@synchronized flushResult(false, "聊天记录已移除")
        val queue = ConversationQueue.read(row.optJSONObject(track.queueField))
        val fullRun = row.optJSONObject(track.planField)?.getString("runId")
        fun tidyStatus() = Bundle().apply {
            putString("status", queue.status)
            putString("notice", FullTidy.notice(row, track))
            putBoolean("busy", active != null && queue.failures == 0)
            putBoolean("canRetry", queue.failures > 0 && ManualTidy.read(queue, row, track).canRetry)
            putString("menuEpoch", epoch)
        }
        if (args.getBoolean("statusOnly")) return@synchronized tidyStatus()
        if (args.containsKey("cancelFullRun")) {
            if (fullRun == null || fullRun != args.getString("cancelFullRun"))
                return@synchronized flushResult(false, "这次整理已结束")
            val next = FullTidy.interrupt(row, track, queue)
            save(ctx, key, row, track, next.copy(status = "已取消全量整理"))
            if (active?.inFlight?.manualSelection != false) runs.remove(id)?.job?.cancel()
            return@synchronized Bundle().apply { putBoolean("cancelled", true) }
        }
        if (active != null && fullRun != null && args.getBoolean("preview") && args.getBoolean("estimate")) {
            return@synchronized Bundle().apply { putString("activeFullRun", fullRun); putString("menuEpoch", epoch) }
        }
        if ((queue.manualIds.isNotEmpty() || row.has(track.historyField) || row.has(track.planField)) && active != null)
            return@synchronized flushResult(false, "上一次手动整理正在进行")
        val reserved = active?.inFlight?.messages()?.mapTo(mutableSetOf()) { it.id }.orEmpty()
        fun requestHistory() = Bundle().apply {
            putString("historyEpoch", epoch)
            putLongArray("reserved", reserved.toLongArray())
        }
        if (args.getBoolean("retryUnfinished")) {
            val work = ManualTidy.read(queue, row, track)
            if (active != null || !work.canRetry) return@synchronized flushResult(false, "未完成的整理已变化，请重新选择")
            if (!args.containsKey("historyEpoch")) {
                val incomplete = work.incompleteIds()
                if (incomplete.isNotEmpty()) return@synchronized requestHistory().apply {
                    putLongArray("refreshIds", incomplete.toLongArray())
                }
            }
            val rest = work.retry(readHistory())
            if (track == LearningTrack.PROFILE && args.containsKey("historyEpoch") &&
                rest.batch(threshold(ctx), track).messages().all { !it.complete }) {
                return@synchronized flushResult(false, "完整原文暂时读不到，未完成部分已保留")
            }
            rest.saveHistory(row, track)
            save(ctx, key, row, track, rest.queue)
            startIfReady(ctx.applicationContext, key, track, since, row, rest.queue, allowAutomatic = false, startFull = true)
            return@synchronized flushResult(true, count = rest.count)
        }
        if (args.getBoolean("preview")) return@synchronized requestHistory().apply {
            if (!args.getBoolean("estimate")) {
                putLongArray("queued", queue.flush(ManualTidy.ALL_HISTORY_LIMIT, reserved).manualIds.toLongArray())
                return@apply
            }
            val until = args.getLong("until", Long.MAX_VALUE)
            if (until == Long.MAX_VALUE) putAll(tidyStatus())
            val sizes = ContactBatch(queue.pending, queue.supplement).messages().asSequence()
                .filter { it.id <= until && it.id !in reserved && it.id !in queue.receipts }
                .sortedByDescending { it.id }.take(TidySize.PAGE).map { TidySize.of(it, track) }.toList()
            TidySize.put(this, sizes)
            val model = MemorySettings.model(ctx)
            PricingStorage(ctx).prices()[ModelPrice.normalizeKey(model)]?.let { putString("price", it.toJson().toString()) }
            FullTidy.checkpoint(row, track)?.takeIf { it.fresh(System.currentTimeMillis()) }?.let {
                putString("checkpoint", it.json().toString())
                putLongArray("checkpointSeen", FullTidy.seenAtCheckpoint(row, track, it).toLongArray())
            }
        }
        if (allHistory && plan != null) {
            check(args.getLongArray("previewReserved")?.toSet() == reserved) { "待整理队列已变化，请重新选择" }
            val windows = TidyHistoryTransfer.windows(plan)
            val count = windows.sumOf { it.count }
            require(count == args.getInt("expectedCount"))
            FullTidy.start(row, track, windows, reserved, args.getBoolean("resume"),
                args.getLong("shownUpTo"), args.getLong("shownAt"), System.currentTimeMillis(),
                args.getLongArray("shownSeen")?.toSet().orEmpty(), args.getInt("skipped"))
            val next = queue.copy(manualIds = emptySet(), failures = 0, retryAt = 0, status = "", retryBatchSize = 0)
            save(ctx, key, row, track, next)
            if (count > 0) startIfReady(ctx.applicationContext, key, track, since, row, next, allowAutomatic = false, startFull = true)
            return@synchronized flushResult(true, count = count).apply { putString("notice", FullTidy.notice(row, track)) }
        }
        val next = queue.flush(limit, reserved)
        if (recent && (allHistory || next.manualIds.size < limit) && !args.containsKey("historyEpoch"))
            return@synchronized requestHistory()
        if (allHistory && args.getBoolean("historyUnavailable"))
            return@synchronized flushResult(false, "聊天历史暂不可用，可以选择「全部待整理」")
        val history = if (recent) readHistory() else emptyList()
        val work = if (recent) ManualTidy.select(next, if (track == LearningTrack.STYLE) styleOnlyRows(history) else history,
            limit, reserved) else ManualTidy(next, emptyList())
        // An automatic request may have reserved some of the newest IDs during the host read.
        if (recent && work.needsOlderHistory(limit, history, reserved)) return@synchronized requestHistory()
        if (allHistory && args.containsKey("expectedCount") && args.getInt("expectedCount") != work.count)
            return@synchronized flushResult(false, "可用记录已变为 ${work.count} 条，请重新选择")
        if (work.count == 0) return@synchronized flushResult(false, when {
            args.getBoolean("historyUnavailable") -> "本机聊天历史暂时读不到，请稍后重试"
            reserved.isNotEmpty() -> "这个聊天的可用消息正在整理中"
            limit > 0 -> "这个聊天最近 ${limit} 条里没有可整理的内容"
            else -> "这个聊天没有可整理的内容"
        })
        row.remove(track.planField)
        row.remove(track.noticeField)
        row.remove(track.skippedField)
        work.saveHistory(row, track)
        save(ctx, key, row, track, work.queue)
        startIfReady(ctx.applicationContext, key, track, since, row, work.queue, allowAutomatic = false)
        flushResult(true, count = work.count)
    }

    /** Old hosts read the two track keys in the response. Both now use the same setting. */
    fun dispatchThreshold(ctx: Context, method: String, extras: Bundle?): Bundle = synchronized(MemoryStorage) {
        if (method == "memory_threshold_get") return@synchronized Bundle().apply {
            val value = threshold(ctx)
            putInt("value", value); putInt("style", value); putInt("profile", value)
        }
        require(method == "memory_threshold_put")
        val args = extras ?: Bundle()
        Bundle().apply { putInt("saved", storeThreshold(ctx, args.getInt("value", ConversationQueue.MIN_THRESHOLD))) }
    }

    private fun save(ctx: Context, key: String, row: JSONObject, track: LearningTrack, queue: ConversationQueue) {
        if (hasWork(track, MemoryStorage.since(ctx), row, queue, threshold(ctx))) ContactRecoveryJob.arm(ctx)
        MemoryStorage.save(ctx, key, row.put(track.queueField, queue.json()))
    }

    private fun jobKey(key: String, track: LearningTrack) = "$key:${track.name}"

    private fun startIfReady(ctx: Context, key: String, track: LearningTrack, since: Long, row: JSONObject,
        queue: ConversationQueue = ConversationQueue.read(row.optJSONObject(track.queueField)), allowAutomatic: Boolean = true,
        startFull: Boolean = false) {
        val id = jobKey(key, track)
        // A saved plan with no owning worker was interrupted by process death. Offer its checkpoint on the next selection.
        val ready = if (!startFull && id !in runs && row.has(track.planField) && !queue.paused) {
            FullTidy.interrupt(row, track, queue).also { save(ctx, key, row, track, it) }
        } else queue
        val limit = threshold(ctx)
        if (!hasWork(track, since, row, ready, limit, allowAutomatic)) return
        ContactRecoveryJob.arm(ctx)
        if (System.currentTimeMillis() < ready.retryAt) return
        runs[id]?.let { active ->
            if (allowAutomatic) active.allowAutomatic = true
            return
        }
        val job = worker.launch(start = CoroutineStart.LAZY) {
            var drained = false
            try {
                drain(ctx, key, track, since)
                drained = true
            } catch (e: CancellationException) {
                synchronized(MemoryStorage) {
                    if (runs[id]?.job === coroutineContext[Job] && MemoryStorage.since(ctx) == since) {
                        MemoryStorage.row(ctx, key)?.takeIf { it.has(track.planField) }?.let { row ->
                            interruptFull(ctx, key, row, track, ConversationQueue.read(row.optJSONObject(track.queueField)),
                                "整理已取消")
                        }
                    }
                }
                throw e
            } catch (e: Exception) {
                MoodLog.w("CONTACT_LEARNING_FAILED reason=UNKNOWN")
            } finally {
                synchronized(MemoryStorage) {
                    val active = runs[id]
                    if (active != null && active.job === coroutineContext[Job] && MemoryStorage.since(ctx) == since) {
                        runs.remove(id)
                        // A new batch can become ready between the final queue read and this cleanup.
                        if (drained) {
                            MemoryStorage.row(ctx, key)?.let { latest ->
                                startIfReady(ctx, key, track, since, latest, allowAutomatic = active.allowAutomatic, startFull = true)
                            }
                        }
                    }
                }
            }
        }
        runs[id] = Run(job, allowAutomatic)
        job.start()
    }

    private data class Request(val batch: ContactBatch, val known: List<MemoryFact>, val own: String,
        val talker: String, val contactName: String)

    private fun interruptFull(ctx: Context, key: String, row: JSONObject, track: LearningTrack,
        queue: ConversationQueue, reason: String) {
        val remaining = FullTidy.interrupt(row, track, queue)
        save(ctx, key, row, track, remaining.failed(System.currentTimeMillis(), reason))
    }

    /** Fetch the next frozen window outside the store lock, then verify the owner and membership again. */
    private suspend fun loadWindow(ctx: Context, key: String, id: String, track: LearningTrack, since: Long, job: Job?): Boolean {
        val (plan, talker) = synchronized(MemoryStorage) {
            if (runs[id]?.job !== job || MemoryStorage.since(ctx) != since) return false
            val row = MemoryStorage.row(ctx, key) ?: return false
            val plan = FullTidy.read(row, track) ?: return true
            val queue = ConversationQueue.read(row.optJSONObject(track.queueField))
            if (queue.manualIds.isNotEmpty() || row.has(track.historyField)) return true
            plan.selection(queue, emptyList())?.let {
                save(ctx, key, row, track, it.queue)
                return true
            }
            plan to row.getString("talker")
        }
        val window = plan.windows.first()
        val history = try {
            SettingsTidyHistory.read(ctx, key, talker, track, ManualTidy.ALL_HISTORY_LIMIT, plan.reserved, plan.after, window.upTo)
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { TidyHistoryReader.Result(emptyList(), false) }
        return synchronized(MemoryStorage) {
            if (runs[id]?.job !== job || MemoryStorage.since(ctx) != since) return@synchronized false
            val row = MemoryStorage.row(ctx, key) ?: return@synchronized false
            if (FullTidy.read(row, track) != plan) return@synchronized false
            val queue = ConversationQueue.read(row.optJSONObject(track.queueField))
            val work = plan.selection(queue, history.rows)
            if (work == null) {
                interruptFull(ctx, key, row, track, queue,
                    if (history.available) "聊天记录已变化，请重新选择" else "聊天历史暂不可用，请稍后重试")
                return@synchronized false
            }
            work.saveHistory(row, track)
            save(ctx, key, row, track, work.queue)
            true
        }
    }

    private suspend fun drain(ctx: Context, key: String, track: LearningTrack, since: Long) {
        var skippedInRun = false
        val id = jobKey(key, track)
        val job = currentCoroutineContext()[Job]
        while (true) {
            if (!loadWindow(ctx, key, id, track, since, job)) return
            val task = synchronized(MemoryStorage) {
                val active = runs[id] ?: return
                if (active.job !== job || MemoryStorage.since(ctx) != since) return
                val row = MemoryStorage.row(ctx, key) ?: return
                val queue = ConversationQueue.read(row.optJSONObject(track.queueField))
                val limit = threshold(ctx)
                val hasHistory = row.has(track.historyField)
                if (System.currentTimeMillis() < queue.retryAt || !hasWork(track, since, row, queue, limit, active.allowAutomatic)) return
                val started = queue.started(limit, hasHistory)
                save(ctx, key, row, track, started)
                val talker = row.optString("talker")
                val label = row.optString("alias").ifBlank { row.optString("name").ifBlank { talker } }
                val batch = ManualTidy.read(started, row, track).batch(limit, track)
                active.inFlight = batch
                Request(batch, MemoryStorage.book(row).facts.values.toList(),
                    row.optString("ownStyle"), talker, label)
            }
            var failure = "整理失败，稍后重试"
            var skippedImages = false
            val result = try {
                val config = MemorySettings.settings(ctx)
                if (!config.isConfigured) {
                    failure = "待配置回复模型"
                    MoodLog.w("CONTACT_LEARNING_REQUEST_FAILED reason=NOT_CONFIGURED")
                    null
                } else {
                    val capabilityKey = "image_unsupported." + AnalysisCacheKey.digest(config.endpoint, config.model, config.apiKey)
                    val prefs = MemoryStorage.prefs(ctx)
                    val skipImages = track == LearningTrack.STYLE || prefs.getBoolean(capabilityKey, false)
                    val request = ContactModelRequest.prepare(config, task.batch, task.known, task.own,
                        includeImages = !skipImages, track = track) { token -> MemoryImages.dataUri(ctx, key, token) }
                    skippedImages = track == LearningTrack.PROFILE && skipImages && request.batch.messages().any { it.image != null }
                    val insights = ConversationBatchProtocol.extract(ReplyHttpClient(), config, request, task.known, track)
                    request to insights
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 2.7.7 没有类型化失败：可诊断的整理失败走 MemoryRequestFailure，其余只记类名。
                failure = (e as? MemoryRequestFailure)?.message?.takeIf { it.isNotBlank() } ?: "整理失败"
                MoodLog.w("CONTACT_LEARNING_REQUEST_FAILED " + e.javaClass.simpleName)
                null
            }
            synchronized(MemoryStorage) {
                val active = runs[id] ?: return
                if (MemoryStorage.since(ctx) != since || active.inFlight !== task.batch) return
                active.inFlight = null
                val row = MemoryStorage.row(ctx, key) ?: return
                val queue = ConversationQueue.read(row.optJSONObject(track.queueField))
                if (result == null) {
                    val failed = if (row.has(track.planField)) {
                        val outstanding = if (task.batch.manualSelection) emptyList() else task.batch.messages().map { it.id }
                        queue.pauseForRetry(failure, outstanding)
                    } else queue.failed(System.currentTimeMillis(), failure)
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
                if (revised) return@synchronized
                val now = System.currentTimeMillis()
                val remaining = if (track == LearningTrack.PROFILE) {
                    skippedInRun = skippedInRun || skippedImages
                    row.put(track.noticeField, if (skippedInRun) "当前模型不支持图片，已跳过本批图片。文字会继续整理。"
                        else if (processed.messages().all { it.image != null }) "图片已整理，暂无可引用的文字档案。"
                        else "")
                    work.finishProfile(row, request, insights, now, task.talker.endsWith("@chatroom"), task.batch)
                } else {
                    row.put("updated", now).put(track.lastOrganizedField, now)
                    val plan = FullTidy.forBatch(row, track, processed)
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
                    work.finished(processed, captured).also { rest ->
                        plan?.finished(row, track, processed.samples.map { it.sent.id }, rest, now)
                        rest.saveHistory(row, track)
                    }
                }
                save(ctx, key, row, track, remaining.queue)
                if (track == LearningTrack.PROFILE) MemoryImages.prune(ctx, key, remaining.queue)
                if (insights.unfinished != null) return
            }
        }
    }
}
