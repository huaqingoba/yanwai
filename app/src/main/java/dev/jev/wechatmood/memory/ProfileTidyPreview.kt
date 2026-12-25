package dev.jev.wechatmood.memory

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal data class TidyDiffEntry(val key: String, val before: MemoryFact?, val after: MemoryFact?,
    val pending: Boolean = false, val splitTargets: List<String> = emptyList()) {
    val topic get() = requireNotNull(after ?: before).topic
    fun json() = JSONObject().put("key", key).put("before", before?.json() ?: JSONObject.NULL)
        .put("after", after?.json() ?: JSONObject.NULL).put("pending", pending)
        .put("splitTargets", JSONArray(splitTargets))
    companion object {
        fun read(row: JSONObject) = TidyDiffEntry(row.getString("key"), row.optJSONObject("before")?.let(MemoryFact::read),
            row.optJSONObject("after")?.let(MemoryFact::read), row.optBoolean("pending"),
            row.optJSONArray("splitTargets")?.let { values -> (0 until values.length()).map { values.getString(it) } }.orEmpty())
    }
}

internal data class TidyResultPreview(val id: String, val entries: List<TidyDiffEntry>, val notice: String = "") {
    val added get() = entries.count { !it.pending && it.before == null }
    val updated get() = entries.count { !it.pending && it.before != null && it.after != null }
    val deleted get() = entries.count { !it.pending && it.after == null }
    val summary get() = "新增 $added 条 / 更新 $updated 条 / 删除 $deleted 条"
    fun json() = JSONObject().put("id", id).put("entries", JSONArray(entries.map { it.json() })).put("notice", notice)
    companion object {
        fun read(row: JSONObject) = TidyResultPreview(row.getString("id"), row.getJSONArray("entries").objects().map(TidyDiffEntry::read),
            row.optString("notice"))
    }
}

/**
 * A durable, isolated workspace for an entire profile run. Only confirmation publishes its facts,
 * receipts and checkpoints. Captures and the independent style track can keep writing meanwhile.
 */
internal object ProfileTidyPreview {
    const val FIELD = "profileTidyPreview"
    private const val WORK_ID = "profileTidyPreviewWorkId"
    private const val LAST_CONFIRMED = "profileTidyPreviewLastConfirmed"
    private val track = LearningTrack.PROFILE
    private val guardFields = listOf("book", "processedUpTo", "seenRecent", "olderProcessedIds", "processedCountLowerBound")
    private val fields = guardFields + listOf("updated", "unprocessedRanges", track.queueField, track.historyField,
        track.bufferField, track.planField, track.resultField, track.progressField, track.checkpointField,
        track.lastOrganizedField, track.noticeField, track.skippedField, ProfileEvidenceReview.FIELD)

    /**
     * SQLite reconstructs profile facts with derived account-scoped wxid metadata. That metadata is
     * useful for projections, but it is not a user edit and must not invalidate a preview captured
     * before the reconstruction. Compare the remaining JSON semantically so key ordering is irrelevant.
     */
    private fun canonicalJson(value: Any?): String = when (value) {
        null, JSONObject.NULL -> "null"
        is JSONObject -> value.keys().asSequence().sorted().joinToString(prefix = "{", postfix = "}") { key ->
            "${JSONObject.quote(key)}:${canonicalJson(value.opt(key))}"
        }
        is JSONArray -> (0 until value.length()).joinToString(prefix = "[", postfix = "]") { index ->
            canonicalJson(value.opt(index))
        }
        is String -> JSONObject.quote(value)
        else -> value.toString()
    }

    private fun canonicalBook(value: Any?): Any? {
        if (value == null || value == JSONObject.NULL) return JSONObject.NULL
        val book = when (value) {
            is String -> value.takeIf(String::isNotEmpty)?.let(::JSONObject)
            is JSONObject -> JSONObject(value.toString())
            else -> null
        } ?: return value
        book.optJSONArray("facts")?.let { facts ->
            for (index in 0 until facts.length()) facts.optJSONObject(index)?.remove("wxid")
        }
        return canonicalJson(book)
    }

    private fun snapshot(row: JSONObject, names: List<String>) = JSONObject().apply {
        for (name in names) {
            val value = row.opt(name) ?: JSONObject.NULL
            // Storage may reconstruct the book JSON from fact rows. Compare its normalized content
            // so a legacy book's insignificant whitespace or derived wxid cannot invalidate a preview.
            put(name, if (name == "book") canonicalBook(value) else value)
        }
    }

    private fun canonicalFact(fact: MemoryFact) = canonicalJson(fact.json().apply { remove("wxid") })

    /** Return true when the live row only contains edits already mirrored into the draft workspace. */
    private fun reviewMismatch(row: JSONObject, draft: JSONObject): String? {
        val current = MemoryStorage.book(row)
        val staged = MemoryStorage.book(draft.getJSONObject("working"))
        for ((key, fact) in current.facts) {
            val stagedFact = staged.facts[key] ?: return "fact:$key missing from working"
            if (canonicalFact(fact) != canonicalFact(stagedFact)) {
                val liveJson = fact.json().apply { remove("wxid") }
                val stagedJson = stagedFact.json().apply { remove("wxid") }
                val changed = (liveJson.keys().asSequence().toSet() + stagedJson.keys().asSequence().toSet())
                    .filter { liveJson.opt(it)?.toString() != stagedJson.opt(it)?.toString() }
                return "fact:$key differs from working fields=${changed.joinToString()}"
            }
        }
        for ((key, change) in current.pending) {
            val stagedChange = staged.pending[key] ?: return "pending:$key missing from working"
            if (stagedChange.remove != change.remove || canonicalFact(stagedChange.fact) != canonicalFact(change.fact))
                return "pending:$key differs from working"
        }
        for ((key, time) in current.retired) if (staged.retired[key] != time) return "retired:$key differs from working"
        return null
    }

    private fun reviewCompatible(row: JSONObject, draft: JSONObject) = reviewMismatch(row, draft) == null

    internal fun reviewMismatch(row: JSONObject): String? = row.optJSONObject(FIELD)?.let { reviewMismatch(row, it) }

    private fun mergeProcessed(row: JSONObject, state: JSONObject) {
        val live = MemoryStorage.processed(row, track)
        val staged = MemoryStorage.processed(state, track)
        val merged = ProcessedMessages(upTo = maxOf(live.processedUpTo, staged.processedUpTo),
            lowerBound = live.lowerBound || staged.lowerBound)
        merged.record((live.through(Long.MAX_VALUE) + staged.through(Long.MAX_VALUE)).distinct().sorted())
        merged.write(state)
    }

    private fun mergeQueue(current: ConversationQueue, staged: ConversationQueue,
        processed: ProcessedMessages): ConversationQueue {
        val merged = staged.append(current.cursor,
            current.pending.filter { it.sent.id !in staged.receipts && it.sent.id !in processed })
        val receipts = (merged.receipts + current.receipts).toMutableMap()
        val pending = merged.pending.filter { it.sent.id !in receipts && it.sent.id !in processed }
        val supplements = (merged.supplement + current.supplement).filter { sample ->
            sample.after?.id?.let { it !in processed && it !in receipts }
                ?: (sample.sent.id !in processed && sample.sent.id !in receipts)
        }.distinct()
        val manual = (merged.manualIds + current.manualIds).filterNot { it in receipts || it in processed }.toSet()
        return merged.copy(cursor = maxOf(merged.cursor, current.cursor), pending = pending,
            supplement = supplements, receipts = receipts, manualIds = manual,
            flushUntil = maxOf(merged.flushUntil, current.flushUntil))
    }

    fun exists(row: JSONObject) = row.has(FIELD)
    fun ready(row: JSONObject) = row.optJSONObject(FIELD)?.optBoolean("ready") == true
    fun isWorking(row: JSONObject) = row.has(WORK_ID)

    fun allowAutomatic(row: JSONObject) { row.optJSONObject(FIELD)?.put("automatic", true) }

    fun begin(row: JSONObject, enabled: Boolean, allowAutomatic: Boolean = true) {
        if (!enabled) return
        check(!exists(row))
        row.put(FIELD, JSONObject().put("id", UUID.randomUUID().toString()).put("ready", false)
            .put("automatic", allowAutomatic).put("base", snapshot(row, guardFields))
            .put("working", snapshot(row, fields)))
    }

    fun working(row: JSONObject): JSONObject {
        val draft = row.optJSONObject(FIELD) ?: return row
        val result = JSONObject(row.toString()).apply { remove(FIELD); put(WORK_ID, draft.getString("id")) }
        val state = draft.getJSONObject("working")
        for (name in fields) {
            val value = state.opt(name)
            if (value == null || value == JSONObject.NULL) result.remove(name) else result.put(name, value)
        }
        // Reconcile observations arriving while the model was working, without restoring draft receipts.
        val current = ConversationQueue.read(row.optJSONObject(track.queueField))
        val queued = ConversationQueue.read(result.optJSONObject(track.queueField))
        val processed = MemoryStorage.processed(result, track)
        val mergedQueue = mergeQueue(current, queued, processed)
        result.put(track.queueField, mergedQueue.json())
        mergeProcessed(row, result)
        result.put("updated", maxOf(row.optLong("updated"), result.optLong("updated")))
        return result
    }

    fun saveWorking(row: JSONObject, working: JSONObject) {
        val draft = row.getJSONObject(FIELD)
        check(draft.getString("id") == working.getString(WORK_ID)) { "整理预览已变化" }
        draft.put("working", snapshot(working, fields))
    }

    /** Review mirrors its own writes into a ready preview, but cannot make an already stale one current. */
    fun rebaseReview(row: JSONObject, original: JSONObject) {
        if (!ready(original)) return
        val draft = row.getJSONObject(FIELD)
        val base = snapshot(draft.getJSONObject("base"), guardFields).toString()
        val before = snapshot(original, guardFields).toString()
        if (base == before || reviewCompatible(row, draft)) draft.put("base", snapshot(row, guardFields))
    }

    fun finish(row: JSONObject, interrupted: Boolean = false) {
        if (!exists(row)) return
        if (interrupted) {
            val state = working(row)
            val reason = "整理已中断，已生成的结果可先确认，未完成部分需手动重试"
            val queue = ConversationQueue.read(state.optJSONObject(track.queueField))
            state.put(track.queueField, queue.pauseForRetry(reason, emptyList()).json())
            TidyProgress.fail(state, track, reason)
            saveWorking(row, state)
        }
        val draft = row.getJSONObject(FIELD)
        // Reviews made while the model was still working are intentionally not rebased at the
        // time of the edit. Once the run is complete, advance only when every live fact is already
        // present in the mirrored workspace; an unrelated manual correction stays stale.
        if (reviewCompatible(row, draft)) draft.put("base", snapshot(row, guardFields))
        draft.put("ready", true)
    }

    fun result(row: JSONObject): TidyResultPreview? {
        if (!ready(row)) return null
        val before = MemoryStorage.book(row).facts
        val state = working(row)
        val book = MemoryStorage.book(state)
        val entries = (before.keys + book.facts.keys).distinct().mapNotNull { key ->
            val old = before[key]; val new = book.facts[key]
            if (old == new) null else TidyDiffEntry(key, old, new)
        } + book.pending.mapNotNull { (key, change) ->
            book.facts[key]?.let { TidyDiffEntry(key, it, change.fact.takeUnless { change.remove }, pending = true) }
        } + book.splits.mapNotNull { (sourceKey, targets) ->
            val source = book.facts[sourceKey] ?: return@mapNotNull null
            val pieces = targets.mapNotNull(book.facts::get)
            if (pieces.size != targets.size || pieces.size < 2 || pieces.any { it.splitCount != targets.size || it.splitFrom != source.identity })
                return@mapNotNull null
            val original = before[sourceKey] ?: source
            TidyDiffEntry(sourceKey, original, source.copy(relation = FactRelation.ENDED),
                splitTargets = pieces.map { "${it.topic}：${it.text}" })
        }
        val progress = TidyProgress.read(state, track)
        val failure = if (progress?.phase == TidyPhase.FAILED) progress.message(track).replace("已完成批次已保留", "已完成部分等待确认") else
            ConversationQueue.read(state.optJSONObject(track.queueField)).takeIf { it.paused }?.status.orEmpty()
        val notice = listOf(failure, FullTidy.notice(state, track)).filter { it.isNotBlank() }.distinct().joinToString("\n")
        return TidyResultPreview(row.getJSONObject(FIELD).getString("id"), entries, notice)
    }

    /** Reject stale editors rather than overwriting a correction made while the preview was open. */
    fun confirm(row: JSONObject, id: String, acceptedPending: Set<String>): Boolean {
        if (row.optString(LAST_CONFIRMED) == id) return false
        val draft = requireDraft(row, id)
        val base = snapshot(draft.getJSONObject("base"), guardFields).toString()
        val current = snapshot(row, guardFields).toString()
        if (base != current && reviewCompatible(row, draft)) {
            // This also repairs previews written by older builds, where ready reviews were copied
            // into working but the base could not advance after SQLite added derived wxid fields.
            draft.put("base", snapshot(row, guardFields))
        }
        check(snapshot(draft.getJSONObject("base"), guardFields).toString() == current) {
            "档案已变化，请放弃本次结果后重新整理"
        }
        val result = working(row)
        // Candidates can be captured after the draft is ready. Keep them for the next run even
        // though the user is publishing this draft's older queue and evidence snapshot now.
        val review = (ProfileEvidenceReview.read(result) + ProfileEvidenceReview.read(row))
            .distinctBy { it.key }
        if (review.isEmpty()) result.remove(ProfileEvidenceReview.FIELD)
        else result.put(ProfileEvidenceReview.FIELD, JSONArray(review.map { it.json() }))
        val book = MemoryStorage.book(result)
        check(book.pending.keys.containsAll(acceptedPending)) { "待确认条目已变化，请重新查看" }
        val before = book.facts.toMap()
        book.confirmSplits(System.currentTimeMillis())
        for (key in acceptedPending) {
            val change = book.pending.remove(key) ?: continue
            if (book.facts[key]?.manual == true) continue
            if (change.remove) book.forget(key) else book.acceptPending(change, System.currentTimeMillis())
        }
        // Unchecked contradictions retain the established conclusion and are not silently applied later.
        book.pending.clear()
        MemoryStorage.storeBook(result, book)
        TidyProgress.read(result, track)?.let { progress ->
            val extra = TidyChanges.between(before, book.facts)
            progress.copy(added = progress.added + extra.added, updated = progress.updated + extra.updated,
                deleted = progress.deleted + extra.deleted).save(result, track)
        }
        val state = snapshot(result, fields)
        for (name in fields) {
            val value = state.get(name)
            if (value == JSONObject.NULL) row.remove(name) else row.put(name, value)
        }
        row.remove(FIELD)
        row.put(LAST_CONFIRMED, id)
        return draft.optBoolean("automatic")
    }

    fun discard(row: JSONObject, id: String) {
        requireDraft(row, id)
        row.remove(FIELD)
        val reason = "已放弃本次整理结果，原文仍可重跑"
        val queue = ConversationQueue.read(row.optJSONObject(track.queueField))
        row.put(track.queueField, queue.pauseForRetry(reason, emptyList()).json())
        TidyProgress.read(row, track)?.copy(phase = TidyPhase.CANCELLED, reason = reason)?.save(row, track)
    }

    fun cancel(row: JSONObject, runId: String?): Boolean {
        if (!exists(row) || ready(row)) return false
        val progress = TidyProgress.read(working(row), track) ?: return false
        if (!progress.busy || progress.runId != runId) return false
        finish(row)
        discard(row, requireNotNull(result(row)).id)
        return true
    }

    private fun requireDraft(row: JSONObject, id: String): JSONObject {
        val draft = row.optJSONObject(FIELD)
        check(draft != null && draft.getString("id") == id && draft.optBoolean("ready")) { "这份整理预览已结束，请刷新" }
        return draft
    }
}
