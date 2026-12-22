package dev.jev.wechatmood.hook

import dev.jev.wechatmood.core.AnalysisCacheKey
import dev.jev.wechatmood.core.MessagePolicy
import dev.jev.wechatmood.voice.VoiceSource
import dev.jev.wechatmood.voice.VoiceText

data class MessageMetadata(val type: Int, val isSend: Int, val content: String, val talker: String,
    val messageId: Long = 0, val createdAt: Long = 0, val imagePath: String = "", val serverId: Long = 0) {
    private val quoteReply by lazy {
        if (type in setOf(49, 822083633) && isSend in 0..1 && talker.isNotBlank()) QuoteMessage.parse(body()) else null
    }
    private val cardDescription by lazy { MessageCardText.descriptiveText(type, body()) }
    private val systemNotice by lazy { SystemNoticeText.descriptiveText(type, body()) }
    fun quotedMessage() = quoteReply?.quoted
    fun locationText(includeLocation: Boolean = true): String? = if (includeLocation && type == 48 &&
        isSend in 0..1 && talker.isNotBlank()) MessageLocation.parse(body()) else null
    fun isAnalysisContent(includeLocation: Boolean = true) = type in setOf(1, 34) || quoteReply != null ||
        type == 48 && includeLocation || type == 47 || descriptiveText() != null
    /** Message kinds that may be picked by the ordinary chat scan; cards stay long-press only. */
    fun isAutomaticAnalysisTarget(): Boolean = type in setOf(1, 3, 34)
    fun incomingText(includeLocation: Boolean = true): String? =
        if (isSend == 0 && type != 34) readableText(includeLocation) else null
    fun isReplyTarget(includeLocation: Boolean = true): Boolean = isSend == 0 && talker.isNotBlank() && messageId > 0 &&
        (type == 1 && content.isNotBlank() || type == 34 || type == 48 && includeLocation ||
            imageKey != null || quoteReply != null || descriptiveText() != null)

    fun isOmittedMedia(includeLocation: Boolean = true): Boolean = type == 3 || type == 48 && !includeLocation

    fun replyText(includeLocation: Boolean = true): String? {
        if (isSend !in 0..1 || talker.isBlank()) return null
        return when (type) {
            1 -> content.takeIf(String::isNotBlank)
            34 -> VoiceText.WAITING
            48 -> locationText(includeLocation)
            else -> quoteReply?.text ?: descriptiveText()
        }
    }

    /** Stable across frames of an animated sticker. Never use its XML or file token as model input. */
    val imageKey: String? by lazy {
        if (isSend != 0 || messageId <= 0 || talker.isBlank()) return@lazy null
        val visual = type == 3 || type == 47 || (type == 1 && plainText()?.let(MessageEmoji::onlyEmoji) == true)
        if (visual) AnalysisCacheKey.digest(type.toString(), messageId.toString(), createdAt.toString(), content, imagePath) else null
    }

    val imageIsEmoji: Boolean by lazy {
        imageKey != null && (type == 47 || (type == 1 && plainText()?.let(MessageEmoji::onlyEmoji) == true))
    }

    fun voiceSource(): VoiceSource? = if (type == 34 && isSend in 0..1 && talker.isNotBlank() && messageId > 0)
        VoiceSource(talker, messageId, createdAt, isSend, imagePath, serverId) else null

    fun analysisText(includeLocation: Boolean = true): String? = if (voiceSource() != null) VoiceText.WAITING
        else readableText(includeLocation)

    fun plainText(includeLocation: Boolean = true): String? {
        if (isSend !in 0..1 || talker.isBlank()) return null
        val text = when (type) {
            1 -> body()
            48 -> locationText(includeLocation) ?: return null
            else -> quoteReply?.text ?: return null
        }
        return MessagePolicy.textOrNull(text)
    }

    private fun readableText(includeLocation: Boolean): String? = plainText(includeLocation)
        ?: if (isSend in 0..1 && talker.isNotBlank()) descriptiveText()?.let(MessagePolicy::textOrNull) else null

    private fun descriptiveText(): String? = systemNotice ?: cardDescription.takeUnless { type == 822083633 }

    private fun groupSender(): String? {
        if (isSend != 0 || !talker.endsWith("@chatroom")) return null
        val separator = if (type == 34) ":" else ":\n"
        if (!content.contains(separator)) return null
        return content.substringBefore(separator).takeIf {
            it.isNotBlank() && it.length <= 128 && it.none { c -> c.isWhitespace() || c == '<' || c == '>' }
        }
    }
    private fun body() = if (groupSender() != null && type != 34) content.substringAfter(":\n") else content

    fun speaker(): String = when {
        isSend == 1 -> "我"
        talker.endsWith("@chatroom") -> groupSender() ?: "对方（群成员未知）"
        else -> "对方"
    }
    companion object {
        private val fieldCache = java.util.concurrent.ConcurrentHashMap<Class<*>, Map<String, java.lang.reflect.Field?>>()

        private fun fields(type: Class<*>): Map<String, java.lang.reflect.Field?> = fieldCache.getOrPut(type) {
            listOf("field_type", "field_isSend", "field_content", "field_talker", "field_msgId", "field_createTime", "field_imgPath", "field_msgSvrId").associateWith { name ->
                generateSequence(type) { it.superclass }.takeWhile { it != Any::class.java }
                    .firstNotNullOfOrNull { clazz ->
                        runCatching { clazz.getDeclaredField(name).apply { isAccessible = true } }.getOrNull()
                    }
            }
        }

        fun read(item: Any?): MessageMetadata? {
            if (item == null) return null
            return runCatching {
                val accessors = fields(item.javaClass)
                fun value(name: String): Any? = accessors[name]?.get(item)
                MessageMetadata(value("field_type") as? Int ?: return null,
                    value("field_isSend") as? Int ?: return null,
                    value("field_content") as? String ?: "",
                    value("field_talker") as? String ?: "",
                    (value("field_msgId") as? Number)?.toLong() ?: 0,
                    (value("field_createTime") as? Number)?.toLong() ?: 0,
                    value("field_imgPath") as? String ?: "", (value("field_msgSvrId") as? Number)?.toLong() ?: 0)
            }.getOrNull()
        }
    }
}
