package dev.jev.wechatmood.memory

import dev.jev.wechatmood.core.AnalysisCacheKey
import org.json.JSONArray
import org.json.JSONObject

/** History belongs only to this manual request. It never advances a capture cursor or creates a receipt. */
internal data class ManualTidy(val queue: ConversationQueue, val history: List<ContactSample>) {
    val count get() = queue.manualIds.size + history.size
    val canRetry get() = queue.failures > 0 && (count > 0 || queue.flushUntil > 0 || queue.supplement.isNotEmpty())

    fun needsOlderHistory(limit: Int, fetched: List<ContactSample>, inFlight: Set<Long>) =
        fetched.size == limit && fetched.any { it.sent.id in inFlight }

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

    fun estimate(track: LearningTrack): TidyEstimate {
        if (count == 0) return TidyEstimate.of(emptyList(), track)
        val batch = copy(queue = queue.copy(retryBatchSize = 0)).batch(ConversationQueue.ALL_THRESHOLD)
        val sizes = batch.messages().map { TidySize.of(it, track, it.id in batch.authoredOwn) }
        if (queue.retryBatchSize == 0) return TidyEstimate.of(sizes, track)
        val parts = sizes.chunked(queue.retryBatchSize).map { TidyEstimate.of(it, track) }
        return TidyEstimate(parts.flatMap { it.windows }, parts.sumOf { it.tokens })
    }

    /** Facts, receipts, remaining text and the full-history checkpoint share one contact-row commit. */
    fun finishProfile(row: JSONObject, request: ContactModelRequest, insights: BatchInsights, now: Long,
        isGroup: Boolean, candidates: ContactBatch = request.batch, continueUnfinished: Boolean = false): ManualTidy {
        val track = LearningTrack.PROFILE
        val plan = FullTidy.forBatch(row, track, request.batch)
        val tracksProgress = request.batch.manualSelection && (plan != null || !row.has(track.planField))
        val boundary = insights.unfinished?.firstId
        val batch = request.batch
        val completed = insights.completedIds
        fun consumed(sample: ContactSample) = if (completed != null)
            sample.sent.id in completed && (sample.before == null || sample.before.id in completed) &&
                (sample.after == null || sample.after.id in completed)
            else boundary == null || (sample.sent.id < boundary && (sample.before?.id ?: 0) < boundary && (sample.after?.id ?: 0) < boundary)
        val done = if (boundary == null && completed == null) batch else batch.copy(samples = batch.samples.filter(::consumed),
            supplements = batch.supplements.filter(::consumed))
        val doneIds = done.messages().mapTo(hashSetOf()) { it.id }
        val checked = request.messages.map { it.id }.filter { it in doneIds }
        // A source may already have a valid fact and still owe another operation. Save the fact
        // now; only whole sources receive a receipt. A later retry can add a second topic from the same ID.
        val before = MemoryStorage.book(row).facts.toMap()
        val reviews = insights.factReviews.filter { decision -> decision.sources.all { it.id in doneIds } }
        val applied = MemoryStorage.applyProfileBatch(row, insights.changes, checked, now, isGroup,
            fromStart = plan?.fromStart == true, reviews = reviews,
            batchId = AnalysisCacheKey.digest("fact-source-batch", checked.sorted().joinToString(",")))
        val skipped = ProfileEvidenceReview.record(row, insights.skipped.filter { candidate ->
            candidate.sourceIds.isNotEmpty() && doneIds.containsAll(candidate.sourceIds)
        })
        if (tracksProgress) TidyProgress.addSkipped(row, track, skipped)
        if (doneIds.isNotEmpty() || applied.isNotEmpty()) row.put("updated", now).put(track.lastOrganizedField, now)
        var rest = finished(done)
        if (tracksProgress) TidyProgress.addChanges(row, track,
            TidyChanges.between(before, MemoryStorage.book(row).facts))
        if (continueUnfinished && insights.unfinished != null && plan != null)
            return plan.defer(row, track, rest, checked.toSet(), insights.unfinished.reason)
        if (done.samples.isNotEmpty()) plan?.finished(row, track, done.samples.map { it.sent.id }, rest, now)
        if (tracksProgress && plan == null)
            TidyProgress.batchFinished(row, track, checked.size, rest.estimate(track).windows.size)
        if (insights.unfinished != null) {
            val outstanding = if (batch.manualSelection) emptyList() else candidates.messages().map { it.id }.filterNot { it in doneIds }
            val retrySize = ((batch.samples.size + batch.supplements.size) / 2).coerceAtLeast(1)
            rest = rest.copy(queue = rest.queue.pauseForRetry(insights.unfinished.reason, outstanding, retrySize))
            if (tracksProgress) TidyProgress.fail(row, track, insights.unfinished.reason)
        } else if (rest.count == 0 && !row.has(track.planField)) {
            rest = rest.copy(queue = rest.queue.copy(retryBatchSize = 0))
        }
        if (plan != null && TidyProgress.read(row, track)?.phase == TidyPhase.FAILED)
            rest = rest.copy(queue = rest.queue.pauseForRetry(requireNotNull(TidyProgress.read(row, track)).reason, emptyList()))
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

        fun read(queue: ConversationQueue, row: JSONObject, track: LearningTrack) = ManualTidy(queue,
            row.optJSONArray(track.historyField)?.objects().orEmpty().map { requireNotNull(ContactSample.read(it, 1, TidyEstimate.BATCH_CHARS)) })

        fun cancel(row: JSONObject, track: LearningTrack, queue: ConversationQueue, runId: String): ConversationQueue? {
            if (!TidyProgress.cancel(row, track, runId)) return null
            val message = requireNotNull(TidyProgress.read(row, track)).message(track)
            FullTidy.read(row, track)?.recordResult(row, track, message)
            return FullTidy.interrupt(row, track, queue).copy(status = message,
                flushUntil = 0, failures = 0, retryAt = 0, retryBatchSize = 0)
        }

        /** Freeze all eligible queue IDs before choosing N so overlapping database rows receive their queue receipts. */
        fun select(queue: ConversationQueue, history: List<ContactSample>, limit: Int, inFlight: Set<Long>,
            databaseAvailable: Boolean = true): ManualTidy {
            require(limit > 0)
            val rows = history.distinctBy { it.sent.id }.filterNot { it.sent.id in inFlight }
            val ids = rows.map { it.sent.id }
            val newest = (if (databaseAvailable) prioritizedIds(ids, queue.manualIds) else prioritizedIds(queue.manualIds, ids))
                .take(limit).toSet()
            val selected = queue.manualIds.intersect(newest)
            val originals = rows.filter { it.sent.id in selected }.associateBy { it.sent.id }
            val page = if (databaseAvailable) emptyMap() else originals.mapValues { it.value.sent }
            fun refresh(row: ContactSample) = if (databaseAvailable) row.withDatabaseRows(originals) else row.refreshIncomplete(page)
            return ManualTidy(queue.copy(manualIds = selected, pending = queue.pending.map(::refresh),
                supplement = queue.supplement.map(::refresh)),
                rows.filter { it.sent.id in newest && it.sent.id !in selected })
        }

        fun prioritizedIds(primary: Collection<Long>, fallback: Collection<Long>): List<Long> =
            (primary.sortedDescending() + fallback.sortedDescending()).distinct()
    }
}
