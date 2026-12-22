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
        internal fun message(row: MessageMetadata, includeLocation: Boolean = true): ReplyMessage? {
            if (row.isSend !in 0..1) return null
            val voice = row.voiceSource()
            val text = when {
                voice != null -> VoiceText.WAITING
                row.type == 48 -> row.locationText(includeLocation) ?: return null
                row.type != 1 -> row.replyText(includeLocation) ?: return null
                row.content.isBlank() -> return null
                row.isSend == 0 && row.talker.endsWith("@chatroom") -> row.content.substringAfter(":\n")
                else -> row.content
            }
            return ReplyMessage(row.messageId, row.speaker(), row.createdAt, text, voice)
        }

        internal fun isReadable(row: MessageMetadata, includeLocation: Boolean = true): Boolean =
            row.isSend in 0..1 && (row.type == 1 && row.content.isNotBlank() ||
                row.voiceSource() != null || row.replyText(includeLocation) != null)

        internal fun reportMessage(row: MessageMetadata): ReplyMessage? {
            if (row.messageId <= 0 || row.isSend !in 0..1) return null
            if (row.type in setOf(42, 43, 47, 50, 62) || row.type == 49 && row.quotedMessage() == null) return null
            val decoded = message(row) ?: row.plainText()?.let { ReplyMessage(row.messageId, row.speaker(), row.createdAt, it) }
                ?: return null
            if (decoded.text.isBlank()) return null
            return if (row.isSend == 0 && row.talker.endsWith("@chatroom")) decoded.copy(speaker = "群成员 · ${decoded.speaker}") else decoded
        }
    }
}
