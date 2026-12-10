package dev.jev.wechatmood.memory

import org.json.JSONArray
import org.json.JSONObject

/** History belongs only to this manual request. It never advances a capture cursor or creates a receipt. */
internal data class ManualTidy(val queue: ConversationQueue, val history: List<ContactSample>) {
    val count get() = queue.manualIds.size + history.size
    val canRetry get() = queue.failures > 0 && (count > 0 || queue.flushUntil > 0 || queue.supplement.isNotEmpty())

    fun needsOlderHistory(limit: Int, fetched: List<ContactSample>, inFlight: Set<Long>) =
        count < limit && fetched.size == limit && fetched.any { it.sent.id in inFlight }

    fun batch(threshold: Int, track: LearningTrack? = null): ContactBatch {
        if (history.isEmpty() && queue.manualIds.isEmpty()) return queue.batch(threshold)
        val queued = if (queue.manualIds.isEmpty()) emptyList() else queue.batch(threshold).samples
        // Split by ID so a successful prefix is a safe resume point even if timestamps are out of order.
        // ContactBatch.messages() still presents each request to the model in conversation order.
        val samples = (queued + history).sortedBy { it.sent.id }
        val limited = if (queue.retryBatchSize > 0) samples.take(queue.retryBatchSize) else samples
        val selected = if (track == null || limited.isEmpty()) limited else {
            val first = TidyEstimate.of(limited.map { TidySize.of(it.sent, track, it.authored) }, track).windows.first()
            limited.take(first.count)
        }
        return ContactBatch(selected, emptyList(), manualSelection = true, compact = track != null)
    }

    /** Facts, receipts, remaining text and the full-history checkpoint share one contact-row commit. */
    fun finishProfile(row: JSONObject, request: ContactModelRequest, insights: BatchInsights, now: Long,
        isGroup: Boolean, candidates: ContactBatch = request.batch): ManualTidy {
        val track = LearningTrack.PROFILE
        val plan = FullTidy.forBatch(row, track, request.batch)
        val boundary = insights.unfinished?.firstId
        val batch = request.batch
        fun consumed(sample: ContactSample) = boundary == null || (sample.sent.id < boundary &&
            (sample.before?.id ?: 0) < boundary && (sample.after?.id ?: 0) < boundary)
        val done = if (boundary == null) batch else batch.copy(samples = batch.samples.takeWhile(::consumed),
            supplements = batch.supplements.takeWhile(::consumed))
        val doneIds = done.messages().mapTo(hashSetOf()) { it.id }
        val checked = request.messages.map { it.id }.filter { it in doneIds }
        // A source may already have a valid fact and still owe another operation. Save the fact
        // now; only whole sources receive a receipt. A later retry can add a second topic from the same ID.
        val applied = MemoryStorage.applyProfileBatch(row, insights.changes, checked, now, isGroup, fromStart = plan?.fromStart == true)
        if (doneIds.isNotEmpty() || applied.isNotEmpty()) row.put("updated", now).put(track.lastOrganizedField, now)
        var rest = finished(done)
        if (done.samples.isNotEmpty()) plan?.finished(row, track, done.samples.map { it.sent.id }, rest, now)
        if (insights.unfinished != null) {
            val outstanding = if (batch.manualSelection) emptyList() else candidates.messages().map { it.id }.filterNot { it in doneIds }
            val retrySize = ((batch.samples.size + batch.supplements.size) / 2).coerceAtLeast(1)
            rest = rest.copy(queue = rest.queue.pauseForRetry(insights.unfinished.reason, outstanding, retrySize))
        } else if (rest.count == 0 && !row.has(track.planField)) {
            rest = rest.copy(queue = rest.queue.copy(retryBatchSize = 0))
        }
        rest.saveHistory(row, track)
        return rest
    }

    fun incompleteIds(): List<Long> = batch(ConversationQueue.MIN_THRESHOLD).messages()
        .filter { !it.complete && it.image == null }.map { it.id }

    fun retry(fresh: List<ContactSample>): ManualTidy {
        check(canRetry) { "未完成的整理已变化，请重新选择" }
        val sources = fresh.associate { it.sent.id to it.sent }
        val manual = if (count > 0) queue.manualIds else queue.batch(ConversationQueue.ALL_THRESHOLD)
            .messages().map { it.id }.filterNot { it in queue.receipts }.toSet()
        val refreshed = queue.copy(pending = queue.pending.map { it.refreshIncomplete(sources) },
            supplement = queue.supplement.map { it.refreshIncomplete(sources) }, manualIds = manual,
            failures = 0, retryAt = 0, status = "")
        val historySources = if (history.any { !it.sent.complete })
            refreshed.pending.filter { it.sent.complete }.associate { it.sent.id to it.sent } + sources else sources
        return ManualTidy(refreshed, history.map { it.refreshIncomplete(historySources) })
    }

    fun capturedPart(batch: ContactBatch): ContactBatch {
        if (!batch.manualSelection || history.isEmpty()) return batch
        val historyIds = history.mapTo(hashSetOf()) { it.sent.id }
        return batch.copy(samples = batch.samples.filterNot { it.sent.id in historyIds })
    }

    fun finished(batch: ContactBatch, captured: ContactBatch = capturedPart(batch)): ManualTidy {
        val remaining = if (captured.samples.isEmpty() && captured.supplements.isEmpty())
            queue.copy(failures = 0, retryAt = 0, status = "") else queue.finished(captured)
        if (!batch.manualSelection || history.isEmpty()) return copy(queue = remaining)
        val done = batch.samples.mapTo(hashSetOf()) { it.sent.id }
        return ManualTidy(remaining, history.filterNot { it.sent.id in done })
    }

    fun saveHistory(row: JSONObject, track: LearningTrack) {
        if (history.isEmpty()) row.remove(track.historyField)
        else row.put(track.historyField, JSONArray(history.map { it.json() }))
    }

    companion object {
        const val MAX_MESSAGES = 10_000
        const val ALL_HISTORY = -1
        val OPTIONS = listOf(10, 20, 50, 100, 300)
        private val LOCAL_LIMITS = setOf(0, 10, 20, 50, 100)
        fun queueOnly(limit: Int) = limit in LOCAL_LIMITS

        fun read(queue: ConversationQueue, row: JSONObject, track: LearningTrack) = ManualTidy(queue,
            row.optJSONArray(track.historyField)?.objects().orEmpty().map { requireNotNull(ContactSample.read(it, 1, TidyEstimate.BATCH_CHARS)) })

        /** The queue has already frozen up to limit outstanding IDs, excluding any active request. */
        fun select(queue: ConversationQueue, history: List<ContactSample>, limit: Int, inFlight: Set<Long>): ManualTidy {
            require(limit > 0)
            val extra = history.distinctBy { it.sent.id }.filter { it.sent.id !in queue.manualIds && it.sent.id !in inFlight }
            val newest = newestIds(queue.manualIds, extra.map { it.sent.id }, limit)
            val selected = queue.manualIds.intersect(newest)
            val fresh = history.asSequence().filter { it.sent.complete && it.sent.id in selected }.associate { it.sent.id to it.sent }
            return ManualTidy(queue.copy(manualIds = selected, pending = queue.pending.map { it.refreshIncomplete(fresh) },
                supplement = queue.supplement.map { it.refreshIncomplete(fresh) }), extra.filter { it.sent.id in newest })
        }

        fun newestIds(queued: Set<Long>, history: List<Long>, limit: Int): Set<Long> =
            (queued + history).sortedDescending().take(limit).toSet()
    }
}
