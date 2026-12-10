package dev.jev.wechatmood.memory

import android.content.Context
import android.os.Bundle
import dev.jev.wechatmood.core.AnalysisCacheKey
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.reply.ReplyHttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

enum class LearningTrack(
    val queueField: String,
    val thresholdKey: String,
    val lastOrganizedField: String,
    val noticeField: String,
) {
    PROFILE("learning", "profile_learn_threshold", "lastOrganized", "lastNotice"),
    STYLE("styleLearning", "style_learn_threshold", "styleLastOrganized", "styleLastNotice"),
    ;

    /** 面板上一版写过的键名；老用户的值要能继续生效，读到新键为空时回落。 */
    val legacyThresholdKey: String
        get() = if (this == PROFILE) "profile_learning_threshold" else "style_learning_threshold"
}

/** Receives observed chat bubbles. Each job belongs to one conversation, track, and consent epoch. */
object ContactLearning {
    private val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobs = mutableMapOf<String, Job>()
    private const val THRESHOLD_KEY = "learning_threshold"

    /** 阈值按轨道读本模块的 prefs：新键 → 老键 → 旧的全局键，最后夹到可选区间。 */
    internal fun threshold(ctx: Context, track: LearningTrack = LearningTrack.PROFILE): Int {
        val prefs = MemoryStorage.prefs(ctx)
        val raw = when {
            prefs.contains(track.thresholdKey) -> prefs.getInt(track.thresholdKey, ConversationQueue.MIN_THRESHOLD)
            prefs.contains(track.legacyThresholdKey) -> prefs.getInt(track.legacyThresholdKey, ConversationQueue.MIN_THRESHOLD)
            else -> prefs.getInt(THRESHOLD_KEY, ConversationQueue.MIN_THRESHOLD)
        }
        return raw.coerceIn(ConversationQueue.LOWEST_THRESHOLD, ConversationQueue.MAX_THRESHOLD)
    }

    internal fun setThreshold(ctx: Context, value: Int, track: LearningTrack = LearningTrack.PROFILE) {
        require(value in ConversationQueue.LOWEST_THRESHOLD..ConversationQueue.MAX_THRESHOLD step ConversationQueue.THRESHOLD_STEP)
        if (threshold(ctx, track) == value) return
        MemoryStorage.prefs(ctx).edit().putInt(track.thresholdKey, value).apply()
    }

    /** 宿主面板写阈值：立即落盘并让新阈值参与已有队列的再判定，不用等下一次采集。 */
    internal fun storeThreshold(ctx: Context, track: LearningTrack, value: Int): Int {
        val clamped = value.coerceIn(ConversationQueue.LOWEST_THRESHOLD, ConversationQueue.MAX_THRESHOLD)
        val prefs = MemoryStorage.prefs(ctx)
        if (!prefs.contains(track.thresholdKey) || threshold(ctx, track) != clamped)
            check(prefs.edit().putInt(track.thresholdKey, clamped).commit())
        resume(ctx)
        return threshold(ctx, track)
    }

    internal fun styleOnlyRows(rows: List<ContactSample>): List<ContactSample> =
        rows.filter { it.authored && it.sent.speaker == "我" && it.sent.image == null && !it.sent.voice }

    // Called under the MemoryStorage lock after opt-out reaches disk.
    internal fun cancelAll(ctx: Context) {
        val active = jobs.values.toList()
        jobs.clear()
        active.forEach { it.cancel() }
        ContactRecoveryJob.disarm(ctx)
    }

    internal suspend fun recover(ctx: Context) {
        resume(ctx)
        val active = synchronized(MemoryStorage) { jobs.values.toList() }
        try {
            active.joinAll()
        } catch (cancelled: CancellationException) {
            active.forEach { it.cancel() }
            throw cancelled
        }
        synchronized(MemoryStorage) {
            val more = MemoryStorage.prefs(ctx).all.any { (key, value) ->
                if (!key.startsWith("book.") || value !is String) return@any false
                val row = JSONObject(value)
                LearningTrack.entries.any { track ->
                    ConversationQueue.read(row.optJSONObject(track.queueField)).hasAutoWork(threshold(ctx, track))
                }
            }
            if (!more) ContactRecoveryJob.disarm(ctx)
        }
    }

    fun dispatch(ctx: Context, uid: Int, method: String, account: String?, extras: Bundle?): Bundle =
        synchronized(MemoryStorage) {
            require(method == "conversation_state" || method == "conversation_collect")
            val globalSince = MemoryStorage.since(ctx)
            if (globalSince == 0L) return@synchronized state(0, 0, false)
            val args = requireNotNull(extras)
            val talker = requireNotNull(args.getString("talker"))
            require(!talker.startsWith("gh_") && talker !in setOf("filehelper", "weixin", "fmessage", "newsapp"))
            val key = MemoryStorage.key(uid, account, talker)
            val row = MemoryStorage.row(ctx, key) ?: JSONObject().put("talker", talker)
                .put("account", AnalysisCacheKey.digest(uid.toString(), requireNotNull(account)).take(8))
                .put("name", args.getString("name").orEmpty().take(64)).put("captureSince", 0)
                .also { MemoryStorage.save(ctx, key, it) }
            val since = MemoryStorage.captureSince(globalSince, row)
            if (since == 0L) return@synchronized state(0, 0, false)
            var profileQueue = ConversationQueue.read(row.optJSONObject(LearningTrack.PROFILE.queueField))
            var styleQueue = ConversationQueue.read(row.optJSONObject(LearningTrack.STYLE.queueField))
            if (method == "conversation_collect") {
                val until = args.getLong("until", -1)
                if (args.getLong("since") != since || until < 0)
                    return@synchronized state(since, profileQueue.cursor, false)
                val payload = requireNotNull(args.getString("rows"))
                require(payload.length <= 250_000)
                val data = JSONArray(payload)
                require(data.length() <= 100)
                val rows = (0 until data.length()).mapNotNull { index ->
                    val sample = data.getJSONObject(index)
                    require(sample.getString("talker") == talker)
                    if (sample.optString("kind") == "image") {
                        require(sample.optLong("observedAt") >= since && sample.optLong("id") > 0)
                        sample.put("image", MemoryImages.store(ctx, key, sample.getString("image")))
                    }
                    ContactSample.read(sample, since)
                }
                val profileNext = profileQueue.append(until, rows)
                val styleNext = styleQueue.append(until, styleOnlyRows(rows))
                if (profileNext != profileQueue || styleNext != styleQueue) {
                    if (rows.isNotEmpty()) {
                        val name = data.objects().firstOrNull { it.optString("name").isNotBlank() }?.optString("name")
                        if (!name.isNullOrBlank()) row.put("name", name.trim().take(64))
                        row.put("updated", maxOf(row.optLong("updated"), rows.maxOf { it.sent.time }))
                    }
                    if (profileNext != profileQueue) {
                        save(ctx, key, row, LearningTrack.PROFILE, profileNext)
                        profileQueue = profileNext
                    }
                    if (styleNext != styleQueue) {
                        save(ctx, key, row, LearningTrack.STYLE, styleNext)
                        styleQueue = styleNext
                    }
                }
                MemoryImages.prune(ctx, key, profileQueue)
                startIfReady(ctx.applicationContext, key, LearningTrack.PROFILE, globalSince, profileQueue)
                startIfReady(ctx.applicationContext, key, LearningTrack.STYLE, globalSince, styleQueue)
                return@synchronized state(since, profileQueue.cursor, true).apply {
                    putLongArray("acceptedIds", rows.map { it.sent.id }.toLongArray())
                }
            }
            startIfReady(ctx.applicationContext, key, LearningTrack.PROFILE, globalSince, profileQueue)
            startIfReady(ctx.applicationContext, key, LearningTrack.STYLE, globalSince, styleQueue)
            state(since, profileQueue.cursor, true)
        }

    /**
     * 会话级采集开关（面板「累计」）。2.7.7 的 `captureSince` 只有一份、不区分口吻/档案轨道，
     * 所以两个按钮只能同步反映同一状态；总开关关闭时如实回 available=false。
     * 读：没有任何记录 = 这个聊天还没单独开启过积累，回 false；有记录按 captureSince 的符号判。
     */
    internal fun captureState(globalSince: Long, row: JSONObject?): Boolean =
        row != null && MemoryStorage.captureSince(globalSince, row) > 0

    fun dispatchCapture(ctx: Context, uid: Int, method: String, account: String?, extras: Bundle?): Bundle =
        synchronized(MemoryStorage) {
            require(method == "capture_get" || method == "capture_put")
            fun result(enabled: Boolean, available: Boolean, reason: String = "") = Bundle().apply {
                putBoolean("enabled", enabled); putBoolean("available", available); putString("reason", reason)
            }
            val args = extras ?: Bundle()
            val talker = args.getString("talker")
            if (talker.isNullOrBlank()) return@synchronized result(false, false, "联系人未知，请重新打开面板")
            if (account.isNullOrBlank()) return@synchronized result(false, false, "账号尚未确认，请重新打开面板")
            val global = MemoryStorage.since(ctx)
            val key = runCatching { MemoryStorage.key(uid, account, talker) }.getOrNull()
                ?: return@synchronized result(false, false, "无法定位这个聊天")
            val existing = MemoryStorage.row(ctx, key)
            if (method == "capture_get") return@synchronized result(captureState(global, existing), global > 0)
            if (global == 0L) return@synchronized result(false, false, "「口吻与档案」总开关还没打开")
            val want = args.getBoolean("enabled")
            existing ?: JSONObject().put("talker", talker)
                .put("account", AnalysisCacheKey.digest(uid.toString(), account).take(8))
                .put("name", args.getString("name").orEmpty().take(64)).put("captureSince", 0)
                .also { MemoryStorage.save(ctx, key, it) }
            MemoryStorage.setCapture(ctx, key, want)
            val after = captureState(global, MemoryStorage.row(ctx, key))
            if (after != want) return@synchronized result(after, true, "切换未生效，请重试")
            result(after, true)
        }

    private fun state(since: Long, from: Long, success: Boolean) = Bundle().apply {
        putLong("since", since)
        putLong("from", from)
        putBoolean("success", success)
    }

    fun resume(ctx: Context) = synchronized(MemoryStorage) {
        val since = MemoryStorage.since(ctx)
        if (since == 0L) return@synchronized
        for ((key, value) in MemoryStorage.prefs(ctx).all) {
            if (!key.startsWith("book.") || value !is String) continue
            val row = JSONObject(value)
            for (track in LearningTrack.entries) {
                val queue = ConversationQueue.read(row.optJSONObject(track.queueField))
                startIfReady(ctx.applicationContext, key, track, since, queue)
            }
        }
    }

    fun flush(ctx: Context, key: String, track: LearningTrack = LearningTrack.PROFILE) = synchronized(MemoryStorage) {
        val since = MemoryStorage.since(ctx)
        if (since == 0L) return@synchronized
        val row = MemoryStorage.row(ctx, key) ?: return@synchronized
        val queue = ConversationQueue.read(row.optJSONObject(track.queueField))
        if (queue.pending.isEmpty() && queue.supplement.isEmpty()) return@synchronized
        val next = queue.flush()
        save(ctx, key, row, track, next)
        startIfReady(ctx.applicationContext, key, track, since, next)
    }

    /**
     * 宿主面板「整理」：把该聊天的待整理队列按当前阈值推入一次整理。
     * 与 [flush] 同一套落盘与启动逻辑，只是把「能不能开始」的原因带回微信进程。
     */
    fun dispatchFlush(ctx: Context, uid: Int, account: String?, extras: Bundle?): Bundle = synchronized(MemoryStorage) {
        val args = extras ?: Bundle()
        val talker = args.getString("talker")
        val track = LearningTrack.entries.firstOrNull { it.name == args.getString("track") } ?: LearningTrack.PROFILE
        fun result(started: Boolean, reason: String = "") = Bundle().apply {
            putBoolean("started", started); putString("reason", reason)
        }
        val since = MemoryStorage.since(ctx)
        if (since == 0L) return@synchronized result(false, "总开关未开启")
        if (talker.isNullOrBlank()) return@synchronized result(false, "联系人未知，请重新打开面板")
        val key = runCatching { MemoryStorage.key(uid, account, talker) }.getOrNull()
            ?: return@synchronized result(false, "无法定位这个聊天")
        val row = MemoryStorage.row(ctx, key)
            ?: return@synchronized result(false, "这个聊天还没有积累记录")
        val queue = ConversationQueue.read(row.optJSONObject(track.queueField))
        if (queue.pending.isEmpty() && queue.supplement.isEmpty()) return@synchronized result(false, "还没有待整理的对话")
        val next = queue.flush()
        save(ctx, key, row, track, next)
        startIfReady(ctx.applicationContext, key, track, since, next)
        result(true)
    }

    /** 宿主面板「条数」：读两条轨道当前阈值，或写入指定轨道的新阈值。 */
    fun dispatchThreshold(ctx: Context, method: String, extras: Bundle?): Bundle = synchronized(MemoryStorage) {
        if (method == "memory_threshold_get") return@synchronized Bundle().apply {
            putInt("style", threshold(ctx, LearningTrack.STYLE))
            putInt("profile", threshold(ctx, LearningTrack.PROFILE))
        }
        require(method == "memory_threshold_put")
        val args = extras ?: Bundle()
        val track = LearningTrack.entries.firstOrNull { it.name == args.getString("track") } ?: LearningTrack.PROFILE
        Bundle().apply { putInt("saved", storeThreshold(ctx, track, args.getInt("value", ConversationQueue.MIN_THRESHOLD))) }
    }

    private fun save(ctx: Context, key: String, row: JSONObject, track: LearningTrack, queue: ConversationQueue) {
        if (queue.hasAutoWork(threshold(ctx, track))) ContactRecoveryJob.arm(ctx)
        MemoryStorage.save(ctx, key, row.put(track.queueField, queue.json()))
    }

    private fun jobKey(key: String, track: LearningTrack) = "$key:${track.name}"

    private fun startIfReady(ctx: Context, key: String, track: LearningTrack, since: Long, queue: ConversationQueue) {
        val limit = threshold(ctx, track)
        if (queue.hasAutoWork(limit)) ContactRecoveryJob.arm(ctx)
        val id = jobKey(key, track)
        if (!queue.ready(System.currentTimeMillis(), limit) || jobs.containsKey(id)) return
        val job = worker.launch(start = CoroutineStart.LAZY) {
            var drained = false
            try {
                drain(ctx, key, track, since)
                drained = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                MoodLog.w("CONTACT_LEARNING_FAILED reason=UNKNOWN")
            } finally {
                synchronized(MemoryStorage) {
                    if (MemoryStorage.since(ctx) == since) {
                        jobs.remove(id)
                        // A new batch can become ready between the final queue read and this cleanup.
                        if (drained) {
                            val row = MemoryStorage.row(ctx, key)
                            startIfReady(ctx, key, track, since,
                                ConversationQueue.read(row?.optJSONObject(track.queueField)))
                        }
                    }
                }
            }
        }
        jobs[id] = job
        job.start()
    }

    private data class Request(val batch: ContactBatch, val known: List<MemoryFact>, val own: String,
        val talker: String, val contactName: String)

    private suspend fun drain(ctx: Context, key: String, track: LearningTrack, since: Long) {
        var skippedInRun = false
        while (true) {
            val task = synchronized(MemoryStorage) {
                if (MemoryStorage.since(ctx) != since) return
                val row = MemoryStorage.row(ctx, key) ?: return
                val queue = ConversationQueue.read(row.optJSONObject(track.queueField))
                val limit = threshold(ctx, track)
                if (!queue.ready(System.currentTimeMillis(), limit)) return
                val started = queue.started(limit)
                save(ctx, key, row, track, started)
                val talker = row.optString("talker")
                val label = row.optString("alias").ifBlank { row.optString("name").ifBlank { talker } }
                Request(started.batch(limit), MemoryStorage.book(row).facts.values.toList(),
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
                    val insights = if (request.messages.isEmpty()) BatchInsights(emptyList(), "") else {
                        ReplyHttpClient().request(config, request.payload) { body ->
                            ConversationBatchProtocol.parse(body, request.messages, request.batch.authoredOwn, task.known, track = track)
                        }
                    }
                    request.batch to insights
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
                if (MemoryStorage.since(ctx) != since) return
                val row = MemoryStorage.row(ctx, key) ?: return
                val queue = ConversationQueue.read(row.optJSONObject(track.queueField))
                if (result == null) {
                    save(ctx, key, row, track, queue.failed(System.currentTimeMillis(), failure))
                    return
                }
                // A later observation can identify a candidate or a truncated source during a request.
                val (processed, insights) = result
                val current = queue.pending.associateBy { it.sent.id }
                val revised = processed.samples.any { sample ->
                    val latest = current[sample.sent.id] ?: return@any false
                    (sample.authored && !latest.authored) || (sample.sent.complete && !latest.sent.complete)
                }
                if (revised) return@synchronized
                val now = System.currentTimeMillis()
                row.put("updated", now).put(track.lastOrganizedField, now)
                if (track == LearningTrack.PROFILE) {
                    val book = MemoryStorage.book(row)
                    book.apply(insights.changes, insights.changes.map { it.fact.messageId }.distinct())
                    book.compact(now, isGroup = task.talker.endsWith("@chatroom"))
                    row.put("book", book.json())
                    skippedInRun = skippedInRun || skippedImages
                    row.put(track.noticeField, if (skippedInRun) "当前模型不支持图片，已跳过本批图片。文字会继续整理。"
                        else if (processed.messages().all { it.image != null }) "图片已整理，暂无可引用的文字档案。"
                        else "")
                    val remaining = queue.finished(processed)
                    save(ctx, key, row, track, remaining)
                    MemoryImages.prune(ctx, key, remaining)
                } else {
                    val facts = MemoryStorage.book(row).facts.values.toList()
                    if (insights.ownStyle.isNotBlank() && !MemoryTurn.repeatsProfileInStyle(insights.ownStyle, facts)) {
                        row.put("ownStyle", insights.ownStyle)
                    }
                    val newSamples = processed.messages()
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
                    val remaining = queue.finished(processed)
                    save(ctx, key, row, track, remaining)
                }
            }
        }
    }
}
