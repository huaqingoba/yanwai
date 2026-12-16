package dev.jev.wechatmood.timeline

import dev.jev.wechatmood.core.AnalysisCacheKey
import dev.jev.wechatmood.hook.MessageMetadata
import dev.jev.wechatmood.memory.FactEvidence
import dev.jev.wechatmood.memory.FactEvidenceSource
import dev.jev.wechatmood.memory.MemoryFact
import dev.jev.wechatmood.memory.MemoryTurn
import dev.jev.wechatmood.report.ReportHistory
import dev.jev.wechatmood.report.ReportRange

internal data class TimelineScope(val account: String, val talker: String) {
    init {
        require(account.matches(Regex("[0-9a-f]{64}")))
        require(talker.matches(Regex("[A-Za-z0-9_@.\\-]{1,256}")))
    }
    val key: String get() = AnalysisCacheKey.digest("memory-timeline-v1", account, talker)
    fun eventId(kind: String) = AnalysisCacheKey.digest(key, kind)
}

/** Only excerpts and typed media labels; never XML, file paths or guessed media contents. */
internal data class TimelineEvidence(val id: Long, val time: Long, val speaker: String, val excerpt: String)

internal data class TimelineEvent(val id: String, val title: String, val kind: String, val count: Int,
    val evidence: List<TimelineEvidence>, val sensitive: Boolean, val note: String) {
    val at: Long get() = evidence.first().time
}

internal data class TimelineSnapshot(val scope: TimelineScope, val total: Int, val readable: Int,
    val firstAt: Long?, val lastAt: Long?, val events: List<TimelineEvent>)

/** Detection is local. The optional model has no authority to add events, dates or citations. */
internal object MemoryTimeline {
    const val SCOPE_NOTICE = "在当前可读历史中最早发现"
    private val order = compareBy<TimelineEvidence>({ it.time }, { it.id })
    private val topics = linkedMapOf(
        "旅行" to Regex("旅行|旅游|出游|露营|爬山|度假"),
        "美食" to Regex("吃饭|火锅|奶茶|咖啡|烧烤|做饭|美食"),
        "音乐" to Regex("音乐|听歌|演唱会|乐队|唱歌"),
        "电影" to Regex("电影|电影院|观影"),
        "运动" to Regex("运动|跑步|健身|游泳|羽毛球|篮球|骑行"),
        "工作" to Regex("工作|加班|同事|上班|下班"),
        "学习" to Regex("学习|考试|上课|作业|论文"),
        "生日" to Regex("生日|诞辰"),
    )
    private val invitation = Regex("(?:我们|咱们|一起|和你|跟你|约你).{0,18}(?:见面|吃饭|喝咖啡|看电影|出去玩|旅行|旅游|爬山|看展|逛街|散步)|" +
        "(?:见面|约饭|约个饭).{0,12}(?:吗|吧|怎么样|好不好)")
    private val experience = Regex("(?:上次|那次|昨天|今天|刚刚|还记得).{0,12}(?:我们|咱们|和你|跟你|一起).{0,20}(?:去|吃|看|玩|旅行|拍)|" +
        "(?:我们|咱们|和你|跟你|一起).{0,20}(?:去过|吃过|看过|玩过|拍过|旅行过)")
    private val negativeInvitation = Regex("不见面|不约|不去了|取消|拒绝")
    private val hypothetical = Regex("如果|假如|要不要|希望|下次|下周|周末|明天|以后|还没|没有|没去过|没一起")
    private val privateTopic = Regex("生日|前任|前男友|前女友|分手|性行为|性生活|怀孕|流产|病史|诊断|抑郁|身份证|银行卡|住址|家庭地址")
    private val absoluteFirst = Regex("第一次|首次|初次|首度|最早|最初|第一回|first", RegexOption.IGNORE_CASE)

    fun sensitive(text: String) = privateTopic.containsMatchIn(text) || MemoryTurn.sensitiveText(text)
    fun validTitle(text: String) = text.isNotBlank() && text.codePointCount(0, text.length) <= 24 &&
        text.none { it.isISOControl() } && !absoluteFirst.containsMatchIn(text)

    fun read(history: ReportHistory, facts: List<MemoryFact>, checkActive: () -> Unit = {}): TimelineSnapshot {
        val accumulator = Accumulator(TimelineScope(history.account, history.talker), facts)
        history.visitRows(ReportRange.fixed.last(), checkActive, accumulator::add)
        checkActive()
        return accumulator.finish(history.total)
    }

    private data class FactSource(val fact: MemoryFact, val source: FactEvidenceSource)

    private class Bucket(val scope: TimelineScope, val kind: String, val title: String, val note: String) {
        private val ids = hashSetOf<Long>()
        private var first: TimelineEvidence? = null
        private var last: TimelineEvidence? = null
        private var sensitive = false
        fun add(evidence: TimelineEvidence, sensitiveSource: Boolean) {
            if (!ids.add(evidence.id)) return
            if (first == null || order.compare(evidence, first) < 0) first = evidence
            if (last == null || order.compare(evidence, last) > 0) last = evidence
            sensitive = sensitive || sensitiveSource
        }
        fun event() = TimelineEvent(scope.eventId(kind),
            if (kind.startsWith("topic:") && ids.size > 1) "反复聊到${title.removePrefix("聊到")}" else title, kind, ids.size,
            listOfNotNull(first, last).distinctBy { it.id }, sensitive, note)
    }

    private class Accumulator(private val scope: TimelineScope, facts: List<MemoryFact>) {
        private val factSources = facts.flatMap { fact -> FactEvidence.recorded(fact).map { FactSource(fact, it) } }
            .groupBy { it.source.id }
        private val buckets = linkedMapOf<String, Bucket>()
        private var readable = 0
        private var firstAt: Long? = null
        private var lastAt: Long? = null
        private var earliest: TimelineEvidence? = null
        private var earliestSensitive = false

        fun add(row: MessageMetadata) {
            check(row.talker == scope.talker)
            if (row.messageId <= 0 || row.createdAt <= 0 || row.isSend !in 0..1) return
            // System notices and undecoded payloads are not relationship events.
            val text = row.plainText()
            val media = when (row.type) {
                34 -> "语音（未读取内容）"
                3 -> "图片（未读取内容）"
                43, 62 -> "视频（未读取内容）"
                47 -> "表情（未读取内容）"
                else -> null
            }
            if (text == null && media == null) return
            readable++
            firstAt = minOf(firstAt ?: row.createdAt, row.createdAt)
            lastAt = maxOf(lastAt ?: row.createdAt, row.createdAt)
            val speaker = if (row.isSend == 0 && scope.talker.endsWith("@chatroom")) "群成员 · ${row.speaker()}" else row.speaker()
            val original = text ?: requireNotNull(media)
            val evidence = TimelineEvidence(row.messageId, row.createdAt, speaker, excerpt(original))
            val isSensitive = sensitive(original)
            if (earliest == null || order.compare(evidence, earliest) < 0) {
                earliest = evidence
                earliestSensitive = isSensitive
            }
            fun record(key: String, title: String, note: String, privateSource: Boolean = isSensitive) =
                buckets.getOrPut(key) { Bucket(scope, key, title, note) }.add(evidence, privateSource)
            if (media != null) {
                val label = media.substringBefore('（')
                val direction = if (row.isSend == 1) "我发出" else "收到"
                record("media:$label:${row.isSend}", "$direction$label", "只核对媒体类型、发言人和消息时间，不推测内容。")
            }
            // Only direct text can establish a topic; quoted messages and media never supply guessed text.
            if (text == null || row.type != 1) return
            for ((topic, matcher) in topics) if (matcher.containsMatchIn(text)) {
                record("topic:$topic", "聊到$topic", "按明确关键词匹配；同一消息只计一次。")
            }
            if (invitation.containsMatchIn(text) && !negativeInvitation.containsMatchIn(text))
                record("invitation", "见面邀约的提及", "这是邀约原话，不表示已确认约定或已经见面。")
            if (experience.containsMatchIn(text) && !hypothetical.containsMatchIn(text))
                record("experience", "共同经历的提及", "记录原话中的共同经历表述；消息时间不等于经历发生日期。")
            for ((fact, source) in factSources[row.messageId].orEmpty()) {
                if (source.time != row.createdAt || source.speaker != speaker || source.quote.isBlank() ||
                    !text.contains(source.quote.trim())) continue
                val label = fact.topic.trim().takeIf(::validTitle) ?: "档案话题"
                record("fact:${fact.key}", label, "档案线索：仅用 ID、时间、发言人及摘录与本次原文核对一致的证据；不代表当前状态或该主题的全部提及。",
                    isSensitive || sensitive(fact.topic + fact.text))
            }
        }

        fun finish(total: Int): TimelineSnapshot {
            earliest?.let { evidence -> buckets.getOrPut("first-readable") {
                Bucket(scope, "first-readable", "本次核对范围里的最早可读消息",
                    "仅表示当前可读历史中的范围内位置，不是绝对第一次。")
            }.add(evidence, earliestSensitive) }
            return TimelineSnapshot(scope, total, readable, firstAt, lastAt,
                buckets.values.map(Bucket::event).sortedWith(compareBy({ it.at }, { it.evidence.first().id }, { it.id })))
        }
    }

    private fun excerpt(text: String): String {
        val points = text.codePointCount(0, text.length)
        return if (points <= 160) text else text.substring(0, text.offsetByCodePoints(0, 160)) + "…"
    }
}

internal enum class TimelineVisibility { VISIBLE, HIDDEN, DELETED }

/** Only opaque decisions are persisted. Stable IDs keep deleted cards suppressed after a rescan. */
internal object TimelineChoices {
    fun visibility(scope: TimelineScope, event: TimelineEvent, saved: Map<String, String>): TimelineVisibility {
        require(event.id == scope.eventId(event.kind))
        return saved[event.id]?.let { runCatching { TimelineVisibility.valueOf(it) }
            .getOrElse { TimelineVisibility.HIDDEN } }
            ?: if (event.sensitive) TimelineVisibility.HIDDEN else TimelineVisibility.VISIBLE
    }
}
