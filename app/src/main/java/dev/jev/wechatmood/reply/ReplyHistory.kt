package dev.jev.wechatmood.reply

import dev.jev.wechatmood.hook.MessageMetadata
import dev.jev.wechatmood.voice.VoiceText

data class RememberedReply(val context: ReplyContext, val suggestion: ReplySuggestion,
    val direction: String = "", val focusMessageId: Long? = null,
    val relationship: ReplyRelationship = ReplyRelationship.UNSPECIFIED, val selectedPart: Int = 0,
    val topics: TopicBatch? = null, val customRelationship: String = "")

/** Successful replies only. Never persisted, logged, or shared across conversations. */
class ReplyHistory(private val capacity: Int = 12) {
    init { require(capacity > 0) }
    private val replies = LinkedHashMap<Pair<String, String>, RememberedReply>(capacity, 0.75f, true)
    fun remember(reply: RememberedReply, accountScope: String = "") {
        replies[accountScope to reply.context.talker] = reply
        while (replies.size > capacity) replies.remove(replies.keys.first())
    }
    fun recall(talker: String, focusMessageId: Long? = null, accountScope: String = ""): RememberedReply? =
        replies[accountScope to talker]?.takeIf { focusMessageId == null || it.focusMessageId == focusMessageId }
    fun forget(talker: String, accountScope: String) { replies.remove(accountScope to talker) }
    fun clear() { replies.clear() }
    companion object {
        val process = ReplyHistory()

        /** Decode the sender and body once, before applying a feature's own window or text budget. */
        internal fun message(row: MessageMetadata): ReplyMessage? {
            if (row.isSend !in 0..1) return null
            val voice = row.voiceSource()
            val text = when {
                voice != null -> VoiceText.WAITING
                row.type != 1 || row.content.isBlank() -> return null
                row.isSend == 0 && row.talker.endsWith("@chatroom") -> row.content.substringAfter(":\n")
                else -> row.content
            }
            return ReplyMessage(row.messageId, row.speaker(), row.createdAt, text, voice)
        }

        /** All usable rows on this loaded page, independent of the last model reply. */
        internal fun reportPage(talker: String, rows: List<MessageMetadata>): ReplyContext {
            val same = rows.filter { it.talker == talker && it.messageId > 0 && it.isSend in 0..1 }
            val messages = same.asSequence().mapNotNull { row ->
                val decoded = message(row) ?: row.plainText()?.let { ReplyMessage(row.messageId, row.speaker(), row.createdAt, it) }
                    ?: return@mapNotNull null
                if (row.isSend == 0 && talker.endsWith("@chatroom")) decoded.copy(speaker = "群成员 · ${decoded.speaker}") else decoded
            }.filter { it.text.isNotBlank() }.distinctBy { it.id }
                .sortedWith(compareBy({ it.time }, { it.id })).toList()
            return ReplyContext(talker, messages, requestedMessages = messages.size,
                historyAnchor = same.lastOrNull { it.createdAt > 0 }?.let(ReplyHistoryAnchor::from))
        }
    }
}
