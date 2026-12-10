package dev.jev.wechatmood.memory

import org.json.JSONArray
import org.json.JSONObject

/** Only positive acknowledgements count. The recent cache also remains readable by older installs. */
class ProcessedMessages internal constructor(
    val seenRecent: MutableSet<Long> = linkedSetOf(),
    upTo: Long = 0,
    private val older: MutableSet<Long> = mutableSetOf(),
    val lowerBound: Boolean = false,
) {
    var processedUpTo = upTo
        private set

    operator fun contains(id: Long): Boolean = id in seenRecent || id in older
    val count get() = seenRecent.size + older.size
    internal fun through(id: Long) = (older.asSequence() + seenRecent.asSequence()).filter { it <= id }.toSet()

    internal fun repeatConfirmation(ids: Collection<Long>, confirmed: Long?): Long? {
        val repeated = ids.isNotEmpty() && ids.all { it in this }
        if (confirmed == null && !repeated) return null
        val signature = TidyWindow.membership(ids)?.signature
        check(confirmed == null || (repeated && confirmed == signature)) { "已确认的消息范围已变化，请重新选择" }
        return signature.takeIf { confirmed == null }
    }

    internal fun record(ids: Collection<Long>) {
        if (ids.isEmpty()) return
        if (processedUpTo == 0L) processedUpTo = seenRecent.maxOrNull() ?: 0
        for (id in ids) {
            if (id <= 0) continue
            processedUpTo = maxOf(processedUpTo, id)
            older.remove(id)
            seenRecent.remove(id)
            seenRecent.add(id)
            if (seenRecent.size > RECENT_LIMIT) {
                val first = seenRecent.first()
                seenRecent.remove(first)
                older.add(first)
            }
        }
    }

    internal fun write(row: JSONObject) {
        if (processedUpTo > 0) row.put("processedUpTo", processedUpTo)
        row.put("seenRecent", JSONArray(seenRecent.toList()))
        row.put(ARCHIVE, encodeIds(older))
        if (lowerBound) row.put(LOWER_BOUND, true)
        row.remove("unprocessedRanges")
    }

    companion object {
        private const val RECENT_LIMIT = 2048
        private const val ARCHIVE = "olderProcessedIds"
        private const val LOWER_BOUND = "processedCountLowerBound"

        // Positive deltas start a run. A negative length adds that many consecutive positive IDs.
        internal fun encodeIds(ids: Set<Long>): JSONArray {
            val result = JSONArray()
            var previous = 0L
            var consecutive = 0
            for (id in ids.sorted()) {
                if (previous > 0 && id - previous == 1L) consecutive++
                else {
                    if (consecutive > 0) result.put(-consecutive)
                    result.put(id - previous)
                    consecutive = 0
                }
                previous = id
            }
            if (consecutive > 0) result.put(-consecutive)
            return result
        }

        internal fun decodeIds(data: JSONArray?): MutableSet<Long> {
            val ids = mutableSetOf<Long>()
            var id = 0L
            if (data != null) for (i in 0 until data.length()) {
                val delta = data.getLong(i)
                if (delta < 0) repeat(Math.toIntExact(-delta)) { ids.add(++id) }
                else { id += delta; ids.add(id) }
            }
            return ids
        }

        internal fun profile(contact: JSONObject?, legacyBook: () -> JSONObject?): ProcessedMessages {
            val source = contact?.takeIf { it.has("processedUpTo") || it.has("seenRecent") } ?: legacyBook()
            return read(source ?: JSONObject(), contact?.optJSONObject(LearningTrack.PROFILE.queueField))
        }

        internal fun read(row: JSONObject, queue: JSONObject? = null): ProcessedMessages {
            val recent = row.optJSONArray("seenRecent") ?: row.optJSONArray("seen")
            val ids = recent?.ids().orEmpty().filter { it > 0 }.toCollection(linkedSetOf())
            val older = decodeIds(row.optJSONArray(ARCHIVE))
            if (!row.has(ARCHIVE) && queue != null) older.addAll(ConversationQueue.readReceipts(queue).keys)
            older.removeAll(ids)
            // A 256-ID book may already have been migrated into the later 2048-entry cache.
            val watermark = row.optLong("processedUpTo")
            val lowerBound = row.optBoolean(LOWER_BOUND) || (!row.has(ARCHIVE) &&
                (ids.size >= 256 || (watermark > 0 && watermark !in ids && watermark !in older)))
            return ProcessedMessages(ids, row.optLong("processedUpTo"), older, lowerBound)
        }

        internal fun clear(row: JSONObject) {
            for (field in listOf("processedUpTo", "seenRecent", "unprocessedRanges", ARCHIVE, LOWER_BOUND)) row.remove(field)
        }
    }
}
