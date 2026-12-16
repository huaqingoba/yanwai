package dev.jev.wechatmood.reply

import dev.jev.wechatmood.core.AnalysisCacheKey
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class SavedReplyPhrase(val id: String, val title: String, val scene: ReplyScene, val text: String,
    val savedAt: Long, val coaching: ReplyCoaching? = null) {
    fun encode() = JSONObject().put("id", id).put("title", title).put("scene", scene.name)
        .put("text", text).put("savedAt", savedAt).put("coaching", coaching?.json() ?: JSONObject.NULL)

    companion object {
        fun decode(row: JSONObject): SavedReplyPhrase = SavedReplyPhrase(
            row.getString("id"), row.getString("title"), ReplyScene.valueOf(row.getString("scene")),
            row.getString("text"), row.getLong("savedAt"), ReplyCoaching.read(row.opt("coaching")))
    }
}

/** Explicitly saved, account-scoped phrases. The caller owns the local-only SharedPreferences adapter. */
class ReplyPhraseLibrary(account: String?, private val read: (String) -> String?,
    private val write: (String, String?) -> Boolean) {
    private val key = account?.takeIf { it.matches(Regex("[0-9a-f]{64}")) }
        ?.let { "reply_phrases_" + AnalysisCacheKey.digest("reply-phrases-v1", it) }

    val available get() = key != null

    fun list(): List<SavedReplyPhrase> {
        val storageKey = key ?: return emptyList()
        val raw = read(storageKey) ?: return emptyList()
        require(raw.length <= MAX_STORAGE_CHARS) { "话术库数据超过安全上限" }
        val rows = JSONArray(raw)
        require(rows.length() <= MAX_PHRASES) { "话术库数据格式无效" }
        return (0 until rows.length()).map { SavedReplyPhrase.decode(rows.getJSONObject(it)) }
            .sortedByDescending { it.savedAt }
    }

    fun save(title: String, scene: ReplyScene, text: String, coaching: ReplyCoaching? = null,
        now: Long = System.currentTimeMillis()): SavedReplyPhrase {
        val storageKey = checkNotNull(key) { "微信账号尚未确认，话术不会保存" }
        val cleanTitle = title.trim()
        val cleanText = text.trim()
        require(cleanTitle.isNotEmpty() && cleanTitle.length <= MAX_TITLE_LENGTH && cleanTitle.none(Char::isISOControl)) {
            "场景名称请填写 1～40 个字"
        }
        require(cleanText.isNotEmpty() && cleanText.length <= MAX_TEXT_LENGTH) { "话术需为 1～8,000 字" }
        val phrases = list()
        require(phrases.size < MAX_PHRASES) { "话术库最多保存 $MAX_PHRASES 条，请先整理已有话术" }
        val phrase = SavedReplyPhrase("phrase:${UUID.randomUUID()}", cleanTitle, scene, cleanText, now, coaching)
        persist(storageKey, phrases + phrase)
        return phrase
    }

    fun delete(id: String) {
        val storageKey = checkNotNull(key) { "微信账号尚未确认" }
        require(id.matches(Regex("phrase:[0-9a-f-]{36}")))
        val phrases = list()
        if (phrases.none { it.id == id }) return
        persist(storageKey, phrases.filterNot { it.id == id })
    }

    private fun persist(storageKey: String, phrases: List<SavedReplyPhrase>) {
        val encoded = JSONArray().apply { phrases.forEach { put(it.encode()) } }.toString()
        require(encoded.length <= MAX_STORAGE_CHARS) { "话术库内容超过安全上限" }
        check(write(storageKey, encoded)) { "写入本机话术库失败，请重试" }
    }

    companion object {
        const val MAX_PHRASES = 100
        const val MAX_TITLE_LENGTH = 40
        const val MAX_TEXT_LENGTH = 8000
        const val MAX_STORAGE_CHARS = 1_200_000
    }
}
