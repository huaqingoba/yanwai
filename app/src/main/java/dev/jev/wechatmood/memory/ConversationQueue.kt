package dev.jev.wechatmood.memory

import org.json.JSONArray
import org.json.JSONObject

private fun MemoryMessage.completedBy(source: MemoryMessage?): MemoryMessage =
    if (!complete && source != null && source.complete && id == source.id && time == source.time &&
        speaker == source.speaker && voice == source.voice && image == null && source.image == null)
        copy(text = source.text, complete = true) else this

/** A captured message, or a persisted legacy outgoing bubble with its observed neighbors. */
internal data class ContactSample(val sent: MemoryMessage, val authored: Boolean,
    val before: MemoryMessage?, val after: MemoryMessage?, val kind: String? = null,
    val observedAt: Long = 0) {
    private fun messageJson(message: MemoryMessage) = JSONObject().put("id", message.id)
        .put("time", message.time).put("speaker", message.speaker).put("text", message.text)
        .put("complete", message.complete).put("previousId", message.previousId).apply {
            message.image?.let { put("image", it) }
            message.candidateBeforeEdit?.let { put("candidateBeforeEdit", it) }
            if (message.memberName.isNotBlank()) put("memberName", message.memberName)
        }

    fun json() = messageJson(sent).put("authored", authored).apply {
        kind?.let { put("kind", it).put("observedAt", observedAt) }
        before?.let { put("before", messageJson(it)) }
        after?.let { put("after", messageJson(it)) }
    }

    fun merge(newer: ContactSample): ContactSample {
        val message = sent.completedBy(newer.sent)
        if (kind != newer.kind || sent.id != newer.sent.id || sent.time != newer.sent.time ||
            sent.speaker != newer.sent.speaker || message.text != newer.sent.text || sent.image != newer.sent.image ||
            sent.voice != newer.sent.voice) return this
        if (kind != null) return copy(sent = message.copy(complete = message.complete && newer.sent.complete,
            candidateBeforeEdit = sent.candidateBeforeEdit ?: newer.sent.candidateBeforeEdit),
            authored = authored && newer.authored)
        return copy(sent = message.copy(complete = message.complete && newer.sent.complete),
            authored = authored && newer.authored, before = before ?: newer.before, after = after ?: newer.after)
    }

    fun refreshIncomplete(sources: Map<Long, MemoryMessage>) = copy(sent = sent.completedBy(sources[sent.id]),
        before = before?.completedBy(sources[before.id]), after = after?.completedBy(sources[after.id]))

    /** Keep capture-only authorship and adjacency evidence when using the verified database original. */
    fun withDatabaseRows(rows: Map<Long, ContactSample>): ContactSample {
        if (sent.id !in rows && before?.id !in rows && after?.id !in rows) return this
        fun original(local: MemoryMessage): MemoryMessage {
            val db = rows[local.id]?.sent ?: return local
            if (db.time != local.time || db.speaker != local.speaker) return db
            return db.copy(previousId = local.previousId, candidateBeforeEdit = db.candidateBeforeEdit ?:
                local.candidateBeforeEdit?.takeIf { db.text == local.text })
        }
        return copy(sent = original(sent), before = before?.let(::original), after = after?.let(::original),
            authored = authored && rows[sent.id]?.authored != false)
    }

    fun withoutNeighbors(ids: Set<Long>): ContactSample {
        if (before?.id !in ids && after?.id !in ids) return this
        return copy(before = before?.takeUnless { it.id in ids }, after = after?.takeUnless { it.id in ids })
    }

    companion object {
        private val imageToken = Regex("[0-9a-f]{64}")

        fun read(row: JSONObject, since: Long, textLimit: Int = 2000): ContactSample? {
            if (row.has("kind")) {
                val kind = row.optString("kind")
                if (kind !in setOf("text", "image", "voice")) return null
                val id = row.optLong("id")
                val time = row.optLong("time")
                val observedAt = row.optLong("observedAt")
                val speaker = row.optString("speaker").trim()
                val namedMember = speaker.startsWith("群成员 · ") && speaker.removePrefix("群成员 · ").isNotBlank()
                if (id <= 0 || time <= 0 || observedAt <= 0 || observedAt < since ||
                    (speaker !in setOf("我", "对方", "群成员") && !namedMember)) return null
                val image = if (kind == "image") row.optString("image").takeIf(imageToken::matches) ?: return null else null
                val raw = row.optString("text")
                val text = raw.trim().take(textLimit).ifEmpty { if (image != null) "图片" else return null }
                val previousId = row.optLong("previousId").takeIf { it > 0 && it < id } ?: 0
                val message = MemoryMessage(id, time, speaker, text, previousId,
                    complete = row.optBoolean("complete", true) && raw.length <= textLimit, image = image,
                    voice = kind == "voice", candidateBeforeEdit = (row.opt("candidateBeforeEdit") as? String)?.takeIf {
                        kind == "text" && speaker == "我" && row.optBoolean("authored") && it.isNotBlank() && it.length <= 2000
                    }, memberName = row.optString("memberName").trim().take(64))
                return ContactSample(message, kind != "voice" && speaker == "我" && row.optBoolean("authored", false),
                    null, null, kind, observedAt)
            }
            fun message(obj: JSONObject, speaker: String): MemoryMessage? {
                val id = obj.optLong("id")
                val time = obj.optLong("time")
                val raw = obj.optString("text")
                val text = raw.trim().take(textLimit)
                if (id <= 0 || time < since || time <= 0 || text.isEmpty() || speaker !in setOf("我", "对方")) return null
                return MemoryMessage(id, time, speaker, text, complete = obj.optBoolean("complete", true) && raw.length <= textLimit)
            }
            val sent = message(row, "我") ?: return null
            val before = row.optJSONObject("before")?.let { message(it, it.optString("speaker")) }
                ?.takeIf { it.id < sent.id && it.time <= sent.time }
            val after = row.optJSONObject("after")?.let { message(it, it.optString("speaker")) }
                ?.takeIf { it.id > sent.id && it.time >= sent.time }
            return ContactSample(sent, row.optBoolean("authored", false), before, after)
        }
    }
}

private fun MemoryMessage.asLegacyNeighbor() = ContactSample(this, false, null, null, "text", time)

internal data class ContactBatch(val samples: List<ContactSample>, val supplements: List<ContactSample>,
    val manualSelection: Boolean = false, val compact: Boolean = false) {
    private val evidence = supplements + samples
    val authoredOwn = evidence.filter { it.authored }.map { it.sent.id }.toSet()

    /** Prefer outstanding boundary evidence first. Always make progress on at least one row. */
    fun fitting(fits: (ContactBatch) -> Boolean): ContactBatch {
        var selected = copy(samples = emptyList(), supplements = emptyList())
        for ((index, row) in evidence.withIndex()) {
            val next = if (index < supplements.size) selected.copy(supplements = selected.supplements + row)
                else selected.copy(samples = selected.samples + row)
            if (!fits(next)) return if (index == 0) next else selected
            selected = next
        }
        return selected
    }

    fun messages(): List<MemoryMessage> {
        val records = linkedMapOf<Long, MemoryMessage>()
        fun add(msg: MemoryMessage, previous: Long = msg.previousId) {
            val existing = records[msg.id]
            if (existing == null || (existing.previousId == 0L && previous != 0L))
                records[msg.id] = msg.copy(previousId = previous)
        }
        for (row in evidence) {
            row.before?.let { add(it) }
            add(row.sent, row.before?.id ?: row.sent.previousId)
            row.after?.let { add(it, row.sent.id) }
        }
        val ordered = records.values.sortedWith(compareBy({ it.time }, { it.id }))
        if (!manualSelection) return ordered
        return ordered.map { if (it.previousId == 0L || it.previousId in records) it else it.copy(previousId = 0) }
    }
}

internal data class PendingDetail(val message: MemoryMessage, val supplementalReply: Boolean)

/** The document cursor and queue are committed together, also when replay enriches a pending row. */
internal data class ConversationQueue(val cursor: Long = 0, val pending: List<ContactSample> = emptyList(),
    val supplement: List<ContactSample> = emptyList(),
    val flushUntil: Long = 0, val failures: Int = 0, val retryAt: Long = 0, val status: String = "",
    // Zero means complete. A timestamp allows one subsequently observed, adjacent peer response.
    val receipts: Map<Long, Long> = emptyMap(),
    val manualIds: Set<Long> = emptySet(), val retryBatchSize: Int = 0) {

    fun append(until: Long, rows: List<ContactSample>): ConversationQueue {
        require(until >= 0)
        val queued = pending.associateByTo(linkedMapOf()) { it.sent.id }
        val updated = receipts.toMutableMap()
        val late = supplement.toMutableList()
        val known = ContactBatch(pending, supplement).messages().mapTo(mutableSetOf()) { it.id }
        known.addAll(receipts.keys)
        fun remember(row: ContactSample) {
            known.add(row.sent.id)
            row.before?.let { known.add(it.id) }
            row.after?.let { known.add(it.id) }
        }
        for (row in rows.sortedBy { it.sent.id }) {
            val id = row.sent.id
            if (id > until) continue
            val old = queued[id]
            when {
                old != null -> {
                    val merged = old.merge(row.withoutNeighbors(updated.keys))
                    queued[id] = merged
                    remember(merged)
                }
                row.kind == null && updated[id] == row.sent.time && row.after?.speaker == "对方" -> {
                    if (row.after.id !in known) {
                        late.add(row.copy(before = null))
                        remember(row)
                    }
                    updated[id] = 0
                }
                id !in updated && (row.kind == null || id !in known) -> {
                    queued[id] = row
                    remember(row)
                }
            }
        }
        return copy(cursor = maxOf(cursor, until), pending = queued.values.sortedBy { it.sent.id },
            supplement = late, receipts = updated)
    }

    fun flush() = copy(flushUntil = cursor, failures = 0, retryAt = 0)

    /** Freeze the newest outstanding message IDs at menu selection time. Zero selects all. */
    fun flush(limit: Int, inFlight: Set<Long> = emptySet()): ConversationQueue {
        require(limit >= 0)
        val available = ContactBatch(pending, supplement).messages().map { it.id }
            .filter { it !in receipts && it !in inFlight }.sortedDescending()
        val selected = if (limit == 0) available else available.take(limit)
        return copy(manualIds = selected.toSet(), flushUntil = if (inFlight.isEmpty()) 0 else flushUntil,
            failures = 0, retryAt = 0, retryBatchSize = 0)
    }

    val paused: Boolean get() = failures >= MAX_AUTO_FAILURES

    fun hasWork(threshold: Int = MIN_THRESHOLD): Boolean {
        if (manualIds.isNotEmpty()) return true
        if (threshold == ALL_THRESHOLD) return pending.isNotEmpty() || supplement.isNotEmpty()
        return pending.size >= threshold || (flushUntil > 0 &&
            (pending.firstOrNull()?.sent?.id?.let { it <= flushUntil } == true || supplement.isNotEmpty()))
    }

    private fun batchSize(threshold: Int) = if (threshold == ALL_THRESHOLD) pending.size else threshold

    fun hasAutoWork(threshold: Int = MIN_THRESHOLD, hasManualHistory: Boolean = false, allowAutomatic: Boolean = true) =
        !paused && (hasManualHistory || if (allowAutomatic) hasWork(threshold) else manualIds.isNotEmpty())

    fun ready(now: Long, threshold: Int = MIN_THRESHOLD, allowAutomatic: Boolean = true, hasManualHistory: Boolean = false) =
        now >= retryAt && hasAutoWork(threshold, hasManualHistory, allowAutomatic)

    fun started(threshold: Int = MIN_THRESHOLD, hasManualHistory: Boolean = false) =
        copy(flushUntil = if (flushUntil > 0 || manualIds.isNotEmpty() || hasManualHistory)
            flushUntil else pending.getOrNull(batchSize(threshold) - 1)?.sent?.id ?: 0,
            status = "正在整理")

    fun batch(threshold: Int = MIN_THRESHOLD): ContactBatch {
        if (manualIds.isEmpty()) return ContactBatch(
            pending.take(batchSize(threshold)).takeWhile { flushUntil == 0L || it.sent.id <= flushUntil }, supplement)
        // A legacy row can contain three messages. Count and submit each selected ID exactly once.
        val originals = pending.associateBy { it.sent.id }
        val selected = ContactBatch(pending, supplement).messages().filter { it.id in manualIds }.map { message ->
            val original = originals[message.id]
            if (original == null) message.asLegacyNeighbor() else
                original.copy(sent = original.sent.copy(previousId = original.before?.id ?: message.previousId),
                    before = null, after = null)
        }
        return ContactBatch(selected, emptyList(), manualSelection = true)
    }

    fun pendingDetails(): List<PendingDetail> {
        val replies = supplement.mapNotNull { it.after?.id }.toSet()
        return ContactBatch(pending, supplement).messages().map { PendingDetail(it, it.id in replies) }
    }

    fun finished(batch: ContactBatch): ConversationQueue {
        val ids = batch.samples.map { it.sent.id }.toSet()
        val current = pending.associateBy { it.sent.id }
        val late = supplement.filterNot { it in batch.supplements || (batch.manualSelection && it.after?.id in ids) }.toMutableList()
        val updated = receipts.toMutableMap()
        // Neighbors in an old row were also submitted. Remember their IDs so a later flat
        // capture cannot count or submit the same message again after the upgrade.
        batch.messages().forEach { updated[it.id] = 0 }
        val remaining = pending.filterNot { it.sent.id in ids }.toMutableList()
        if (batch.manualSelection) remaining.replaceAll { it.withoutNeighbors(ids) }
        val retainedIds = ContactBatch(remaining, late).messages().mapTo(mutableSetOf()) { it.id }
        retainedIds.addAll(updated.keys)
        for (sample in batch.samples) {
            val latest = current[sample.sent.id] ?: continue
            // A selection can split a legacy row. Keep its unselected neighbors available.
            val before = latest.before
            if (before != null && (batch.manualSelection || before.id in manualIds) && retainedIds.add(before.id)) {
                remaining.add(before.asLegacyNeighbor())
            }
            if (sample.kind == null && sample.after == null && latest.after != null &&
                (batch.manualSelection || latest.after.id in manualIds || latest.after.speaker == "对方") &&
                latest.after.id !in retainedIds) {
                late.add(latest.copy(before = null))
                retainedIds.add(latest.after.id)
            }
            updated[sample.sent.id] = if (latest.kind == null && latest.after == null) sample.sent.time else 0
        }
        if (manualIds.isNotEmpty()) remaining.sortBy { it.sent.id }
        val until = if (remaining.firstOrNull()?.sent?.id?.let { it <= flushUntil } == true ||
            (late.isNotEmpty() && batch.samples.isEmpty() && flushUntil > 0)) flushUntil else 0
        val outstanding = manualIds.filterTo(mutableSetOf()) { it in retainedIds && it !in updated }
        return copy(pending = remaining, supplement = late, receipts = updated,
            manualIds = outstanding, flushUntil = until, failures = 0, retryAt = 0, status = "")
    }

    fun failed(now: Long, reason: String): ConversationQueue {
        val attempts = (failures + 1).coerceAtMost(MAX_AUTO_FAILURES)
        if (attempts >= MAX_AUTO_FAILURES) {
            val pausedReason = if (reason.contains("已暂停自动重试")) reason
            else "${reason.ifBlank { "整理失败" }}（已暂停自动重试，请点立即整理）"
            return copy(failures = attempts, retryAt = Long.MAX_VALUE, status = pausedReason)
        }
        val delay = (60_000L shl (attempts - 1)).coerceAtMost(3_600_000L)
        return copy(failures = attempts, retryAt = now + delay, status = reason)
    }

    fun pauseForRetry(reason: String, outstanding: List<Long>, batchSize: Int = retryBatchSize) =
        copy(manualIds = manualIds + outstanding.filterNot { it in receipts }, failures = MAX_AUTO_FAILURES,
            retryAt = Long.MAX_VALUE, retryBatchSize = batchSize, status = reason)

    fun json(): JSONObject = JSONObject().put("cursor", cursor)
        .put("pending", JSONArray(pending.map { it.json() })).put("supplement", JSONArray(supplement.map { it.json() }))
        .put("flushUntil", flushUntil)
        .apply { if (manualIds.isNotEmpty()) put("manualIds", JSONArray(manualIds.toList())) }
        .apply { if (retryBatchSize > 0) put("retryBatchSize", retryBatchSize) }
        .put("failures", failures).put("retryAt", retryAt).put("status", status)
        .put("receipts", encodeReceipts())

    // Keep each finalized ID just once. Negative ID deltas are followed by the timestamp delta
    // for a still-unmatched boundary. Typical consecutive closed IDs occupy two JSON characters.
    private fun encodeReceipts(): JSONArray {
        val result = JSONArray()
        var lastId = 0L
        var lastTime = 0L
        for ((id, time) in receipts.toSortedMap()) {
            val delta = id - lastId
            result.put(if (time == 0L) delta else -delta)
            if (time != 0L) {
                result.put(time - lastTime)
                lastTime = time
            }
            lastId = id
        }
        return result
    }

    companion object {
        /** 默认阈值：没写过任何阈值时按 20 条判定，也是历史测试的基线。 */
        const val MIN_THRESHOLD = 20
        /** 面板可选的最低阈值：10 条也算一次有效整理，不再被 MIN_THRESHOLD 抬回 20。 */
        const val LOWEST_THRESHOLD = 10
        const val MAX_THRESHOLD = 200
        const val ALL_THRESHOLD = 0
        /** 面板「条数」菜单的选项（口吻 / 档案两条轨道共用）。 */
        val THRESHOLD_OPTIONS = listOf(10, MIN_THRESHOLD, 30, 50, ALL_THRESHOLD)
        fun thresholdOption(value: Int) = if (value == ALL_THRESHOLD) "全部" else "$value 条"
        fun thresholdLabel(value: Int) = if (value == ALL_THRESHOLD) "自动整理条数:全部" else "每 $value 条自动整理"
        const val MAX_AUTO_FAILURES = 4
        internal fun readReceipts(row: JSONObject): Map<Long, Long> {
            val result = mutableMapOf<Long, Long>()
            val data = row.optJSONArray("receipts")
            if (data == null) {
                row.optJSONArray("processed")?.ids()?.forEach { result[it] = 0 }
                val boundary = row.optLong("boundary")
                if (boundary > 0) result[boundary] = row.getLong("boundaryTime")
                return result
            }
            var id = 0L
            var time = 0L
            var index = 0
            while (index < data.length()) {
                val delta = data.getLong(index++)
                id += kotlin.math.abs(delta)
                if (delta < 0) time += data.getLong(index++)
                result[id] = if (delta < 0) time else 0
            }
            return result
        }
        fun read(row: JSONObject?): ConversationQueue {
            if (row == null) return ConversationQueue()
            fun samples(name: String) = row.optJSONArray(name)?.objects().orEmpty().map { requireNotNull(ContactSample.read(it, 1, TidyEstimate.BATCH_CHARS)) }
            return ConversationQueue(row.optLong("cursor"), samples("pending"), samples("supplement"),
                row.optLong("flushUntil"),
                row.optInt("failures"), row.optLong("retryAt"), row.optString("status"),
                readReceipts(row), row.optJSONArray("manualIds")?.ids()?.toSet().orEmpty(), row.optInt("retryBatchSize"))
        }
    }
}
