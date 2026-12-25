package dev.jev.wechatmood.hook

import dev.jev.wechatmood.core.AnalysisHistoryLimits
import dev.jev.wechatmood.core.AnalysisCacheKey
import dev.jev.wechatmood.core.EmotionDistribution
import dev.jev.wechatmood.core.EmotionScore
import dev.jev.wechatmood.core.Mood
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal data class HistoryStats(val records: Int, val objects: Int, val bytes: Long)

/** Bounded, app-private card history with optional file-backed original-content snapshots. */
internal class MomentsAnalysisHistoryStore(
    private val read: () -> String?,
    private val write: (String) -> Boolean,
    private val maxEntriesPerPost: Int = MAX_ENTRIES_PER_POST,
    private val maxPosts: Int = MAX_POSTS,
    private val limits: (() -> AnalysisHistoryLimits)? = null,
    private val onDropped: ((List<Record>) -> Unit)? = null,
) : AnalysisHistoryStore {
    internal data class Record(
        val id: String,
        val result: String,
        val scope: String,
        val createdAt: Long,
        /** Normalized for both new records and legacy records without this field. */
        val distribution: List<EmotionScore> = EmotionDistribution.normalize(),
        val origin: String = "",
    ) {
        /** Reconstruct the same card model used by the live result renderer. */
        fun asMood(): Mood {
            val detail = result.lineSequence().drop(1)
                .filterNot { it.trimStart().startsWith("情绪：") || it.trimStart().startsWith("已读") ||
                    it.startsWith("图片未能读取") || it.startsWith("部分配图未能读取") ||
                    it.startsWith("模型不支持图片") || it.startsWith("图片分析已关闭") }
                .joinToString("\n").trim()
                .ifBlank { "意图解析：信息不足，无法判断意图。" }
            return Mood("LLM 解读", 0.0, 0, "", detail,
                emotions = distribution.associate { it.label to it.percent / 100.0 })
        }
    }

    init {
        require(maxEntriesPerPost > 0)
        require(maxPosts > 0)
    }

    @Synchronized fun save(snsId: String, result: String, scope: String, createdAt: Long,
        mood: Mood? = null, origin: String = ""): Record? {
        if (snsId.isBlank() || result.isBlank() || scope.isBlank() || createdAt <= 0) return null
        val activeLimits = limits?.invoke()?.normalized
        val root = root()
        val posts = root.optJSONObject(POSTS) ?: JSONObject().also { root.put(POSTS, it) }
        val previous = if (onDropped != null) recordObjects(posts) else emptyList()
        val key = postKey(snsId)
        val entries = posts.optJSONArray(key) ?: JSONArray()
        val distribution = mood?.distribution?.let(::normalizeDistribution)
            ?: distributionFromResult(result)
        val record = Record(UUID.randomUUID().toString(), result, scope, createdAt, distribution, origin)
        val next = JSONArray().put(encode(record))
        val copyCount = if (activeLimits == null) minOf(entries.length(), maxEntriesPerPost - 1) else entries.length()
        for (index in 0 until copyCount) {
            entries.optJSONObject(index)?.let(next::put)
        }
        posts.put(key, next)
        val payload = if (activeLimits == null) {
            evictOldPosts(posts)
            root.toString()
        } else trimToLimits(root, posts, record.id, activeLimits)
        if (!write(payload)) return null
        if (onDropped != null) {
            val retainedIds = recordObjects(root.optJSONObject(POSTS)).mapTo(HashSet()) { it.optString("id") }
            dropped(previous.filterNot { it.optString("id") in retainedIds }.mapNotNull(::decode))
        }
        return record
    }

    @Synchronized override fun load(snsId: String): List<Record> {
        if (snsId.isBlank()) return emptyList()
        val entries = root().optJSONObject(POSTS)?.optJSONArray(postKey(snsId)) ?: return emptyList()
        return (0 until entries.length()).mapNotNull { decode(entries.optJSONObject(it)) }
            .sortedByDescending(Record::createdAt)
    }

    @Synchronized override fun deleteEntry(snsId: String, id: String): Boolean {
        if (snsId.isBlank() || id.isBlank()) return false
        val root = root()
        val posts = root.optJSONObject(POSTS) ?: return false
        val key = postKey(snsId)
        val entries = posts.optJSONArray(key) ?: return false
        val kept = JSONArray()
        var removed: Record? = null
        var found = false
        for (index in 0 until entries.length()) {
            val value = entries.optJSONObject(index) ?: continue
            if (!found && value.optString("id") == id) {
                found = true
                removed = decode(value)
            } else kept.put(value)
        }
        if (!found) return false
        if (kept.length() == 0) posts.remove(key) else posts.put(key, kept)
        return write(root.toString()).also { if (it) dropped(listOfNotNull(removed)) }
    }

    @Synchronized override fun deletePost(snsId: String): Boolean {
        if (snsId.isBlank()) return false
        val root = root()
        val posts = root.optJSONObject(POSTS) ?: return false
        val key = postKey(snsId)
        if (!posts.has(key)) return false
        val removed = records(posts.optJSONArray(key))
        posts.remove(key)
        return write(root.toString()).also { if (it) dropped(removed) }
    }

    @Synchronized override fun clearAll(): Boolean {
        val removed = if (onDropped != null) recordObjects(root().optJSONObject(POSTS)).mapNotNull(::decode) else emptyList()
        return write(emptyRoot().toString()).also { if (it) dropped(removed) }
    }

    private fun recordObjects(posts: JSONObject?): List<JSONObject> = posts?.keys()?.asSequence()?.flatMap { key ->
        val entries = posts.optJSONArray(key)
        (0 until (entries?.length() ?: 0)).asSequence().mapNotNull { entries?.optJSONObject(it) }
    }?.toList().orEmpty()

    private fun records(entries: JSONArray?): List<Record> =
        (0 until (entries?.length() ?: 0)).mapNotNull { decode(entries?.optJSONObject(it)) }

    private fun dropped(records: List<Record>) {
        if (records.isNotEmpty()) runCatching { onDropped?.invoke(records) }
    }

    @Synchronized override fun postCount(): Int = root().optJSONObject(POSTS)?.length() ?: 0

    @Synchronized fun stats(): HistoryStats {
        val root = root()
        val posts = root.optJSONObject(POSTS) ?: JSONObject()
        val records = posts.keys().asSequence().sumOf { posts.optJSONArray(it)?.length() ?: 0 }
        return HistoryStats(records, posts.length(), root.toString().toByteArray(Charsets.UTF_8).size.toLong())
    }

    private class RetainedPost(val key: String, values: List<JSONObject>) {
        val entries = values.map { RetainedEntry(this, it) }
        var count = entries.size
    }
    private class RetainedEntry(val post: RetainedPost, val value: JSONObject) {
        val createdAt = value.optLong("created_at")
        var kept = true
    }

    /** One global age ordering, linear removal passes, at most two full serializations and one write. */
    private fun trimToLimits(root: JSONObject, posts: JSONObject, savedId: String, limits: AnalysisHistoryLimits): String {
        val retained = posts.keys().asSequence().mapNotNull { key ->
            val entries = posts.optJSONArray(key) ?: return@mapNotNull null
            val values = (0 until entries.length()).mapNotNull(entries::optJSONObject)
                .sortedWith(compareByDescending<JSONObject> { it.optString("id") == savedId }
                    .thenByDescending { it.optLong("created_at") })
                .take(limits.maxEntriesPerObject)
            values.takeIf { it.isNotEmpty() }?.let { RetainedPost(key, it) }
        }.toList()
        val oldest = retained.flatMap { it.entries }.sortedWith(compareBy<RetainedEntry> { it.createdAt }
            .thenBy { it.post.key }.thenBy { it.value.optString("id") })
        var records = oldest.size
        var objects = retained.size
        fun remove(entry: RetainedEntry) {
            if (!entry.kept) return
            entry.kept = false
            records--
            if (--entry.post.count == 0) objects--
        }
        // Protect the newly saved result even after a clock correction or an oversized result.
        for (entry in oldest) {
            if (records <= limits.maxRecords) break
            if (entry.value.optString("id") != savedId) remove(entry)
        }
        val oldestPosts = retained.filter { it.count > 0 }.sortedWith(compareBy<RetainedPost> { post ->
            post.entries.filter { it.kept }.maxOf { it.createdAt }
        }.thenBy { it.key })
        for (post in oldestPosts) {
            if (objects <= limits.maxObjects) break
            if (post.entries.any { it.kept && it.value.optString("id") == savedId }) continue
            post.entries.forEach(::remove)
        }
        fun serialize(): String {
            val keptPosts = JSONObject()
            retained.filter { it.count > 0 }.forEach { post ->
                val entries = JSONArray()
                post.entries.filter { it.kept }.forEach { entries.put(it.value) }
                keptPosts.put(post.key, entries)
            }
            return root.put(POSTS, keptPosts).toString()
        }
        var payload = serialize()
        var bytes = payload.toByteArray(Charsets.UTF_8).size.toLong()
        var sizeTrimmed = false
        for (entry in oldest) {
            if (bytes <= limits.maxBytes) break
            if (!entry.kept || entry.value.optString("id") == savedId) continue
            // JSON byte deltas are exact: an array comma, or an empty object's entire property.
            var removedBytes = entry.value.toString().toByteArray(Charsets.UTF_8).size.toLong()
            removedBytes += if (entry.post.count > 1) 1L else {
                JSONObject.quote(entry.post.key).toByteArray(Charsets.UTF_8).size + 3L + if (objects > 1) 1L else 0L
            }
            remove(entry)
            bytes -= removedBytes
            sizeTrimmed = true
        }
        if (sizeTrimmed) payload = serialize()
        return payload
    }

    private fun root(): JSONObject = runCatching {
        JSONObject(read().orEmpty()).takeIf { it.optInt(VERSION) == 1 } ?: emptyRoot()
    }.getOrDefault(emptyRoot())

    private fun emptyRoot() = JSONObject().put(VERSION, 1).put(POSTS, JSONObject())
    private fun postKey(snsId: String) = AnalysisCacheKey.digest("moments-analysis-history", snsId)
    private fun encode(record: Record): JSONObject {
        val distribution = JSONArray()
        record.distribution.forEach { score ->
            distribution.put(JSONObject().put("label", score.label).put("percent", score.percent))
        }
        return JSONObject().put("id", record.id).put("result", record.result)
            .put("scope", record.scope).put("created_at", record.createdAt)
            .put("distribution", distribution).put("origin", record.origin)
    }

    private fun decode(value: JSONObject?): Record? = value?.let {
        val id = it.optString("id").takeIf(String::isNotBlank) ?: return@let null
        val result = it.optString("result").takeIf(String::isNotBlank) ?: return@let null
        val scope = it.optString("scope").takeIf(String::isNotBlank) ?: return@let null
        val createdAt = it.optLong("created_at").takeIf { time -> time > 0 } ?: return@let null
        val distribution = decodeDistribution(it.optJSONArray("distribution"), result)
        Record(id, result, scope, createdAt, distribution, it.optString("origin", ""))
    }

    private fun normalizeDistribution(scores: List<EmotionScore>): List<EmotionScore> =
        EmotionDistribution.normalize(scores.associate { it.label to it.percent.toDouble() })

    /** Parse the old text-only history format when no explicit distribution was stored. */
    private fun distributionFromResult(result: String): List<EmotionScore> {
        val line = result.lineSequence().firstOrNull { it.trimStart().startsWith("情绪：") }
            ?: return EmotionDistribution.normalize(text = result)
        val values = line.substringAfter("情绪：", "").split(Regex("[、,，]"))
            .mapNotNull { item ->
                Regex("^\\s*(.+?)\\s+(\\d+(?:\\.\\d+)?)\\s*%\\s*$").matchEntire(item)?.let { match ->
                    match.groupValues[1].trim() to match.groupValues[2].toDoubleOrNull()
                }
            }.mapNotNull { (label, value) -> value?.let { label to it } }
            .toMap()
        return if (values.isEmpty()) EmotionDistribution.normalize(text = result)
        else EmotionDistribution.normalize(values)
    }

    private fun decodeDistribution(value: JSONArray?, result: String): List<EmotionScore> {
        if (value == null) return distributionFromResult(result)
        val scores = (0 until value.length()).mapNotNull { index ->
            val item = value.optJSONObject(index) ?: return@mapNotNull null
            val label = item.optString("label").takeIf(String::isNotBlank) ?: return@mapNotNull null
            val percent = item.optInt("percent", -1).takeIf { it >= 0 } ?: return@mapNotNull null
            EmotionScore(label, percent)
        }
        return if (scores.isEmpty()) distributionFromResult(result) else normalizeDistribution(scores)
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
