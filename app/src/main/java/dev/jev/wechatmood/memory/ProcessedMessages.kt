package dev.jev.wechatmood.memory

import org.json.JSONArray
import org.json.JSONObject

/**
 * IDs are account-wide. Keep positive acknowledgements only: at most 2048 IDs per track,
 * zero gap intervals and one write with the batch, regardless of the distance between IDs.
 * An evicted ID can cost another model review, but cannot hide a late message.
 */
class ProcessedMessages internal constructor(
    val seenRecent: MutableSet<Long> = linkedSetOf(),
    upTo: Long = 0,
) {
    var processedUpTo = upTo
        private set

    operator fun contains(id: Long): Boolean = id in seenRecent

    internal fun record(ids: Collection<Long>) {
        if (ids.isEmpty()) return
        if (processedUpTo == 0L) processedUpTo = seenRecent.maxOrNull() ?: 0
        for (id in ids) {
            if (id <= 0) continue
            processedUpTo = maxOf(processedUpTo, id)
            seenRecent.remove(id)
            seenRecent.add(id)
            if (seenRecent.size > RECENT_LIMIT) seenRecent.remove(seenRecent.first())
        }
    }

    internal fun write(row: JSONObject) {
        if (processedUpTo > 0) row.put("processedUpTo", processedUpTo)
        row.put("seenRecent", JSONArray(seenRecent.toList()))
        row.remove("unprocessedRanges")
    }

    companion object {
        private const val RECENT_LIMIT = 2048

        internal fun profile(contact: JSONObject?, legacyBook: () -> JSONObject?): ProcessedMessages {
            val source = contact?.takeIf { it.has("processedUpTo") || it.has("seenRecent") } ?: legacyBook()
            return source?.let(::read) ?: ProcessedMessages()
        }

        internal fun read(row: JSONObject): ProcessedMessages {
            val recent = row.optJSONArray("seenRecent") ?: row.optJSONArray("seen")
            return ProcessedMessages(recent?.ids().orEmpty().takeLast(RECENT_LIMIT).toCollection(linkedSetOf()),
                row.optLong("processedUpTo"))
        }

        internal fun clear(row: JSONObject) {
            row.remove("processedUpTo")
            row.remove("seenRecent")
            row.remove("unprocessedRanges")
        }
    }
}
