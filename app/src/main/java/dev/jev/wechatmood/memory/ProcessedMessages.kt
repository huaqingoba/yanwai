package dev.jev.wechatmood.memory

import org.json.JSONArray
import org.json.JSONObject
import java.util.TreeMap

/** Message IDs are account-wide. A gap may belong to another chat, or arrive in this chat later. */
class ProcessedMessages internal constructor(
    val seenRecent: MutableSet<Long> = linkedSetOf(),
    upTo: Long = 0,
    private val gaps: TreeMap<Long, Long> = TreeMap(),
) {
    var processedUpTo = upTo
        private set

    operator fun contains(id: Long): Boolean = id in seenRecent ||
        (id in 1..processedUpTo && (gaps.floorEntry(id)?.value ?: 0) < id)

    internal fun record(ids: Collection<Long>) {
        if (ids.isEmpty()) return
        // Legacy seen entries are evidence for individual IDs only, even when the largest is very high.
        val checked = if (processedUpTo == 0L) seenRecent + ids else ids
        for (id in checked) {
            if (id <= 0) continue
            if (id > processedUpTo) {
                if (id - processedUpTo > 1) gaps[processedUpTo + 1] = id - 1
                processedUpTo = id
            } else {
                val gap = gaps.floorEntry(id) ?: continue
                if (id > gap.value) continue
                gaps.remove(gap.key)
                if (gap.key < id) gaps[gap.key] = id - 1
                if (id < gap.value) gaps[id + 1] = gap.value
            }
        }
        for (id in ids) if (id > 0) {
            seenRecent.remove(id)
            seenRecent.add(id)
            if (seenRecent.size > RECENT_LIMIT) seenRecent.remove(seenRecent.first())
        }
    }

    internal fun write(row: JSONObject) {
        if (processedUpTo > 0) row.put("processedUpTo", processedUpTo)
        row.put("seenRecent", JSONArray(seenRecent.toList()))
        if (gaps.isEmpty()) row.remove("unprocessedRanges")
        else row.put("unprocessedRanges", JSONArray().apply { gaps.forEach { (lo, hi) -> put(lo).put(hi) } })
    }

    companion object {
        private const val RECENT_LIMIT = 512

        internal fun read(row: JSONObject): ProcessedMessages {
            val recent = row.optJSONArray("seenRecent") ?: row.optJSONArray("seen")
            val gaps = TreeMap<Long, Long>()
            row.optJSONArray("unprocessedRanges")?.let { pairs ->
                for (i in 0 until pairs.length() step 2) gaps[pairs.getLong(i)] = pairs.getLong(i + 1)
            }
            return ProcessedMessages(recent?.ids().orEmpty().takeLast(RECENT_LIMIT).toCollection(linkedSetOf()),
                row.optLong("processedUpTo"), gaps)
        }

        internal fun clear(row: JSONObject) {
            row.remove("processedUpTo")
            row.remove("seenRecent")
            row.remove("unprocessedRanges")
        }
    }
}
