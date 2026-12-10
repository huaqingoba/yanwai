package dev.jev.wechatmood.analysis

import dev.jev.wechatmood.core.AnalysisCacheKey
import dev.jev.wechatmood.core.AnalysisInput
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.reply.ReplySettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject

/** Keeps the exact chat-completions prefix of successful analyses in host-process memory. */
internal class AnalysisSessionStore(
    private val maxSessions: Int = 4,
    private val maxTurns: Int = 8,
    private val ttlMs: Long = 15 * 60_000L,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private data class Key(val account: String, val talker: String)
    private data class Stamp(val id: Long, val time: Long, val contentHash: String)
    private data class Window(val fingerprint: String, val rows: List<Stamp>, val block: Int, val turn: Int)
    private data class Session(val prefix: String, val window: Window, val turns: Int, val updated: Long)
    private class Slot(var session: Session? = null)
    private data class Attempt(val key: Key, val slot: Slot, val fullWindow: Window, val payload: JSONObject,
        val parent: Session? = null, val window: Window = fullWindow)
    private val slots = LinkedHashMap<Key, Slot>(4, 0.75f, true)

    /** [full] is the original protocol payload. Only a hit builds a different request. */
    suspend fun exchange(input: AnalysisInput, config: ReplySettings, full: JSONObject, enabled: Boolean,
        llmEmotion: Boolean, active: () -> Boolean, send: suspend (JSONObject) -> String): String {
        if (!enabled || input.imageKey != null) return send(full)
        fun complete(body: String) = if (llmEmotion) !LlmEmotionProtocol.parse(body).intentFailed
            else { IntentProtocol.parse(body); true }
        suspend fun checkActive() {
            currentCoroutineContext().ensureActive()
            if (!active()) throw CancellationException("分析配置已改变")
        }

        var attempt = cacheAction("PREPARE") { prepare(input, config, full) }
        val hit = attempt?.takeIf { it.parent != null }
        if (hit != null) {
            try {
                checkActive()
                val body = send(hit.payload)
                checkActive()
                check(complete(body))
                cacheAction("SAVE") { commit(hit, body) }
                return body
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                MoodLog.w("ANALYSIS_SESSION_FALLBACK " + error.javaClass.simpleName)
                synchronized(this) { if (hit.slot.session === hit.parent) hit.slot.session = null }
            }
            checkActive()
            // Retain ownership of the original slot so a late retry cannot resurrect an invalidated session.
            attempt = hit.copy(payload = full, parent = null, window = hit.fullWindow)
        }

        val body = send(full)
        if (attempt != null) {
            checkActive()
            cacheAction("SAVE") { if (complete(body)) commit(attempt, body) }
        }
        return body
    }

    private inline fun <T> cacheAction(action: String, block: () -> T): T? = runCatching(block).onFailure {
        if (it is CancellationException) throw it
        MoodLog.w("ANALYSIS_SESSION_$action " + it.javaClass.simpleName)
    }.getOrNull()

    private fun stamp(row: JSONObject, voiceState: String) = Stamp(row.getLong("message_id"), row.getLong("sent_at_ms"),
        AnalysisCacheKey.digest(row.getString("speaker"), row.getString("message"), row.getString("message_source"),
            row.get("quoted_message").toString(), voiceState))

    @Synchronized private fun prepare(input: AnalysisInput, config: ReplySettings, full: JSONObject): Attempt? {
        if (input.accountScope.isBlank() || input.talker.isBlank() || input.messageId <= 0 || input.createdAt <= 0) return null
        val messages = full.getJSONArray("messages")
        if (messages.length() != 2 || messages.getJSONObject(0).optString("role") != "system" ||
            messages.getJSONObject(1).optString("role") != "user") return null
        // Work on the encoded evidence actually selected by AnalysisState (including its history budget).
        val state = JSONObject(messages.getJSONObject(1).getString("content"))
        val history = state.getJSONArray("context")
        val rows = buildList {
            for (i in 0 until history.length()) {
                val row = history.getJSONObject(i)
                if (row.optLong("message_id") <= 0 || row.optLong("sent_at_ms") <= 0) return null
                add(stamp(row, row.getString("voice_state")))
            }
            add(stamp(state, input.voiceState.name))
        }
        if (rows.last().id != input.messageId || rows.last().time != input.createdAt ||
            rows.zipWithNext().any { (a, b) -> b.id <= a.id || b.time < a.time }) return null

        val options = JSONObject()
        full.keys().forEach { if (it != "messages") options.put(it, full.get(it)) }
        // Includes timezone, time guidance, actual background text/revision and any future static evidence.
        val stable = JSONObject()
        state.keys().asSequence().filter { it !in TURN_FIELDS }.toList().forEach { stable.put(it, state.remove(it)) }
        val fingerprint = AnalysisCacheKey.digest(config.endpoint, config.apiKey, config.model, config.effort.name,
            input.settingsFingerprint, options.toString(), messages.getJSONObject(0).toString(), stable.toString(),
            state.getJSONObject("context_coverage").getString("source"))
        val window = Window(fingerprint, rows, state.getInt("time_block"), state.getInt("speaker_turn"))
        val key = Key(input.accountScope, input.talker)
        val slot = slots.getOrPut(key) { Slot() }
        if (slots.size > maxSessions) slots.remove(slots.keys.first())
        val previous = slot.session
        val fresh = Attempt(key, slot, window, full)
        if (previous == null || previous.window.fingerprint != fingerprint ||
            now() - previous.updated !in 0..ttlMs || previous.turns >= maxTurns) return fresh

        // The overlap must be an unchanged suffix through the previous target, in the same order.
        val anchor = rows.indexOf(previous.window.rows.last())
        if (anchor !in 0 until rows.lastIndex || previous.window.rows.takeLast(anchor + 1) != rows.take(anchor + 1)) return fresh
        val anchorRow = history.getJSONObject(anchor)
        val blockOffset = previous.window.block - anchorRow.getInt("time_block")
        val turnOffset = previous.window.turn - anchorRow.getInt("speaker_turn")
        fun align(row: JSONObject) = row.put("time_block", row.getInt("time_block") + blockOffset)
            .put("speaker_turn", row.getInt("speaker_turn") + turnOffset)
        val added = JSONArray()
        for (i in anchor + 1 until history.length()) added.put(align(history.getJSONObject(i)))
        state.remove("context")
        state.put("continuation", true).put("previous_target_id", rows[anchor].id)
        if (added.length() > 0) state.put("new_context", added)
        val next = JSONArray(previous.prefix).put(message("user", align(state).toString()))
        if (next.toString().length > MAX_CHARS) return fresh
        val payload = JSONObject(full.toString()).put("messages", next)
        return fresh.copy(payload = payload, parent = previous,
            window = window.copy(block = window.block + blockOffset, turn = window.turn + turnOffset))
    }

    @Synchronized private fun commit(attempt: Attempt, body: String) {
        if (slots[attempt.key] !== attempt.slot) return  // Invalidated or evicted during the HTTP request.
        val current = attempt.slot.session
        val time = now()
        if (current != null && time - current.updated in 0..ttlMs &&
            current.window.rows.last().id >= attempt.window.rows.last().id) return
        // Preserve the assistant content verbatim, including JSON whitespace or Markdown fences.
        val choice = JSONObject(body).getJSONArray("choices").getJSONObject(0)
        val content = choice.getJSONObject("message").opt("content") as? String ?: return
        if (choice.optString("finish_reason") != "stop" || content.isBlank() || content.length > MAX_CHARS) return
        val prefix = JSONArray(attempt.payload.getJSONArray("messages").toString()).put(message("assistant", content)).toString()
        if (prefix.length <= MAX_CHARS)
            attempt.slot.session = Session(prefix, attempt.window, (attempt.parent?.turns ?: 0) + 1, time)
    }

    @Synchronized fun invalidateConversation(talker: String) { slots.keys.removeAll { it.talker == talker } }
    @Synchronized fun clear() { slots.clear() }

    private fun message(role: String, content: String) = JSONObject().put("role", role).put("content", content)

    private companion object {
        const val MAX_CHARS = 120_000
        val TURN_FIELDS = setOf("message", "message_source", "quoted_message", "speaker", "message_id",
            "sent_at_ms", "sent_at", "gap_from_previous_minutes", "different_day_from_previous", "time_block",
            "speaker_turn", "context", "context_coverage")
    }
}
