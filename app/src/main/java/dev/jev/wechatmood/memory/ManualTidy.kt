package dev.jev.wechatmood.memory

import org.json.JSONArray
import org.json.JSONObject

/** History belongs only to this manual request. It never advances a capture cursor or creates a receipt. */
internal data class ManualTidy(val queue: ConversationQueue, val history: List<ContactSample>) {
    val count get() = queue.manualIds.size + history.size

    fun needsOlderHistory(limit: Int, fetched: List<ContactSample>, inFlight: Set<Long>) =
        count < limit && fetched.size == limit && fetched.any { it.sent.id in inFlight }

    fun batch(threshold: Int, track: LearningTrack? = null): ContactBatch {
        if (history.isEmpty() && queue.manualIds.isEmpty()) return queue.batch(threshold)
        val queued = if (queue.manualIds.isEmpty()) emptyList() else queue.batch(threshold).samples
        // Split by ID so a successful prefix is a safe resume point even if timestamps are out of order.
        // ContactBatch.messages() still presents each request to the model in conversation order.
        val samples = (queued + history).sortedBy { it.sent.id }
        val selected = if (track == null || samples.isEmpty()) samples else {
            val first = TidyEstimate.of(samples.map { TidySize.of(it.sent, track) }, track).windows.first()
            samples.take(first.count)
        }
        return ContactBatch(selected, emptyList(), manualSelection = true)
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
        const val MAX_MESSAGES = 500
        const val ALL_HISTORY_LIMIT = 5000
        val OPTIONS = listOf(10, 20, 50, 100, 300)

        fun read(queue: ConversationQueue, row: JSONObject, track: LearningTrack) = ManualTidy(queue,
            row.optJSONArray(track.historyField)?.objects().orEmpty().map { requireNotNull(ContactSample.read(it, 1)) })

        /** The queue has already frozen up to limit outstanding IDs, excluding any active request. */
        fun select(queue: ConversationQueue, history: List<ContactSample>, limit: Int, inFlight: Set<Long>): ManualTidy {
            require(limit in 1..ALL_HISTORY_LIMIT)
            val extra = history.distinctBy { it.sent.id }.filter { it.sent.id !in queue.manualIds && it.sent.id !in inFlight }
            val newest = newestIds(queue.manualIds, extra.map { it.sent.id }, limit)
            return ManualTidy(queue.copy(manualIds = queue.manualIds.intersect(newest)), extra.filter { it.sent.id in newest })
        }

        fun newestIds(queued: Set<Long>, history: List<Long>, limit: Int): Set<Long> =
            (queued + history).sortedDescending().take(limit).toSet()
    }
}
