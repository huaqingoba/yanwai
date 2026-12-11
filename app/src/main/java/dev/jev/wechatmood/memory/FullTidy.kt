package dev.jev.wechatmood.memory

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal data class BatchCheckpoint(val lastBatchUpTo: Long, val lastBatchAt: Long,
    val batches: Int, val totalBatches: Int, val messages: Int) {
    fun fresh(now: Long) = lastBatchUpTo > 0 && lastBatchAt > 0 && now >= lastBatchAt &&
        now - lastBatchAt < 24 * 60 * 60_000L

    fun json() = JSONObject().put("lastBatchUpTo", lastBatchUpTo).put("lastBatchAt", lastBatchAt)
        .put("batches", batches).put("totalBatches", totalBatches).put("messages", messages)

    companion object {
        fun read(data: JSONObject) = BatchCheckpoint(data.getLong("lastBatchUpTo"), data.getLong("lastBatchAt"),
            data.getInt("batches"), data.getInt("totalBatches"), data.getInt("messages"))
    }
}

internal data class DeferredTidyWindow(val after: Long, val window: TidyWindow) {
    fun json() = JSONObject().put("after", after).put("window", window.json())
    companion object {
        fun read(data: JSONObject) = DeferredTidyWindow(data.getLong("after"), TidyWindow.read(data.getJSONArray("window")))
    }
}

/** Plans retain ID boundaries. The manual buffer holds preloaded history and deferred source text. */
internal data class FullTidy(val windows: List<TidyWindow>, val after: Long, val reserved: Set<Long>,
    val runId: String = UUID.randomUUID().toString(), val skipped: Int = 0, val fromStart: Boolean = false,
    val selectedIds: Set<Long>? = null, val recentBatches: Int = 0,
    val deferred: List<DeferredTidyWindow> = emptyList(), val windowStarts: Map<Long, Long> = emptyMap()) {
    private val recent get() = selectedIds != null
    fun includes(id: Long) = id !in reserved && (selectedIds == null || id in selectedIds)

    fun completed(row: JSONObject, track: LearningTrack) = if (recent) recentBatches else checkpoint(row, track)?.batches ?: 0

    fun progress(row: JSONObject, track: LearningTrack): String {
        TidyProgress.read(row, track)?.takeIf { it.runId == runId }?.let { return "第 ${it.currentBatch}/${it.totalBatches} 批" }
        val done = completed(row, track)
        return "第 ${done + 1}/${done + windows.size} 批"
    }

    fun failure(row: JSONObject, track: LearningTrack, reason: String): String {
        TidyProgress.read(row, track)?.takeIf { it.runId == runId }?.let {
            return "已完成 ${it.completedBatches}/${it.totalBatches} 批，第 ${it.currentBatch} 批（${windows.first().count} 条）失败（$reason）"
        }
        val done = completed(row, track)
        return "已完成 $done/${done + windows.size} 批，第 ${done + 1} 批失败（$reason）"
    }

    fun recordResult(row: JSONObject, track: LearningTrack, message: String) {
        row.put(track.resultField, JSONObject().put("runId", runId).put("message", message))
    }

    fun selection(queue: ConversationQueue, history: List<ContactSample>): ManualTidy? {
        val window = windows.first()
        fun eligible(id: Long) = id > after && id <= window.upTo && includes(id)
        val frozen = queue.flush(0, reserved)
        val work = ManualTidy.select(frozen.copy(manualIds = frozen.manualIds.filterTo(linkedSetOf(), ::eligible),
            retryBatchSize = queue.retryBatchSize),
            history.filter { eligible(it.sent.id) }, window.count + 1, reserved)
        val ids = (work.queue.manualIds + work.history.map { it.sent.id }).sorted()
        return work.takeIf { ids.size == window.count && TidyWindow.of(ids) == window }
    }

    fun save(row: JSONObject, track: LearningTrack) {
        row.put(track.planField, JSONObject().put("windows", JSONArray(windows.map { it.json() }))
            .put("after", after).put("excludedIds", ProcessedMessages.encodeIds(reserved)).put("runId", runId)
            .put("skipped", skipped).put("fromStart", fromStart).put("recentBatches", recentBatches)
            .put("deferred", JSONArray(deferred.map { it.json() }))
            .put("windowStarts", JSONArray(windowStarts.map { JSONArray().put(it.key).put(it.value) }))
            .apply { selectedIds?.let { put("selectedIds", ProcessedMessages.encodeIds(it)) } })
    }

    /** Called in the same storage commit as the model result and removal of its submitted rows. */
    fun finished(row: JSONObject, track: LearningTrack, ids: List<Long>, rest: ManualTidy, now: Long) {
        val upTo = ids.max()
        val current = windows.first()
        check(ids.size + rest.count == current.count && ids.all { it > after && it <= current.upTo })
        saveBuffer(row, track, buffered(row, track).filterNot { it.sent.id in ids })
        val remaining = windows.drop(1).toMutableList()
        if (rest.count > 0) {
            val outstanding = (rest.queue.manualIds + rest.history.map { it.sent.id }).sorted()
            check(outstanding.first() > upTo && outstanding.last() == current.upTo)
            remaining.add(0, TidyWindow.of(outstanding))
        }
        TidyProgress.batchFinished(row, track, ids.size, remaining.size)
        if (remaining.isEmpty()) {
            if (deferred.isNotEmpty()) {
                if (!recent) {
                    val progress = requireNotNull(TidyProgress.read(row, track))
                    row.put(track.checkpointField, BatchCheckpoint(maxOf(checkpoint(row, track)?.lastBatchUpTo ?: 0, upTo),
                        now, progress.completedBatches, progress.totalBatches, progress.processedMessages).json())
                }
                restoreDeferred(row, track)
                return
            }
            val total = completed(row, track) + 1
            recordResult(row, track, "已完成 $total/$total 批" + TidyProgress.read(row, track)?.skipSummary("，").orEmpty())
            row.remove(track.planField)
            row.remove(track.bufferField)
            if (!recent) row.remove(track.checkpointField)
            if (skipped > 0) row.put(track.skippedField, skipped)
            return
        }
        if (recent) {
            copy(windows = remaining, after = if (rest.count > 0) upTo else windowStarts[remaining.first().upTo] ?: upTo,
                recentBatches = recentBatches + 1).save(row, track)
            return
        }
        val previous = checkpoint(row, track)
        val done = (previous?.batches ?: 0) + 1
        val progress = BatchCheckpoint(maxOf(previous?.lastBatchUpTo ?: 0, upTo), now, done,
            done + remaining.size, (previous?.messages ?: 0) + ids.size)
        row.put(track.checkpointField, progress.json())
        copy(windows = remaining, after = if (rest.count > 0) upTo else windowStarts[remaining.first().upTo] ?: upTo).save(row, track)
    }

    private fun restoreDeferred(row: JSONObject, track: LearningTrack) {
        val progress = requireNotNull(TidyProgress.read(row, track))
        copy(windows = deferred.map { it.window }, after = deferred.first().after,
            recentBatches = if (recent) progress.completedBatches else recentBatches,
            windowStarts = deferred.associate { it.window.upTo to it.after }, deferred = emptyList()).save(row, track)
        recordResult(row, track, progress.message(track))
    }

    /** Park only ID ranges, retain unacknowledged queue rows, and move on to the following window. */
    fun defer(row: JSONObject, track: LearningTrack, rest: ManualTidy, checked: Set<Long>, reason: String): ManualTidy {
        val current = windows.first()
        val outstanding = (rest.queue.manualIds + rest.history.map { it.sent.id }).sorted()
        check(outstanding.isNotEmpty() && outstanding.all { it > after && it <= current.upTo })
        val remaining = windows.drop(1)
        val next = copy(deferred = deferred + DeferredTidyWindow(after, TidyWindow.of(outstanding)), reserved = reserved + checked)
        requireNotNull(TidyProgress.read(row, track)).batchDeferred(current.count, checked.size, remaining.size, reason).save(row, track)
        var queue = rest.queue.copy(manualIds = emptySet(), failures = 0, retryAt = 0, status = "", retryBatchSize = 0)
        row.remove(track.historyField)
        saveBuffer(row, track, (rest.history + buffered(row, track)).distinctBy { it.sent.id }.filterNot { it.sent.id in checked })
        if (remaining.isEmpty()) {
            next.restoreDeferred(row, track)
            queue = queue.pauseForRetry(requireNotNull(TidyProgress.read(row, track)).reason, emptyList())
        } else {
            next.copy(windows = remaining, after = windowStarts[remaining.first().upTo] ?: current.upTo).save(row, track)
        }
        return ManualTidy(queue, emptyList())
    }

    companion object {
        fun buffered(row: JSONObject, track: LearningTrack) = row.optJSONArray(track.bufferField)?.objects().orEmpty()
            .map { requireNotNull(ContactSample.read(it, 1, TidyEstimate.BATCH_CHARS)) }

        private fun saveBuffer(row: JSONObject, track: LearningTrack, samples: List<ContactSample>) {
            if (samples.isEmpty()) row.remove(track.bufferField)
            else row.put(track.bufferField, JSONArray(samples.map { it.json() }))
        }

        /** Older entry points already loaded their history. Give them the same per-window recovery. */
        fun attach(row: JSONObject, track: LearningTrack, work: ManualTidy): ManualTidy {
            val progress = requireNotNull(TidyProgress.read(row, track))
            val plan = FullTidy(work.estimate(track).windows, 0, emptySet(), progress.runId,
                selectedIds = work.queue.manualIds + work.history.map { it.sent.id }, recentBatches = progress.completedBatches)
            plan.save(row, track)
            saveBuffer(row, track, work.history)
            val first = requireNotNull(plan.selection(work.queue, work.history))
            first.saveHistory(row, track)
            return first
        }

        fun needsConfirmation(windows: List<TidyWindow>, confirmed: Boolean) = windows.size > 1 && !confirmed

        suspend fun <T> attempt(retry: Boolean, action: suspend () -> T): T = try {
            action()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (!retry) throw failure
            currentCoroutineContext().ensureActive()
            action()
        }

        // A following automatic batch may update its own media notice before the panel reads the completion.
        fun notice(row: JSONObject, track: LearningTrack): String {
            val skipped = row.optInt(track.skippedField)
            val evidence = if (track == LearningTrack.PROFILE) TidyProgress.read(row, track)?.let {
                if (it.skippedFacts > 0 && it.phase == TidyPhase.SUCCEEDED) it.completionSummary() else it.skipSummary()
            }.orEmpty() else ""
            val media = listOf(row.optString(track.noticeField), evidence.takeIf { it.isNotEmpty() }?.let {
                "$it，可在档案页查看待确认列表"
            }.orEmpty()).filter { it.isNotEmpty() }.joinToString("\n")
            if (skipped == 0) return media
            val summary = "本次跳过了 $skipped 条可能已处理的消息，如需覆盖请选『全部聊天记录』从头重跑"
            return if (media.isEmpty()) summary else "$summary\n$media"
        }

        fun seenAtCheckpoint(row: JSONObject, track: LearningTrack, checkpoint: BatchCheckpoint): Set<Long> {
            return MemoryStorage.processed(row, track).through(checkpoint.lastBatchUpTo)
        }

        fun interrupt(row: JSONObject, track: LearningTrack, queue: ConversationQueue): ConversationQueue {
            row.remove(track.planField)
            row.remove(track.historyField)
            row.remove(track.bufferField)
            return queue.copy(manualIds = emptySet())
        }

        fun checkpoint(row: JSONObject, track: LearningTrack) = row.optJSONObject(track.checkpointField)?.let(BatchCheckpoint::read)

        fun windows(data: JSONArray) = (0 until data.length()).map { TidyWindow.read(data.getJSONArray(it)) }

        fun read(row: JSONObject, track: LearningTrack) = row.optJSONObject(track.planField)?.let {
            FullTidy(windows(it.getJSONArray("windows")), it.getLong("after"), it.optJSONArray("reserved")?.ids()?.toSet()
                ?: ProcessedMessages.decodeIds(it.optJSONArray("excludedIds")),
                it.getString("runId"), it.optInt("skipped"), it.optBoolean("fromStart"),
                it.optJSONArray("selectedIds")?.let(ProcessedMessages::decodeIds), it.optInt("recentBatches"),
                it.optJSONArray("deferred")?.objects()?.map(DeferredTidyWindow::read).orEmpty(),
                it.optJSONArray("windowStarts")?.let { starts -> (0 until starts.length()).associate { index ->
                    val range = starts.getJSONArray(index)
                    range.getLong(0) to range.getLong(1)
                } }.orEmpty())
        }

        fun forBatch(row: JSONObject, track: LearningTrack, batch: ContactBatch): FullTidy? {
            if (!batch.manualSelection) return null
            // An earlier automatic request can be retried manually while this plan waits for its first window.
            return read(row, track)?.takeIf { plan -> batch.samples.all { plan.includes(it.sent.id) } }
        }

        fun start(row: JSONObject, track: LearningTrack, windows: List<TidyWindow>, reserved: Set<Long>,
            resume: Boolean, shownUpTo: Long, shownAt: Long, now: Long,
            shownSeen: TidyWindow? = null, skipped: Int = 0, selectedIds: Set<Long>? = null): FullTidy {
            val saved = checkpoint(row, track)?.takeIf { it.fresh(now) }
            check(selectedIds != null || (shownUpTo == (saved?.lastBatchUpTo ?: 0L) && shownAt == (saved?.lastBatchAt ?: 0L))) {
                "整理断点已变化，请重新选择"
            }
            val exclude = if (resume) seenAtCheckpoint(row, track, requireNotNull(saved)) else emptySet()
            check(TidyWindow.membership(exclude) == shownSeen && skipped in 0..exclude.size) { "已整理记录已变化，请重新选择" }
            var last = 0L
            for (window in windows) {
                require(window.upTo > last && window.count in 1..TidyEstimate.BATCH_MESSAGES)
                last = window.upTo
            }
            if (selectedIds == null && (!resume || windows.isEmpty())) row.remove(track.checkpointField)
            row.remove(track.historyField)
            row.remove(track.bufferField)
            row.remove(track.planField)
            row.remove(track.noticeField)
            row.remove(track.skippedField)
            row.remove(track.resultField)
            // Freeze the same exclusions used for pricing. The first window may be below the old boundary.
            return FullTidy(windows, selectedIds?.minOrNull()?.minus(1) ?: 0L, reserved + exclude, skipped = skipped,
                fromStart = !resume && selectedIds == null, selectedIds = selectedIds).also {
                TidyProgress.start(row, track, windows.size, windows.sumOf { window -> window.count }, it.runId)
                if (windows.isNotEmpty()) it.save(row, track)
                else if (skipped > 0) row.put(track.skippedField, skipped)
            }
        }
    }
}
