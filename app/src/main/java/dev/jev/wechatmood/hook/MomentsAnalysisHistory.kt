package dev.jev.wechatmood.hook

import dev.jev.wechatmood.core.AnalysisCacheKey
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Bounded, app-private history. It stores only card output, range, and timestamp. */
internal class MomentsAnalysisHistoryStore(
    private val read: () -> String?,
    private val write: (String) -> Boolean,
    private val maxEntriesPerPost: Int = MAX_ENTRIES_PER_POST,
    private val maxPosts: Int = MAX_POSTS,
) {
    internal data class Record(val id: String, val result: String, val scope: String, val createdAt: Long)

    init {
        require(maxEntriesPerPost > 0)
        require(maxPosts > 0)
    }

    @Synchronized fun save(snsId: String, result: String, scope: String, createdAt: Long): Record? {
        if (snsId.isBlank() || result.isBlank() || scope.isBlank() || createdAt <= 0) return null
        val root = root()
        val posts = root.optJSONObject(POSTS) ?: JSONObject().also { root.put(POSTS, it) }
        val key = postKey(snsId)
        val entries = posts.optJSONArray(key) ?: JSONArray()
        val record = Record(UUID.randomUUID().toString(), result, scope, createdAt)
        val next = JSONArray().put(encode(record))
        for (index in 0 until minOf(entries.length(), maxEntriesPerPost - 1)) {
            entries.optJSONObject(index)?.let(next::put)
        }
        posts.put(key, next)
        evictOldPosts(posts)
        return record.takeIf { write(root.toString()) }
    }

    @Synchronized fun load(snsId: String): List<Record> {
        if (snsId.isBlank()) return emptyList()
        val entries = root().optJSONObject(POSTS)?.optJSONArray(postKey(snsId)) ?: return emptyList()
        return (0 until entries.length()).mapNotNull { decode(entries.optJSONObject(it)) }
            .sortedByDescending(Record::createdAt)
    }

    @Synchronized fun deleteEntry(snsId: String, id: String): Boolean {
        if (snsId.isBlank() || id.isBlank()) return false
        val root = root()
        val posts = root.optJSONObject(POSTS) ?: return false
        val key = postKey(snsId)
        val entries = posts.optJSONArray(key) ?: return false
        val kept = JSONArray()
        var removed = false
        for (index in 0 until entries.length()) {
            val value = entries.optJSONObject(index) ?: continue
            if (!removed && value.optString("id") == id) removed = true else kept.put(value)
        }
        if (!removed) return false
        if (kept.length() == 0) posts.remove(key) else posts.put(key, kept)
        return write(root.toString())
    }

    @Synchronized fun deletePost(snsId: String): Boolean {
        if (snsId.isBlank()) return false
        val root = root()
        val posts = root.optJSONObject(POSTS) ?: return false
        val key = postKey(snsId)
        if (!posts.has(key)) return false
        posts.remove(key)
        return write(root.toString())
    }

    @Synchronized fun clearAll(): Boolean = write(JSONObject().put(VERSION, 1).put(POSTS, JSONObject()).toString())

    @Synchronized fun postCount(): Int = root().optJSONObject(POSTS)?.length() ?: 0

    private fun root(): JSONObject = runCatching {
        JSONObject(read().orEmpty()).takeIf { it.optInt(VERSION) == 1 } ?: emptyRoot()
    }.getOrDefault(emptyRoot())

    private fun emptyRoot() = JSONObject().put(VERSION, 1).put(POSTS, JSONObject())
    private fun postKey(snsId: String) = AnalysisCacheKey.digest("moments-analysis-history", snsId)
    private fun encode(record: Record) = JSONObject().put("id", record.id).put("result", record.result)
        .put("scope", record.scope).put("created_at", record.createdAt)

    private fun decode(value: JSONObject?): Record? = value?.let {
        val id = it.optString("id").takeIf(String::isNotBlank) ?: return@let null
        val result = it.optString("result").takeIf(String::isNotBlank) ?: return@let null
        val scope = it.optString("scope").takeIf(String::isNotBlank) ?: return@let null
        val createdAt = it.optLong("created_at").takeIf { time -> time > 0 } ?: return@let null
        Record(id, result, scope, createdAt)
    }

    private fun evictOldPosts(posts: JSONObject) {
        while (posts.length() > maxPosts) {
            var oldestKey: String? = null
            var oldestAt = Long.MAX_VALUE
            val keys = posts.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val entries = posts.optJSONArray(key)
                val latest = (0 until (entries?.length() ?: 0)).mapNotNull { entries?.optJSONObject(it)?.optLong("created_at") }
                    .maxOrNull() ?: 0L
                if (latest < oldestAt) { oldestAt = latest; oldestKey = key }
            }
            oldestKey?.let(posts::remove) ?: return
        }
    }

    private companion object {
        const val VERSION = "version"
        const val POSTS = "posts"
        const val MAX_ENTRIES_PER_POST = 5
        const val MAX_POSTS = 100
    }
}
