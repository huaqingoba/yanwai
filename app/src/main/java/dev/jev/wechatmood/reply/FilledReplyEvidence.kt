package dev.jev.wechatmood.reply

import android.content.Context
import android.text.Editable
import android.text.TextWatcher
import dev.jev.wechatmood.core.AnalysisCacheKey
import dev.jev.wechatmood.hook.MessageMetadata
import org.json.JSONArray
import org.json.JSONObject

/** One filled candidate can explain one confirmed outgoing text in the same account and chat. */
internal class FilledReplyEvidence(private val records: JSONArray = JSONArray()) {
    data class Match(val candidateBeforeEdit: String?)
    data class ConfirmedEdit(val candidate: String, val sentText: String, val sentAt: Long, val messageId: Long)

    /** Generated texts stay in the drawer until a selected part is copied and observed in the editor. */
    class Candidates(private val texts: List<String>, private val recordDraft: (String, Long, String?) -> Unit) {
        fun watchCopy(candidate: String): DraftWatcher? {
            if (candidate !in texts) return null
            var filledAt = 0L
            return DraftWatcher(candidate, {
                filledAt = System.currentTimeMillis()
                recordDraft(candidate, filledAt, null)
            }, { finalText -> recordDraft(candidate, filledAt, finalText) })
        }
    }

    /** Read-only, scoped to the editor where this particular clipboard candidate can be pasted. */
    class DraftWatcher(private val candidate: String, private val onFilled: () -> Unit,
        private val onCleared: (String) -> Unit) : TextWatcher {
        private var pasted = false
        private var finished = false

        override fun onTextChanged(text: CharSequence?, start: Int, before: Int, count: Int) {
            runCatching {
                if (!pasted && count == candidate.length && text?.regionMatches(start, candidate, 0, count) == true) {
                    pasted = true
                    onFilled()
                }
            }
        }

        override fun beforeTextChanged(text: CharSequence?, start: Int, count: Int, after: Int) {
            runCatching {
                if (!pasted || finished || text == null || start != 0 || count != text.length || after != 0) return
                finished = true
                if (text.length in 1..2000 && !text.contentEquals(candidate)) onCleared(text.toString())
            }
        }

        override fun afterTextChanged(text: Editable?) = Unit
    }

    private var changed = false
    private fun hash(talker: String, text: String) = AnalysisCacheKey.digest("filled", talker, text.trim())
    private fun entries() = (records.length() - 1 downTo 0).asSequence().map(records::getJSONObject)

    fun filled(talker: String, candidate: String, at: Long) {
        if (candidate.isBlank() || talker.isBlank() || at <= 0) return
        while (records.length() >= 256) records.remove(0)
        records.put(JSONObject().put("at", at).put("copy", hash(talker, candidate))
            .put("chat", AnalysisCacheKey.digest("filled-chat", talker)))
        changed = true
    }

    /** Called only after observing the copied text in the editor and the edited draft leaving it. */
    fun edited(talker: String, candidate: String, at: Long, finalText: String) {
        if (candidate.length > 2000 || finalText.length !in 1..2000 || finalText.isBlank() ||
            candidate.trim() == finalText.trim()) return
        val original = hash(talker, candidate)
        val row = entries().firstOrNull { it.optLong("at") == at && it.optString("copy") == original && !it.has("id") }
            ?: return
        // Never persist an unsent user's draft. Only a server-confirmed bubble can supply the actual wording.
        row.put("edited", hash(talker, finalText)).put("candidate", candidate)
        changed = true
    }

    fun match(talker: String, since: Long, messages: List<MessageMetadata>): Map<Long, Match> {
        if (records.length() == 0 || since <= 0) return emptyMap()
        val outgoing = messages.filter { it.talker == talker && it.type == 1 && it.isSend == 1 &&
            it.messageId > 0 && it.serverId != 0L && it.createdAt >= since && it.content.isNotBlank() }
            .distinctBy { it.messageId }.sortedWith(compareBy({ it.createdAt }, { it.messageId }))
        return buildMap {
            for (message in outgoing) {
                val digest = hash(talker, message.content)
                val eligible = entries().filter {
                    it.getLong("at") in since..message.createdAt && message.createdAt - it.getLong("at") <= WINDOW_MS &&
                        it.optString("edited", it.getString("copy")) == digest
                }
                // A bridge retry reuses its binding. A later identical bubble cannot consume it again.
                val row = eligible.firstOrNull { it.optLong("id") == message.messageId }
                    ?: eligible.firstOrNull { !it.has("id") } ?: continue
                if (!row.has("id")) { row.put("id", message.messageId); changed = true }
                if (row.optString("edited").isNotEmpty() && row.optString("edited") == digest &&
                    row.optString("sentText").isEmpty()) {
                    // The exact edited wording is retained only after matching a server-confirmed bubble.
                    row.put("sentText", message.content).put("sentAt", message.createdAt)
                    changed = true
                }
                put(message.messageId, Match(if (row.optString("edited") == digest) row.getString("candidate") else null))
            }
        }
    }

    /** User edits available for a manual save, after matching the actual sent bubble. */
    fun confirmedEdits(talker: String): List<ConfirmedEdit> = entries().mapNotNull { row ->
        if (row.optString("chat") != AnalysisCacheKey.digest("filled-chat", talker) ||
            !row.has("sentText") || !row.has("candidate")) return@mapNotNull null
        runCatching {
            ConfirmedEdit(row.getString("candidate"), row.getString("sentText"), row.getLong("sentAt"), row.getLong("id"))
        }.getOrNull()
    }.sortedByDescending { it.sentAt }.toList()

    companion object {
        const val WINDOW_MS = 15 * 60_000L

        /** Detached ledger for a one-off history read. Matching here never consumes a capture binding. */
        @Synchronized fun snapshot(ctx: Context, account: String): FilledReplyEvidence {
            val prefs = ctx.getSharedPreferences("yanwai_filled_replies", Context.MODE_PRIVATE)
            return FilledReplyEvidence(JSONArray(prefs.getString(account, "[]")))
        }

        @Synchronized fun <T> withAccount(ctx: Context, account: String, block: FilledReplyEvidence.() -> T): T {
            val ledger = snapshot(ctx, account)
            val result = ledger.block()
            if (ledger.changed) ctx.getSharedPreferences("yanwai_filled_replies", Context.MODE_PRIVATE)
                .edit().putString(account, ledger.records.toString()).apply()
            return result
        }
    }
}
