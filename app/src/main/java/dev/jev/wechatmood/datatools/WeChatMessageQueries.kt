package dev.jev.wechatmood.datatools

import dev.jev.wechatmood.hook.MessageMetadata
import dev.jev.wechatmood.voice.VoiceSource

internal fun dataMessageKind(type: Int, content: String): MessageKind = when (type) {
    1 -> MessageKind.TEXT
    3 -> MessageKind.IMAGE
    34 -> MessageKind.VOICE
    43, 62 -> MessageKind.VIDEO
    47 -> MessageKind.EMOJI
    48 -> MessageKind.LOCATION
    42 -> MessageKind.CONTACT
    50 -> MessageKind.CALL
    822083633 -> MessageKind.QUOTE
    10000, 10002, 268445456, 268445458, 285222674, 889192497, 922746929 -> MessageKind.SYSTEM
    49 -> when (MessageMetadata(49, 0, content, "", 1, 1).let { MessageCardTextAccess.kind(content) }) {
        MessageKind.QUOTE -> MessageKind.QUOTE
        MessageKind.FILE -> MessageKind.FILE
        MessageKind.LINK -> MessageKind.LINK
        MessageKind.MINI_APP -> MessageKind.MINI_APP
        MessageKind.CALL -> MessageKind.CALL
        else -> MessageKind.CARD
    }
    else -> MessageKind.OTHER
}

/** Reuses the safe XML field parser already used by MessageMetadata and previews. */
private object MessageCardTextAccess {
    fun kind(content: String): MessageKind {
        val metadata = MessageMetadata(49, 0, content, "data-tools", 1, 1)
        if (metadata.quotedMessage() != null) return MessageKind.QUOTE
        val description = dev.jev.wechatmood.hook.MessageCardText.descriptiveText(49, content).orEmpty()
        return when {
            description.startsWith("[文件]") -> MessageKind.FILE
            description.startsWith("[链接]") -> MessageKind.LINK
            description.startsWith("[小程序]") -> MessageKind.MINI_APP
            else -> MessageKind.CARD
        }
    }
}

private fun groupSender(content: String, type: Int): String? {
    val divider = if (type == 34) ":" else ":\n"
    if (!content.contains(divider)) return null
    return content.substringBefore(divider).takeIf { it.isNotBlank() && it.length <= 128 &&
        it.none { character -> character.isWhitespace() || character == '<' || character == '>' } }
}

internal fun WeChatDataReader.messages(request: DataQuery): QueryPage<MessageHit> {
    val limit = pageSize(request.limit, request.offset)
    keyword(request.keyword)
    require(request.startTimeSec == null || request.startTimeSec >= 0) { "开始时间无效" }
    require(request.endTimeSec == null || request.endTimeSec >= 0) { "结束时间无效" }
    require(request.startTimeSec == null || request.endTimeSec == null || request.endTimeSec >= request.startTimeSec) {
        "结束时间不能早于开始时间"
    }
    if (request.talker.isNotBlank()) talker(request.talker)
    val table = schema("message", true)
    val snapshot = snapshot(request.snapshot)
    val id = identifier(table.need("msgId"))
    val talkerCol = identifier(table.need("talker"))
    val time = identifier(table.need("createTime"))
    val type = table.find("type")?.let(::identifier) ?: throw DataSourceUnavailable("message 缺少 type 列，无法分类消息")
    val sent = table.find("isSend")?.let(::identifier)
    val content = table.find("content")?.let(::identifier)
    val where = mutableListOf("$id > 0", "$id <= ?", "$talkerCol IS NOT NULL", "length(trim($talkerCol)) > 0")
    val args = mutableListOf(snapshot.throughMsgId.toString())
    if (request.talker.isNotBlank()) { where += "$talkerCol = ?"; args += request.talker }
    request.startTimeSec?.let { where += "$time >= ?"; args += storedTime(it, snapshot).toString() }
    request.endTimeSec?.let { where += "$time < ?"; args += storedTime(it, snapshot).toString() }
    if (sent != null) where += "($sent IS NULL OR $sent IN (0, 1))"
    val normalizedApp = "replace(replace(replace(replace(lower(COALESCE($content, '')), ' ', ''), char(9), ''), char(10), ''), char(13), '')"
    fun appSubtype(value: Int) = "(instr($normalizedApp, '<type>$value</type>') > 0 OR " +
        "instr($normalizedApp, '<type><![cdata[$value]]></type>') > 0)"
    if (request.kind != MessageKind.ALL) {
        where += when (request.kind) {
            MessageKind.TEXT -> "$type = 1"
            MessageKind.IMAGE -> "$type = 3"
            MessageKind.VOICE -> "$type = 34"
            MessageKind.VIDEO -> "$type IN (43, 62)"
            MessageKind.EMOJI -> "$type = 47"
            MessageKind.SYSTEM -> "$type IN (10000, 10002, 268445456, 268445458, 285222674, 889192497, 922746929)"
            MessageKind.LOCATION -> "$type = 48"
            MessageKind.CONTACT -> "$type = 42"
            MessageKind.QUOTE -> "($type = 822083633 OR ($type = 49 AND ${appSubtype(57)}))"
            MessageKind.FILE -> "($type = 49 AND ${appSubtype(6)})"
            MessageKind.LINK -> "($type = 49 AND ${appSubtype(5)})"
            MessageKind.MINI_APP -> "($type = 49 AND (${appSubtype(33)} OR ${appSubtype(36)}))"
            MessageKind.CALL -> "$type = 50"
            MessageKind.CARD -> "$type = 49 AND NOT (${appSubtype(5)} OR ${appSubtype(6)} OR ${appSubtype(33)} OR ${appSubtype(36)} OR ${appSubtype(57)})"
            MessageKind.OTHER -> "$type NOT IN (1, 3, 34, 42, 43, 47, 48, 49, 50, 62, 10000, 10002, 822083633, 268445456, 268445458, 285222674, 889192497, 922746929)"
            MessageKind.ALL -> "1 = 1"
        }
    }
    val body = "CASE WHEN $type IN (1, 34, 3, 43, 47, 48, 49, 50, 62, 42, 822083633, " +
        "10000, 10002, 268445456, 268445458, 285222674, 889192497, 922746929) THEN COALESCE($content, '') ELSE '' END"
    if (request.keyword.isNotEmpty()) {
        where += "$body LIKE ? ESCAPE '\\'"
        args += "%${escapeDataLike(request.keyword)}%"
    }
    val filter = where.joinToString(" AND ")
    val from = "FROM message WHERE $filter"
    val total = count(from, args)
    val order = if (request.order == MessageOrder.OLDEST_FIRST) "ASC" else "DESC"
    val rows = mutableListOf<MessageHit>()
    val fields = listOf("$id AS msgId", "$talkerCol AS talker", "$time AS createTime", "$type AS type",
        (sent ?: "NULL") + " AS isSend", "$content AS content",
        (table.find("imgPath", "imagePath")?.let(::identifier) ?: "NULL") + " AS imgPath",
        (table.find("msgSvrId", "msgsvrid")?.let(::identifier) ?: "NULL") + " AS msgSvrId").joinToString(", ")
    read("SELECT $fields $from ORDER BY $time $order, $id $order LIMIT ? OFFSET ?",
        args + listOf(limit.toString(), request.offset.toString())) { row ->
        val contentValue = row.text("content").orEmpty()
        val messageType = (row.number("type") ?: -1L).toInt()
        val direction = row.number("isSend")?.toInt()
        val idValue = row.number("msgId") ?: return@read
        val talkerValue = row.text("talker").orEmpty()
        var text = ""
        var quote: String? = null
        var quoteName: String? = null
        var transcript: String? = null
        try {
            val meta = MessageMetadata(messageType, direction ?: -1, contentValue, talkerValue, idValue,
                (row.number("createTime") ?: 0L) / snapshot.timeDivisor, row.text("imgPath").orEmpty(), row.number("msgSvrId") ?: 0L)
            text = meta.replyText(includeLocation = true) ?: dataMessageKind(messageType, contentValue).label.let { "[$it]" }
            val referenced = meta.quotedMessage()
            quote = referenced?.text
            quoteName = referenced?.displayName
            val voice = meta.voiceSource()
            if (voice != null) transcript = runCatching { source.transcript(voice) }.getOrNull()
            if (transcript != null) text = transcript.orEmpty()
            if (text.isBlank()) text = when (messageType) {
                1 -> "[文本]"
                34 -> "[语音]"
                else -> "[${dataMessageKind(messageType, contentValue).label}]"
            }
            rows += MessageHit(idValue, talkerValue, direction, messageType, dataMessageKind(messageType, contentValue),
                (row.number("createTime") ?: 0L) / snapshot.timeDivisor, text, sender = if (direction == 1) "我"
                    else if (talkerValue.endsWith("@chatroom")) groupSender(contentValue, messageType)
                    else null, quotedText = quote, quotedSender = quoteName, voiceTranscript = transcript,
                mediaPath = row.nonblank("imgPath"), serverId = row.number("msgSvrId"),
                rawContent = contentValue.takeIf { messageType in setOf(1, 34, 49, 822083633, 10000, 10002) })
        } catch (_: Exception) {
            val kind = dataMessageKind(messageType, "")
            rows += MessageHit(idValue, talkerValue, direction, messageType, kind,
                (row.number("createTime") ?: 0L) / snapshot.timeDivisor, "[${kind.label}]", mediaPath = row.nonblank("imgPath"))
        }
    }
    if (rows.any { it.kind == MessageKind.VOICE }) warnings += WeChatDataReader.VOICE_NOTE
    return page(total, rows, request.offset, limit, snapshot)
}
