package dev.jev.wechatmood.ui

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

enum class ArchiveChangeKind(val label: String) {
    ADDED("新增"), MODIFIED("修改"), REMOVED("删除")
}

data class ArchiveFactChange(
    val kind: ArchiveChangeKind,
    val topic: String,
    val before: String = "",
    val after: String = "",
)

data class ArchiveChangeRecord(val at: Long, val changes: List<ArchiveFactChange>)

data class ArchiveHistorySnapshot(
    val facts: List<ArchiveFact>,
    val records: List<ArchiveChangeRecord>,
)

/** Local UI history only; the memory database remains the source of truth for current facts. */
object ArchiveChangeHistory {
    const val MAX_RECORDS_PER_CONTACT = 10

    /** First observation establishes a baseline. Later observations retain only real changes. */
    fun observe(previous: ArchiveHistorySnapshot?, currentFacts: List<ArchiveFact>, at: Long): ArchiveHistorySnapshot {
        val facts = currentFacts.filter { it.text.isNotBlank() }
        val changes = previous?.let { diff(it.facts, facts) }.orEmpty()
        val records = previous?.records.orEmpty().toMutableList()
        if (changes.isNotEmpty()) records += ArchiveChangeRecord(at, changes)
        return ArchiveHistorySnapshot(facts, records.takeLast(MAX_RECORDS_PER_CONTACT))
    }

    /** Matches identical entries first, then pairs remaining entries under a topic as modifications. */
    fun diff(before: List<ArchiveFact>, after: List<ArchiveFact>): List<ArchiveFactChange> {
        val oldByTopic = before.filter { it.text.isNotBlank() }.groupBy { topicKey(it.topic) }
        val newByTopic = after.filter { it.text.isNotBlank() }.groupBy { topicKey(it.topic) }
        val result = mutableListOf<ArchiveFactChange>()
        for (key in (oldByTopic.keys + newByTopic.keys).toSortedSet()) {
            val oldRows = oldByTopic[key].orEmpty().toMutableList()
            val newRows = newByTopic[key].orEmpty().toMutableList()
            for (old in oldRows.toList()) {
                val sameIndex = newRows.indexOfFirst { it.text.trim() == old.text.trim() }
                if (sameIndex >= 0) {
                    oldRows.remove(old)
                    newRows.removeAt(sameIndex)
                }
            }
            oldRows.sortBy { it.text }
            newRows.sortBy { it.text }
            val topic = newByTopic[key]?.firstOrNull()?.topic?.trim()
                ?: oldByTopic[key]?.firstOrNull()?.topic?.trim().orEmpty()
            val paired = minOf(oldRows.size, newRows.size)
            repeat(paired) { index ->
                result += ArchiveFactChange(ArchiveChangeKind.MODIFIED, topic,
                    oldRows[index].text.trim(), newRows[index].text.trim())
            }
            newRows.drop(paired).forEach { result += ArchiveFactChange(ArchiveChangeKind.ADDED, topic, after = it.text.trim()) }
            oldRows.drop(paired).forEach { result += ArchiveFactChange(ArchiveChangeKind.REMOVED, topic, before = it.text.trim()) }
        }
        return result.sortedWith(compareBy<ArchiveFactChange>({ it.topic.lowercase(Locale.ROOT) }, { it.kind.ordinal },
            { it.before.lowercase(Locale.ROOT) }, { it.after.lowercase(Locale.ROOT) }))
    }

    fun encode(snapshot: ArchiveHistorySnapshot): String = JSONObject()
        .put("facts", JSONArray(snapshot.facts.map { fact ->
            JSONObject().put("topic", fact.topic).put("text", fact.text).put("updatedAt", fact.updatedAt)
                .put("sources", JSONArray(fact.sources))
        }))
        .put("records", JSONArray(snapshot.records.takeLast(MAX_RECORDS_PER_CONTACT).map { record ->
            JSONObject().put("at", record.at).put("changes", JSONArray(record.changes.map { change ->
                JSONObject().put("kind", change.kind.name).put("topic", change.topic)
                    .put("before", change.before).put("after", change.after)
            }))
        })).toString()

    fun decode(value: String?): ArchiveHistorySnapshot? = runCatching {
        val root = JSONObject(value ?: return null)
        val facts = root.optJSONArray("facts")?.let { rows ->
            (0 until rows.length()).mapNotNull { index -> rows.optJSONObject(index)?.let { row ->
                ArchiveFact(row.optString("topic"), row.optString("text"), row.optLong("updatedAt"),
                    row.optJSONArray("sources")?.let { values -> (0 until values.length()).map { values.getString(it) } }.orEmpty())
            } }
        }.orEmpty()
        val records = root.optJSONArray("records")?.let { rows ->
            (0 until rows.length()).mapNotNull { index -> rows.optJSONObject(index)?.let { row ->
                val changes = row.optJSONArray("changes")?.let { changeRows ->
                    (0 until changeRows.length()).mapNotNull { changeIndex -> changeRows.optJSONObject(changeIndex)?.let { item ->
                        val kind = runCatching { ArchiveChangeKind.valueOf(item.optString("kind")) }.getOrNull()
                            ?: return@let null
                        ArchiveFactChange(kind, item.optString("topic"), item.optString("before"), item.optString("after"))
                    } }
                }.orEmpty()
                ArchiveChangeRecord(row.optLong("at"), changes)
            } }
        }.orEmpty().takeLast(MAX_RECORDS_PER_CONTACT)
        ArchiveHistorySnapshot(facts, records)
    }.getOrNull()

    private fun topicKey(topic: String) = topic.trim().lowercase(Locale.ROOT)
}

/** JSON codecs keep the app-owned preference state deterministic and straightforward to test. */
object ArchiveLocalStateCodec {
    fun encodeFavorites(keys: Set<String>): String = JSONArray(keys.filter(String::isNotBlank).sorted()).toString()

    fun decodeFavorites(value: String?): Set<String> = runCatching {
        val array = JSONArray(value ?: return emptySet())
        (0 until array.length()).mapNotNull { array.optString(it).takeIf(String::isNotBlank) }.toSet()
    }.getOrDefault(emptySet())
}
