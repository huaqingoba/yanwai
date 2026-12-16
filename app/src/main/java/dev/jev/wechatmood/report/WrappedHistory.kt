package dev.jev.wechatmood.report

import dev.jev.wechatmood.hook.MessageEmoji
import dev.jev.wechatmood.hook.MessageMetadata
import dev.jev.wechatmood.memory.FactEvidence
import dev.jev.wechatmood.memory.MemoryFact
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.util.TreeMap

/** A whole calendar year, or all retained history. Boundaries are frozen in the chosen local zone. */
internal data class WrappedTimeRange(val year: Int?, val zone: ZoneId = ZoneId.systemDefault()) {
    val startAt: Long? get() = year?.let { LocalDate.of(it, 1, 1).atStartOfDay(zone).toInstant().toEpochMilli() }
    val endAt: Long? get() = year?.let { LocalDate.of(it + 1, 1, 1).atStartOfDay(zone).toInstant().toEpochMilli() }
    val label get() = year?.let { "$it 年" } ?: "全部保留历史"
    fun contains(time: Long) = year == null || time >= requireNotNull(startAt) && time < requireNotNull(endAt)
}

internal data class WrappedContact(val talker: String, val label: String)
internal data class WrappedHistoryBounds(val total: Int, val through: Long, val firstAt: Long?, val lastAt: Long?,
    val yearCounts: Map<Int, Int> = emptyMap())
internal data class WrappedContactList(val account: String, val contacts: List<WrappedContact>)

internal data class WrappedTopicCandidate(val topic: String, val sourceId: Long, val time: Long, val speaker: String)

/** Only confirmed profile facts contribute a topic; the matching source row is checked against the chat scan. */
internal object WrappedTopics {
    fun candidates(facts: List<MemoryFact>, range: WrappedTimeRange): List<WrappedTopicCandidate> =
        facts.asSequence().filter { it.topic.isNotBlank() }
            .flatMap { fact -> FactEvidence.recorded(fact).asSequence().map { fact.topic to it } }
            .filter { (topic, source) -> topic.isNotBlank() && source.id > 0 && source.time > 0 && range.contains(source.time) }
            .map { (topic, source) -> WrappedTopicCandidate(topic, source.id, source.time, source.speaker) }
            .distinctBy { it.sourceId to it.topic }
            .sortedWith(compareBy<WrappedTopicCandidate>({ it.time }, { it.sourceId }, { it.topic }))
            .toList()
}

internal data class WrappedRawMessage(val time: Long, val speaker: String, val text: String)
internal data class WrappedTopic(val topic: String, val time: Long, val speaker: String, val sourceId: Long, val quote: String?)
internal data class WrappedEmoji(val value: String, val count: Int, val quote: String?)
internal data class WrappedSnapshot(val range: WrappedTimeRange, val totalAvailable: Int,
    val statistics: ReportStatistics, val monthly: List<Pair<YearMonth, Int>>, val mostUsedEmoji: WrappedEmoji?,
    val firstTopic: WrappedTopic?, val latestMessage: WrappedRawMessage?, val includeOriginal: Boolean)

/** Reuses the verified report statistics accumulator while reading every row in the chosen period. */
internal class WrappedHistory(val talker: String, val available: Int, private val through: Long,
    private val countRange: (WrappedTimeRange) -> Int,
    private val scan: (WrappedTimeRange, (MessageMetadata) -> Unit) -> Unit) {

    fun read(range: WrappedTimeRange, candidates: List<WrappedTopicCandidate> = emptyList(), includeOriginal: Boolean = false,
        checkActive: () -> Unit = {}): WrappedSnapshot {
        val expected = countRange(range)
        val statistics = ReportStatistics.Accumulator(range.zone, talker.endsWith("@chatroom"))
        val monthly = TreeMap<YearMonth, Int>()
        val emojiCounts = mutableMapOf<String, Int>()
        var emojiSample: WrappedRawMessage? = null
        var topCount = 0
        var topValue: String? = null
        var newest: WrappedRawMessage? = null
        val candidateById = candidates.groupBy { it.sourceId }
        val matchedTopics = mutableListOf<WrappedTopic>()
        var rows = 0
        checkActive()
        scan(range) { row ->
            checkActive()
            check(row.talker == talker && row.messageId in 1..through && range.contains(row.createdAt)) {
                "年度统计记录不属于本次联系人或时间范围"
            }
            rows++
            statistics.addDescending(row.createdAt, row.isSend)
            if (row.createdAt > 0) {
                val local = Instant.ofEpochMilli(row.createdAt).atZone(range.zone)
                val month = YearMonth.from(local)
                monthly[month] = (monthly[month] ?: 0) + 1
                if (newest == null) newest = WrappedRawMessage(row.createdAt, row.speaker(), "")
            }
            candidateById[row.messageId].orEmpty().firstOrNull { it.time == row.createdAt }?.let { candidate ->
                matchedTopics += WrappedTopic(candidate.topic, candidate.time, candidate.speaker, candidate.sourceId,
                    if (includeOriginal && row.type == 1) row.plainText()?.take(MAX_QUOTE_CHARS) else null)
            }
            if (row.type == 1) {
                val text = row.plainText().orEmpty()
                val tokens = MessageEmoji.extract(text)
                for (token in tokens) {
                    val count = (emojiCounts[token] ?: 0) + 1
                    emojiCounts[token] = count
                    val winsTie = count == topCount && (topValue == null || token < topValue!!)
                    if (count > topCount || winsTie) {
                        topCount = count
                        topValue = token
                        emojiSample = if (includeOriginal) WrappedRawMessage(row.createdAt, row.speaker(), text.take(MAX_QUOTE_CHARS)) else null
                    }
                }
            }
        }
        if (rows != expected) throw IllegalStateException("聊天记录已变化，请重新选择联系人和时间范围")
        val stats = statistics.finish()
        val months = if (range.year != null) {
            (1..12).map { month -> YearMonth.of(range.year, month) to (monthly[YearMonth.of(range.year, month)] ?: 0) }
        } else monthly.entries.map { it.key to it.value }
        val topic = matchedTopics.minWithOrNull(compareBy<WrappedTopic>({ it.time }, { it.sourceId }, { it.topic }))
        val top = topValue?.let { WrappedEmoji(it, emojiCounts.getValue(it), emojiSample?.text?.takeIf(String::isNotBlank)) }
        return WrappedSnapshot(range, available, stats, months, top, topic, newest, includeOriginal)
    }

    companion object { const val MAX_QUOTE_CHARS = 240 }
}
