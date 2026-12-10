package dev.jev.wechatmood.memory

import dev.jev.wechatmood.hook.MessageMetadata
import dev.jev.wechatmood.reply.FilledReplyEvidence
import dev.jev.wechatmood.reply.ReplyHistoryQuery
import dev.jev.wechatmood.voice.VoiceSource
import java.util.concurrent.CancellationException

internal object TidyHistoryReader {
    data class Result(val rows: List<ContactSample>, val available: Boolean) {
        fun including(other: List<ContactSample>, limit: Int) = if (other.isEmpty()) this else
            copy(rows = (rows + other).distinctBy { it.sent.id }.sortedByDescending { it.sent.id }.take(limit))
    }

    fun read(talker: String, track: LearningTrack, limit: Int, reserved: Set<Long>, source: ReplyHistoryQuery,
        fills: FilledReplyEvidence, voiceText: (VoiceSource) -> String?, after: Long = 0, through: Long = Long.MAX_VALUE,
        checkActive: () -> Unit = {}): Result {
        require(limit in 1..ManualTidy.ALL_HISTORY_LIMIT)
        val pageSize = minOf(100, limit)
        val eligible = if (track == LearningTrack.STYLE) "type = 1 AND isSend = 1 AND msgSvrId != 0"
            else "type IN (1, 34) AND (isSend = 0 OR (isSend = 1 AND msgSvrId != 0))"
        val sql = "SELECT msgId, type, isSend, content, talker, createTime, imgPath, msgSvrId FROM message " +
            "WHERE talker = ? AND msgId > ? AND msgId <= ? AND createTime > 0 AND $eligible " +
            "AND (type = 34 OR length(trim(content)) > 0) ORDER BY msgId DESC LIMIT $pageSize"
        val selected = linkedMapOf<Long, ContactSample>()
        var upper = through
        while (selected.size < limit && upper > after) {
            checkActive()
            val page = try { source.query(sql, arrayOf(talker, after.toString(), upper.toString())) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { return Result(selected.values.toList(), false) }
            if (page.isEmpty()) break
            if (page.any { it.talker != talker || it.messageId <= after || it.messageId > upper }) return Result(selected.values.toList(), false)
            for (row in samples(talker, track, page, reserved, fills, voiceText)) {
                selected.putIfAbsent(row.sent.id, row)
                if (selected.size == limit) break
            }
            if (page.size < pageSize) break
            upper = page.minOf { it.messageId } - 1
        }
        return Result(selected.values.toList(), true)
    }

    fun samples(talker: String, track: LearningTrack, records: List<MessageMetadata>, reserved: Set<Long>,
        fills: FilledReplyEvidence, voiceText: (VoiceSource) -> String?): List<ContactSample> {
        val matches = fills.match(talker, 1, records)
        val candidates = records.filter { it.talker == talker && it.messageId !in reserved &&
            (track == LearningTrack.PROFILE || (it.type == 1 && it.isSend == 1)) }.map { message ->
            // The query omits intervening media, so adapter adjacency is unknown.
            ConversationCapture.Row(null, message, voiceText = message.voiceSource()?.let(voiceText))
        }
        val authored = candidates.filter { it.message.isSend == 1 }.mapTo(hashSetOf()) { it.message.messageId }
        val encoded = ConversationCapture.encode(talker, "", candidates, 1, authored, filled = matches)
        val rows = encoded.objects().mapNotNull { ContactSample.read(it, 1) }
        return if (track == LearningTrack.STYLE) ContactLearning.styleOnlyRows(rows) else rows
    }
}
