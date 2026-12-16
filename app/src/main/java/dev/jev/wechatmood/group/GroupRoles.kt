package dev.jev.wechatmood.group

import dev.jev.wechatmood.hook.MessageMetadata
import dev.jev.wechatmood.report.ReportStatistics
import java.time.Instant
import java.time.ZoneId

internal data class GroupRoleMember(
    val speaker: String, val messages: Int, val starts: Int, val quotedReplies: Int,
    val adjacentReplies: Int, val relays: Int, val hourly: List<Int>, val topics: Map<String, Int>,
) {
    val replies get() = quotedReplies + adjacentReplies
}

/** Direction is responder -> recipient. Adjacency is a clue, never a verified reply chain. */
internal data class GroupRoleLink(val from: String, val to: String, val quoted: Int, val adjacent: Int)

internal data class GroupRoleMap(
    val zone: ZoneId, val available: Int, val rows: Int, val messages: Int, val unknownMessages: Int, val invalidTimes: Int,
    val firstAt: Long?, val lastAt: Long?, val unresolvedQuotes: Int, val includesTopics: Boolean,
    val members: List<GroupRoleMember>, val links: List<GroupRoleLink>,
)

/** Streaming local counters. Only IDs, attribution and times survive a row; no message bodies are kept. */
internal class GroupRoleAccumulator(private val talker: String, private val zone: ZoneId = ZoneId.systemDefault(),
    private val includeTopics: Boolean = false) {
    init { require(isGroup(talker)) { "群聊分工图仅支持群聊" } }

    private class Counts {
        var messages = 0; var starts = 0; var quoted = 0; var adjacent = 0; var relays = 0
        val hourly = IntArray(24)
        val topics = linkedMapOf<String, Int>()
    }
    private data class Turn(val id: Long, val time: Long, val speaker: String?, val isQuote: Boolean)
    private data class Quote(val turn: Turn, val serverId: Long?)
    private val members = linkedMapOf<String, Counts>()
    private val links = linkedMapOf<Pair<String, String>, IntArray>()
    private val targets = HashMap<Long, Turn?>()
    private val quotes = ArrayList<Quote>()
    private var previous: Turn? = null
    private var rows = 0
    private var messages = 0
    private var unknown = 0
    private var invalidTimes = 0
    private var firstAt: Long? = null
    private var lastAt: Long? = null
    private var finished = false

    fun addDescending(row: MessageMetadata, voiceText: String? = null) {
        check(!finished)
        require(row.talker == talker)
        rows++
        if (row.messageId <= 0 || row.isSend !in 0..1) {
            previous = null
            return
        }
        messages++
        val rawSpeaker = row.speaker()
        val speaker = when {
            row.isSend == 1 -> "我"
            rawSpeaker == "对方（群成员未知）" -> null
            else -> "群成员 · $rawSpeaker"
        }
        val counts = speaker?.let { members.getOrPut(it) { Counts() } }
        if (counts == null) unknown++ else counts.messages++
        val quote = row.quotedMessage()
        val turn = Turn(row.messageId, row.createdAt, speaker, quote != null)
        if (row.serverId > 0) {
            // A duplicate server ID is ambiguous even if the two displayed names happen to match.
            targets[row.serverId] = if (targets.containsKey(row.serverId)) null else turn
        }
        if (quote != null) quotes.add(Quote(turn, quote.serverId?.toLongOrNull()?.takeIf { it > 0 }))
        val relay = GroupRoleSignals.isRelay(row)
        if (relay && counts != null) counts.relays++
        if (includeTopics && counts != null) GroupRoleSignals.topics(row, voiceText, relay).forEach {
            counts.topics[it] = (counts.topics[it] ?: 0) + 1
        }
        if (row.createdAt <= 0) {
            invalidTimes++
            previous = null
            return
        }
        firstAt = minOf(firstAt ?: row.createdAt, row.createdAt)
        lastAt = maxOf(lastAt ?: row.createdAt, row.createdAt)
        counts?.hourly?.let { it[Instant.ofEpochMilli(row.createdAt).atZone(zone).hour]++ }
        previous?.let { newer ->
            require(newer.time > turn.time || newer.time == turn.time && newer.id > turn.id) {
                "群聊统计必须按时间、消息 ID 倒序"
            }
            val gap = newer.time - turn.time
            // The oldest selected row has no preceding evidence and cannot establish a start.
            if (gap >= ReportStatistics.CONVERSATION_GAP_MILLIS && newer.speaker != null)
                members.getValue(newer.speaker).starts++
            if (gap <= ADJACENT_REPLY_MILLIS && !newer.isQuote && newer.speaker != null &&
                turn.speaker != null && newer.speaker != turn.speaker) {
                members.getValue(newer.speaker).adjacent++
                link(newer.speaker, turn.speaker)[1]++
            }
        }
        previous = turn
    }

    private fun link(from: String, to: String) = links.getOrPut(from to to) { IntArray(2) }

    fun finish(checkActive: () -> Unit = {}): GroupRoleMap {
        check(!finished)
        finished = true
        var unresolved = 0
        for ((reply, serverId) in quotes) {
            checkActive()
            val target = serverId?.let(targets::get)
            if (serverId == null || target == null || reply.speaker == null || target.speaker == null ||
                reply.time <= 0 || target.time <= 0 || target.time > reply.time ||
                target.time == reply.time && target.id >= reply.id) {
                unresolved++
            } else if (reply.speaker != target.speaker) {
                members.getValue(reply.speaker).quoted++
                link(reply.speaker, target.speaker)[0]++
            }
        }
        return GroupRoleMap(zone, 0, rows, messages, unknown, invalidTimes, firstAt, lastAt, unresolved, includeTopics,
            members.map { (speaker, c) -> GroupRoleMember(speaker, c.messages, c.starts, c.quoted, c.adjacent,
                c.relays, c.hourly.toList(), c.topics.toMap()) }
                .sortedWith(compareByDescending<GroupRoleMember> { it.messages }.thenBy { it.speaker }),
            links.map { (pair, c) -> GroupRoleLink(pair.first, pair.second, c[0], c[1]) }
                .sortedWith(compareByDescending<GroupRoleLink> { it.quoted }.thenByDescending { it.adjacent }
                    .thenBy { it.from }.thenBy { it.to }))
    }

    companion object {
        const val ADJACENT_REPLY_MILLIS = 5 * 60 * 1000L
        fun isGroup(talker: String) = talker.length > "@chatroom".length && talker.endsWith("@chatroom")
    }
}
