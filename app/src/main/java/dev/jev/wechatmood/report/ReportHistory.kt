package dev.jev.wechatmood.report

import dev.jev.wechatmood.hook.MessageMetadata
import dev.jev.wechatmood.group.GroupRoleAccumulator
import dev.jev.wechatmood.group.GroupRoleMap
import dev.jev.wechatmood.reply.ChatHistoryUnavailable
import dev.jev.wechatmood.reply.ReplyHistory
import dev.jev.wechatmood.reply.ReplyMessage
import dev.jev.wechatmood.voice.VoiceSource
import dev.jev.wechatmood.voice.VoiceState
import java.util.concurrent.CancellationException
import java.time.ZoneId

/** The count, upper ID and row reader all belong to the same verified open account. */
internal class ReportHistory(val account: String, val talker: String, val total: Int, private val through: Long,
    private val scan: (String, Array<String>, (MessageMetadata) -> Unit) -> Unit,
    private val transcript: (VoiceSource) -> String?) {

    fun temperature(periods: TemperaturePeriods, checkActive: () -> Unit = {}): TemperatureSnapshot =
        TemperatureHistory(account, talker, total, through, scan).read(periods, checkActive)

    fun read(range: ReportRange, checkActive: () -> Unit = {}): ReportSample {
        val messages = ArrayList<ReplyMessage>()
        val statistics = ReportStatistics.Accumulator(groupChat = talker.endsWith("@chatroom"))
        visitRows(range, checkActive) { row ->
            statistics.addDescending(row.createdAt, row.isSend)
            val message = ReplyHistory.reportMessage(row) ?: return@visitRows
            val text = message.voice?.let(transcript)
            messages.add(if (text == null) message else message.copy(text = text, voiceState = VoiceState.READY))
        }
        messages.reverse()
        return ReportSample(talker, range, total, messages, statistics.finish())
    }

    /** Stream every selected row, including media, from the same verified and bounded snapshot. */
    fun visitRows(range: ReportRange, checkActive: () -> Unit = {}, visit: (MessageMetadata) -> Unit) {
        val selected = range.actual(total)
        var rows = 0
        try {
            checkActive()
            scan(ROWS_SQL, arrayOf(talker, through.toString(), selected.toString())) { row ->
                checkActive()
                check(row.talker == talker && row.messageId <= through)
                rows++
                visit(row)
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { throw ChatHistoryUnavailable.readFailure(e) }
        if (rows != selected) throw ChatHistoryUnavailable("聊天记录已变化，请重新选择范围")
    }

    /** Same verified account, frozen upper ID and raw-row window as reports; never invokes a model. */
    fun groupRoles(range: ReportRange, includeTopics: Boolean = false, zone: ZoneId = ZoneId.systemDefault(),
        checkActive: () -> Unit = {}): GroupRoleMap {
        val statistics = GroupRoleAccumulator(talker, zone, includeTopics)
        val selected = range.actual(total)
        var rows = 0
        try {
            checkActive()
            scan(GROUP_ROWS_SQL, arrayOf(talker, through.toString(), selected.toString())) { row ->
                checkActive()
                check(row.talker == talker && row.messageId <= through)
                rows++
                val text = if (includeTopics) row.voiceSource()?.let(transcript) else null
                statistics.addDescending(row, text)
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { throw ChatHistoryUnavailable.readFailure(e) }
        if (rows != selected) throw ChatHistoryUnavailable("聊天记录已变化，请重新统计")
        return statistics.finish(checkActive).copy(available = total)
    }

    private companion object {
        // Apply LIMIT to chat rows before decoding evidence. Avoid materializing unrelated media payloads.
        const val ROWS_SQL = "SELECT msgId, type, isSend, talker, createTime, msgSvrId, " +
            "CASE WHEN type IN (1, 34, 49, 822083633, 10000, 10002, 268445456, 268445458, 285222674, 889192497, 922746929) THEN content END AS content, " +
            "CASE WHEN type = 34 THEN imgPath END AS imgPath FROM message " +
            "WHERE talker = ? AND msgId <= ? ORDER BY createTime DESC, msgId DESC LIMIT ?"

        // Media rows need their group sender prefix too. Each body is consumed once and then discarded.
        const val GROUP_ROWS_SQL = "SELECT msgId, type, isSend, talker, createTime, msgSvrId, " +
            "CASE WHEN type = 1 THEN content WHEN type IN (49, 822083633) THEN SUBSTR(content, 1, 65666) " +
            "ELSE SUBSTR(content, 1, 132) END AS content, " +
            "CASE WHEN type = 34 THEN imgPath END AS imgPath FROM message " +
            "WHERE talker = ? AND msgId <= ? ORDER BY createTime DESC, msgId DESC LIMIT ?"
    }
}
