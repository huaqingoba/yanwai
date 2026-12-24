package dev.jev.wechatmood.memory

import dev.jev.wechatmood.hook.MessageMetadata
import dev.jev.wechatmood.reply.FilledReplyEvidence
import dev.jev.wechatmood.reply.ReplyHistoryQuery
import dev.jev.wechatmood.reply.ChatHistoryUnavailable
import dev.jev.wechatmood.voice.VoiceSource
import java.util.concurrent.CancellationException

internal object TidyHistoryReader {
    const val CHAT_COUNT_SQL = "SELECT COUNT(*), MAX(msgId) FROM message WHERE talker = ?"

    data class Result(val rows: List<ContactSample>, val available: Boolean, val chatCount: Long? = null,
        private val sizeRows: List<TidySize>? = null, val failure: String? = null) {
        fun sizes(track: LearningTrack) = TidySizePage(sizeRows ?: rows.map { TidySize.of(it.sent, track, it.authored) }, available, chatCount, failure)
    }

    fun read(talker: String, track: LearningTrack, limit: Int, reserved: Set<Long>, source: ReplyHistoryQuery,
        fills: FilledReplyEvidence, voiceText: (VoiceSource) -> String?, after: Long = 0, through: Long = Long.MAX_VALUE,
        sizesOnly: Boolean = false, memberLabels: (Set<String>) -> Map<String, String> = { emptyMap() },
        checkActive: () -> Unit = {}): Result {
        require(limit in 1..ManualTidy.MAX_MESSAGES)
        val pageSize = minOf(100, limit)
        val eligible = if (track == LearningTrack.STYLE) "type = 1 AND isSend = 1 AND msgSvrId != 0"
            else "type IN (1, 34) AND (isSend = 0 OR (isSend = 1 AND msgSvrId != 0))"
        val sql = "SELECT msgId, type, isSend, content, talker, createTime, imgPath, msgSvrId FROM message " +
            "WHERE talker = ? AND msgId > ? AND msgId <= ? AND createTime > 0 AND $eligible " +
            "AND (type = 34 OR length(trim(content)) > 0) ORDER BY msgId DESC LIMIT $pageSize"
        val seen = hashSetOf<Long>()
        val rows = mutableListOf<ContactSample>()
        val sizes = if (sizesOnly) mutableListOf<TidySize>() else null
        val labels = linkedMapOf<String, String>()
        val checkedNames = hashSetOf<String>()
        fun result(ok: Boolean) = Result(rows, ok, sizeRows = sizes)
        var upper = through
        while (seen.size < limit && upper > after) {
            checkActive()
            val page = try { source.query(sql, arrayOf(talker, after.toString(), upper.toString())) }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    return result(false).copy(failure = ChatHistoryUnavailable.PERMISSION.takeIf { ChatHistoryUnavailable.denied(e) })
                }
            if (page.isEmpty()) break
            if (page.any { it.talker != talker || it.messageId <= after || it.messageId > upper }) return result(false)
            val names = page.mapNotNull { it.speaker().takeIf { speaker -> speaker != "对方（群成员未知）" } }.toSet()
            val unresolved = names - checkedNames
            checkedNames += unresolved
            labels.putAll(memberLabels(unresolved))
            for (row in samples(talker, track, page, reserved, fills, voiceText, labels)) {
                if (!seen.add(row.sent.id)) continue
                if (sizes != null) sizes += TidySize.of(row.sent, track, row.authored) else rows += row
                if (seen.size == limit) break
            }
            if (page.size < pageSize) break
            upper = page.minOf { it.messageId } - 1
        }
        return result(true)
    }

    fun samples(talker: String, track: LearningTrack, records: List<MessageMetadata>, reserved: Set<Long>,
        fills: FilledReplyEvidence, voiceText: (VoiceSource) -> String?,
        memberLabels: Map<String, String> = emptyMap()): List<ContactSample> {
        val matches = fills.match(talker, 1, records)
        val candidates = records.filter { it.talker == talker && it.messageId !in reserved &&
            (track == LearningTrack.PROFILE || (it.type == 1 && it.isSend == 1)) }.map { message ->
            // The query omits intervening media, so adapter adjacency is unknown.
            ConversationCapture.Row(null, message, speakerLabel = memberLabels[message.speaker()].orEmpty(),
                voiceText = message.voiceSource()?.let(voiceText))
        }
        val authored = candidates.filter { it.message.isSend == 1 }.mapTo(hashSetOf()) { it.message.messageId }
        val encoded = ConversationCapture.encode(talker, "", candidates, 1, authored, filled = matches, textLimit = TidyEstimate.BATCH_CHARS)
        val rows = encoded.objects().mapNotNull { ContactSample.read(it, 1, TidyEstimate.BATCH_CHARS) }
        return if (track == LearningTrack.STYLE) ContactLearning.styleOnlyRows(rows) else rows
    }
}
