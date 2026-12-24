package dev.jev.wechatmood.core

import org.json.JSONObject
import java.io.Closeable
import java.security.MessageDigest

interface AnalysisCacheDatabase : Closeable {
    fun execute(sql: String, args: List<String> = emptyList())
    fun query(sql: String, args: List<String> = emptyList()): String?
}

/** No credentials or account paths are stored: conversation and settings are hashes. */
data class AnalysisCacheKey(val value: String) {
    companion object {
        private val whitespace = Regex("[\\s\\p{Z}\\u0085]+")
        fun normalize(text: String): String = text.replace(whitespace, " ").trim()
        fun conversationKey(input: AnalysisInput): String = conversationKey(input.accountScope, input.talker)
        fun conversationKey(accountScope: String, talker: String): String = digest(accountScope, talker)
        internal fun forCaller(caller: Int, hash: String): String {
            require(hash.matches(Regex("[0-9a-f]{64}"))) { "Invalid cache key" }
            return digest(caller.toString(), hash)
        }
        fun digest(vararg values: String): String {
            val source = values.joinToString("") { "${it.length}:$it" }
            return MessageDigest.getInstance("SHA-256").digest(source.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
        }
        fun of(input: AnalysisInput, settings: RuntimeSettings): AnalysisCacheKey? {
            // A waiting voice marker is shared by every voice; only actual transcript text is content.
            if (input.voice != null && input.voiceState != dev.jev.wechatmood.voice.VoiceState.READY) return null
            if (!input.accountScope.matches(Regex("[0-9a-f]{64}")) || input.talker.isBlank() || normalize(input.text).isEmpty()) return null
            val learnedContext = (input.contactProfile.takeIf(String::isNotBlank)?.let { "|profile:${digest(it)}" }.orEmpty() +
                input.contactVoiceStyle.takeIf(String::isNotBlank)?.let { "|voice-style:${digest(it)}" }.orEmpty() +
                input.supplement.takeIf(String::isNotBlank)?.let { "|supplement:${digest(it)}" }.orEmpty())
            input.imageKey?.let {
                val values = mutableListOf("analysis-image-v2", conversationKey(input), it,
                    input.imageAccompaniesText.toString(), input.imageUnavailable.toString(),
                    if (input.imageAccompaniesText) normalize(input.text) else "", settings.analysisFingerprint())
                if (learnedContext.isNotEmpty()) values += learnedContext
                return AnalysisCacheKey(digest(*values.toTypedArray()))
            }
            val source = "analysis-v4|${conversationKey(input)}|${normalize(input.text)}|${settings.analysisFingerprint()}$learnedContext"
            return AnalysisCacheKey(MessageDigest.getInstance("SHA-256").digest(source.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) })
        }
        internal fun legacyKeys(input: AnalysisInput, settings: RuntimeSettings): List<AnalysisCacheKey> {
            if (input.supplement.isNotBlank() || input.imageKey != null || of(input, settings) == null ||
                input.messageId <= 0 || input.createdAt <= 0 ||
                settings.styleUsage != ReplyContextSwitches.DEFAULT_STYLE || settings.profileUsage != ReplyContextSwitches.DEFAULT_PROFILE)
                return emptyList()
            return listOfNotNull(settings.analysisFingerprint(), settings.legacyAnalysisFingerprint()).distinct().flatMap { fingerprint ->
                val oldInput = if (input.settingsFingerprint.isBlank()) input else input.copy(settingsFingerprint = fingerprint)
                val identity = oldInput.copy(context = emptyList(), coverage = ContextCoverage()).key
                listOf(
                    AnalysisCacheKey(digest("analysis-result-v3-emotion-distribution", identity, fingerprint)),
                    AnalysisCacheKey(digest("analysis-result-v2", identity, fingerprint)),
                    AnalysisCacheKey(digest("analysis-result-v2", oldInput.key, fingerprint)),
                )
            }.distinct()
        }
    }
}

/** Upgrade an exact old-format hit without discarding its original evidence or rerunning models. */
object AnalysisCacheLookup {
    fun find(input: AnalysisInput, settings: RuntimeSettings,
        read: (AnalysisCacheKey) -> CachedAnalysisResult?,
        promote: (AnalysisCacheKey, CachedAnalysisResult) -> Unit): CachedAnalysisResult? {
        val key = AnalysisCacheKey.of(input, settings) ?: return null
        read(key)?.let { return it }
        val result = AnalysisCacheKey.legacyKeys(input, settings).firstNotNullOfOrNull(read) ?: return null
        // A failed best-effort promotion must not turn a usable cached result into a model call.
        runCatching { promote(key, result) }
        return result
    }
}

data class CachedAnalysisResult(val mood: Mood, val evidence: String, val createdAt: Long = 0) {
    fun isExpired(now: Long, failureTtlMillis: Long = FAILURE_TTL_MILLIS): Boolean =
        mood.intentFailed && now - createdAt >= failureTtlMillis
    fun encode(): String = JSONObject().put("format", 1).put("label", mood.label).put("score", mood.score)
        .put("risk", mood.risk).put("detail", mood.detail)
        .put("emotions", JSONObject(mood.emotions))
        .put("intent_failed", mood.intentFailed).put("created_at", createdAt)
        .put("evidence", evidence).toString()
    companion object {
        const val FAILURE_TTL_MILLIS = 5 * 60 * 1000L
        const val RETRY_TEXT = "分析返回不完整，点击重试"
        fun failure(): Mood = Mood("不明确", 0.0, 0, "", RETRY_TEXT, intentFailed = true)
        fun decode(payload: String): CachedAnalysisResult {
            require(payload.toByteArray(Charsets.UTF_8).size <= 256 * 1024)
            val json = JSONObject(payload)
            require(json.getInt("format") == 1)
            val emotions = json.getJSONObject("emotions")
            val detail = json.getString("detail")
            val mood = Mood(json.getString("label"), json.getDouble("score"), json.getInt("risk"), "",
                detail, intentFailed = json.optBoolean("intent_failed"),
                emotions = emotions.keys().asSequence().associateWith(emotions::getDouble))
            require(mood.score.isFinite() && mood.emotions.values.all { it.isFinite() && it in 0.0..1.0 })
            return CachedAnalysisResult(mood, json.getString("evidence"), json.optLong("created_at"))
        }
    }
}

data class AnalysisCacheStats(val count: Int, val bytes: Long)

/** Opened by the module provider only. Reads, writes and management operations are serialized. */
class SqliteAnalysisCache(private val db: AnalysisCacheDatabase,
    private val capacity: Int = 5000, private val maxBytes: Long = 32L * 1024 * 1024,
    private val now: () -> Long = System::currentTimeMillis,
    private val failureTtlMillis: Long = CachedAnalysisResult.FAILURE_TTL_MILLIS) : Closeable {
    init {
        require(capacity > 0 && maxBytes > 0 && failureTtlMillis > 0)
        db.execute("CREATE TABLE IF NOT EXISTS analysis_results (cache_key TEXT PRIMARY KEY NOT NULL, payload TEXT NOT NULL, accessed INTEGER NOT NULL)")
        db.execute("CREATE INDEX IF NOT EXISTS analysis_accessed ON analysis_results(accessed)")
        if (db.query("SELECT name FROM pragma_table_info('analysis_results') WHERE name = 'created_at'") == null) {
            db.execute("ALTER TABLE analysis_results ADD COLUMN created_at INTEGER NOT NULL DEFAULT 0")
            db.execute("UPDATE analysis_results SET created_at = accessed")
        }
        if (db.query("SELECT name FROM pragma_table_info('analysis_results') WHERE name = 'conversation'") == null) {
            db.execute("ALTER TABLE analysis_results ADD COLUMN conversation TEXT NOT NULL DEFAULT ''")
        }
        db.execute("CREATE INDEX IF NOT EXISTS analysis_conversation ON analysis_results(conversation)")
    }

    @Synchronized fun find(key: AnalysisCacheKey): CachedAnalysisResult? {
        val payload = db.query("SELECT payload FROM analysis_results WHERE cache_key = ?", listOf(key.value)) ?: return null
        val result = runCatching { CachedAnalysisResult.decode(payload).copy(createdAt =
            db.query("SELECT created_at FROM analysis_results WHERE cache_key = ?", listOf(key.value))!!.toLong()) }
            .getOrNull()?.takeUnless { it.isExpired(now(), failureTtlMillis) }
        if (result == null) db.execute("DELETE FROM analysis_results WHERE cache_key = ?", listOf(key.value))
        else db.execute("UPDATE analysis_results SET accessed = ? WHERE cache_key = ?", listOf(now().toString(), key.value))
        return result
    }

    @Synchronized fun save(key: AnalysisCacheKey, mood: Mood, evidence: String, conversation: String = "") {
        save(key, CachedAnalysisResult(mood, evidence, now()), conversation)
    }

    @Synchronized fun save(key: AnalysisCacheKey, result: CachedAnalysisResult) {
        save(key, result, "")
    }

    @Synchronized fun save(key: AnalysisCacheKey, result: CachedAnalysisResult, conversation: String) {
        if (result.isExpired(now(), failureTtlMillis)) return
        val payload = result.encode()
        if (payload.toByteArray(Charsets.UTF_8).size > minOf(256L * 1024, maxBytes)) return
        db.execute("BEGIN IMMEDIATE")
        try {
            db.execute("INSERT OR REPLACE INTO analysis_results(cache_key, payload, accessed, created_at, conversation) VALUES(?, ?, ?, ?, ?)",
                listOf(key.value, payload, now().toString(), result.createdAt.toString(), conversation))
            trimToLimits()
            db.execute("COMMIT")
        } catch (error: Exception) {
            runCatching { db.execute("ROLLBACK") }
            throw error
        }
    }

    @Synchronized fun stats() = AnalysisCacheStats(
        requireNotNull(db.query("SELECT COUNT(*) FROM analysis_results")).toInt(), payloadBytes())

    @Synchronized fun clear(): Int = delete("DELETE FROM analysis_results")

    @Synchronized fun clearConversation(conversation: String): Int {
        require(conversation.isNotBlank()) { "Conversation must be specified" }
        return delete("DELETE FROM analysis_results WHERE conversation = ?", listOf(conversation))
    }

    @Synchronized fun clearOlderThan(cutoffMillis: Long): Int = delete(
        "DELETE FROM analysis_results WHERE created_at > 0 AND created_at < ?", listOf(cutoffMillis.toString()))

    /** Newest means most recently accessed; rowid makes ties deterministic. */
    @Synchronized fun keepNewest(keep: Int): Int {
        require(keep >= 0) { "Keep count must not be negative" }
        return delete("DELETE FROM analysis_results WHERE cache_key IN " +
            "(SELECT cache_key FROM analysis_results ORDER BY accessed DESC, rowid DESC LIMIT -1 OFFSET ?)",
            listOf(keep.toString()))
    }

    /** Delete the most recently accessed entries; rowid breaks ties like keepNewest. */
    @Synchronized fun clearNewest(count: Int): Int {
        require(count >= 0) { "Clear count must not be negative" }
        if (count == 0) return 0
        return delete("DELETE FROM analysis_results WHERE cache_key IN " +
            "(SELECT cache_key FROM analysis_results ORDER BY accessed DESC, rowid DESC LIMIT ?)",
            listOf(count.toString()))
    }

    /** Also used immediately after reopening with smaller limits. */
    @Synchronized fun trim(): Int {
        db.execute("BEGIN IMMEDIATE")
        try {
            val before = stats().count
            trimToLimits()
            val deleted = before - stats().count
            db.execute("COMMIT")
            return deleted
        } catch (error: Exception) {
            runCatching { db.execute("ROLLBACK") }
            throw error
        }
    }

    private fun trimToLimits() {
        keepNewest(capacity)
        // Sum once: shrinking a large cache must not rescan every payload after each deletion.
        var bytes = payloadBytes()
        while (bytes > maxBytes) {
            val oldestBytes = requireNotNull(db.query("SELECT length(CAST(payload AS BLOB)) FROM analysis_results " +
                "ORDER BY accessed ASC, rowid ASC LIMIT 1")).toLong()
            delete("DELETE FROM analysis_results WHERE rowid IN " +
                "(SELECT rowid FROM analysis_results ORDER BY accessed ASC, rowid ASC LIMIT 1)")
            bytes -= oldestBytes
        }
    }

    private fun payloadBytes() = requireNotNull(db.query(
        "SELECT COALESCE(SUM(length(CAST(payload AS BLOB))), 0) FROM analysis_results")).toLong()

    private fun delete(sql: String, args: List<String> = emptyList()): Int {
        db.execute(sql, args)
        return requireNotNull(db.query("SELECT changes()")).toInt()
    }

    @Synchronized override fun close() = db.close()
}
