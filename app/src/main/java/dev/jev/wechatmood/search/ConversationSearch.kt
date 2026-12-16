package dev.jev.wechatmood.search

import dev.jev.wechatmood.core.AnalysisCacheKey
import dev.jev.wechatmood.hook.MessageMetadata
import dev.jev.wechatmood.reply.ChatHistoryUnavailable
import dev.jev.wechatmood.reply.ReplyHistoryAnchor
import dev.jev.wechatmood.reply.ReplyHistoryQuery
import dev.jev.wechatmood.reply.ReplyMessage
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.CancellationException

internal data class SearchScope(val account: String, val talker: String) {
    init { require(account.matches(Regex("[0-9a-f]{64}")) && talker.isNotBlank() && talker.length <= 256) }
}

internal enum class SearchSender(val label: String) { ALL("全部发言人"), SELF("我"), OTHER("对方 / 群成员") }
internal enum class SearchMode { KEYWORDS, QUESTION }

/** Inclusive local dates become a half-open interval, including on DST transition days. */
internal data class SearchDates(val from: Long, val before: Long) {
    init { require(from > 0 && before > from) { "结束日期不能早于起始日期" } }
    companion object {
        fun of(first: LocalDate?, last: LocalDate, zone: ZoneId = ZoneId.systemDefault()) = SearchDates(
            first?.atStartOfDay(zone)?.toInstant()?.toEpochMilli()?.coerceAtLeast(1) ?: 1,
            last.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli())
    }
}

internal data class SearchRequest(val scope: SearchScope, val text: String, val dates: SearchDates,
    val sender: SearchSender = SearchSender.ALL, val member: String = "", val mode: SearchMode = SearchMode.KEYWORDS) {
    val terms = SearchTerms.of(text, mode)
    init {
        require(text.isNotBlank() && text.length <= 256) { "请输入 1–256 字的关键词或问题" }
        require(member.length <= 128 && member.none { it.isWhitespace() || it == ':' }) { "请填写完整群成员微信 ID" }
        require(member.isEmpty() || scope.talker.endsWith("@chatroom") && sender != SearchSender.SELF)
        require(terms.isNotEmpty()) { "未找到可搜索的词，请换成店名、地址等关键词" }
    }
    internal fun key(through: Long) = AnalysisCacheKey.digest("chat-search-v1", scope.account, scope.talker,
        text, dates.from.toString(), dates.before.toString(), sender.name, member, mode.name, through.toString())
}

/** No tokenizer dependency or persistent index. Keyword mode always keeps complete Chinese phrases. */
internal object SearchTerms {
    private val separators = Regex("[\\s，。！？、；：,.!?;:]+")
    private val questionNoise = Regex("叫什么名字|叫什么|是什么|在哪里|在哪儿|什么时候|多少号|哪一天|有没有|" +
        "还记得|告诉我|帮我找|提到的|推荐的|说过的|说的|上一次|上次|之前|那一家|那家|那个|那间|她|他|你|我|请问|吗|呢|呀|啊|的")
    fun of(text: String, mode: SearchMode): List<String> {
        require(text.length <= 256) { "关键词或问题最多 256 字" }
        if (mode == SearchMode.KEYWORDS) {
            val words = text.trim().split(separators).filter(String::isNotEmpty).distinct()
            require(words.size <= 8 && words.all { it.length <= 64 }) { "最多 8 个关键词，每个不超过 64 字" }
            return words
        }
        val nouns = questionNoise.replace(text, " ").split(separators).filter(String::isNotBlank)
        val terms = linkedSetOf<String>()
        nouns.forEach { word ->
            if (word.length <= 64) terms += word
            // CJK bigrams are a local recall aid, not a claim of semantic understanding.
            if (word.all { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN })
                word.windowed(2).forEach { terms += it }
        }
        if ("店" in text || "餐厅" in text) terms += listOf("店", "餐厅", "咖啡", "饭馆", "餐馆")
        return terms.take(16)
    }
}

internal data class SearchHit(val scope: SearchScope, val message: ReplyMessage, val anchor: ReplyHistoryAnchor)
internal data class SearchCursor(val requestKey: String, val time: Long, val id: Long)
internal data class SearchPage(val request: SearchRequest, val hits: List<SearchHit>, val next: SearchCursor?)
internal data class SearchOriginal(val selected: SearchHit, val messages: List<SearchHit>)

/** One verified handle and frozen upper ID per dialog. Every read rechecks the exact visible anchor. */
internal class ConversationSearchReader(val scope: SearchScope, private val through: Long,
    private val anchor: ReplyHistoryAnchor, private val query: ReplyHistoryQuery) {
    init { require(through >= 0 && anchor.id > 0 && anchor.time > 0) }

    fun search(request: SearchRequest, cursor: SearchCursor? = null, pageSize: Int = 20,
        checkActive: () -> Unit = {}): SearchPage = reading(checkActive) {
        require(request.scope == scope && pageSize in 1..50)
        require(cursor == null || cursor.requestKey == request.key(through) && cursor.id in 1..through &&
            cursor.time >= request.dates.from && cursor.time < request.dates.before) { "搜索条件已变化，请重新搜索" }
        val args = baseArgs(request)
        val filters = StringBuilder(baseWhere())
        when (request.sender) {
            SearchSender.SELF -> { filters.append(" AND isSend = ?"); args += "1" }
            SearchSender.OTHER -> { filters.append(" AND isSend = ?"); args += "0" }
            else -> Unit
        }
        if (request.member.isNotEmpty()) {
            filters.append(" AND isSend = 0 AND substr(content, 1, instr(content, char(58) || char(10)) - 1) = ?")
            args += request.member
        }
        filters.append(" AND (").append(request.terms.joinToString(
            if (request.mode == SearchMode.KEYWORDS) " AND " else " OR ") { "$BODY LIKE ? ESCAPE '\\'" }).append(")")
        args += request.terms.map { "%${escapeLike(it)}%" }
        if (cursor != null) {
            filters.append(" AND (createTime < ? OR (createTime = ? AND msgId < ?))")
            args += listOf(cursor.time.toString(), cursor.time.toString(), cursor.id.toString())
        }
        val rows = query.query("SELECT $FIELDS FROM message WHERE $filters ORDER BY createTime DESC, msgId DESC LIMIT ${pageSize + 1}", args.toTypedArray())
        checkActive()
        check(rows.size <= pageSize + 1 && rows.distinctBy { it.messageId }.size == rows.size)
        check(rows.zipWithNext().all { (a, b) -> a.createdAt > b.createdAt || a.createdAt == b.createdAt && a.messageId > b.messageId })
        val hits = rows.map { row ->
            check(eligible(row, request) && (request.sender != SearchSender.SELF || row.isSend == 1) &&
                (request.sender != SearchSender.OTHER || row.isSend == 0))
            check(cursor == null || row.createdAt < cursor.time || row.createdAt == cursor.time && row.messageId < cursor.id)
            val hit = hit(row)
            check(request.member.isEmpty() || row.isSend == 0 && hit.message.speaker == request.member)
            val matches = request.terms.map { hit.message.text.contains(it, ignoreCase = true) }
            check(if (request.mode == SearchMode.KEYWORDS) matches.all { it } else matches.any { it })
            hit
        }.take(pageSize)
        SearchPage(request, hits, hits.lastOrNull()?.takeIf { rows.size > pageSize }?.let {
            SearchCursor(request.key(through), it.message.time, it.message.id)
        })
    }

    fun original(request: SearchRequest, selected: SearchHit, checkActive: () -> Unit = {}): SearchOriginal = reading(checkActive) {
        require(request.scope == scope && selected.scope == scope)
        val found = query.query("SELECT $FIELDS FROM message WHERE ${baseWhere()} AND msgId = ? LIMIT 1",
            (baseArgs(request) + selected.message.id.toString()).toTypedArray()).singleOrNull()
        check(found != null && eligible(found, request) && selected.anchor.matches(found) && hit(found) == selected) {
            "原消息已变化或不可用，请重新搜索"
        }
        fun neighbors(before: Boolean): List<SearchHit> {
            checkActive()
            val op = if (before) "<" else ">"
            val order = if (before) "DESC" else "ASC"
            val rows = query.query("SELECT $FIELDS FROM message WHERE ${baseWhere()} AND " +
                "(createTime $op ? OR (createTime = ? AND msgId $op ?)) ORDER BY createTime $order, msgId $order LIMIT 3",
                (baseArgs(request) + listOf(found.createdAt.toString(), found.createdAt.toString(), found.messageId.toString())).toTypedArray())
            check(rows.size <= 3 && rows.all { eligible(it, request) &&
                if (before) it.createdAt < found.createdAt || it.createdAt == found.createdAt && it.messageId < found.messageId
                else it.createdAt > found.createdAt || it.createdAt == found.createdAt && it.messageId > found.messageId })
            return rows.map(::hit)
        }
        val messages = neighbors(true).asReversed() + selected + neighbors(false)
        checkActive()
        SearchOriginal(selected, messages)
    }

    private fun <T> reading(checkActive: () -> Unit, block: () -> T): T {
        try {
            checkActive()
            val current = query.query("SELECT $FIELDS FROM message WHERE talker = ? AND msgId = ? LIMIT 1",
                arrayOf(scope.talker, anchor.id.toString())).singleOrNull()
            if (current == null || current.talker != scope.talker || !anchor.matches(current))
                throw ChatHistoryUnavailable("无法核对原会话，请重新打开搜索")
            checkActive()
            return block()
        } catch (e: CancellationException) { throw e }
        catch (e: IllegalArgumentException) { throw e }
        catch (e: ChatHistoryUnavailable) { throw e }
        catch (e: Exception) { throw ChatHistoryUnavailable.readFailure(e) }
    }
    private fun baseArgs(request: SearchRequest) = mutableListOf(scope.talker, through.toString(),
        request.dates.from.toString(), request.dates.before.toString())
    private fun eligible(row: MessageMetadata, request: SearchRequest) = row.talker == scope.talker && row.type == 1 &&
        row.isSend in 0..1 && row.messageId in 1..through && row.createdAt >= request.dates.from &&
        row.createdAt < request.dates.before && body(row).isNotBlank()
    private fun hit(row: MessageMetadata) = SearchHit(scope, ReplyMessage(row.messageId, row.speaker(), row.createdAt, body(row)), ReplyHistoryAnchor.from(row))
    private fun body(row: MessageMetadata) = if (row.isSend == 0 && row.talker.endsWith("@chatroom")) row.content.substringAfter(":\n") else row.content

    private companion object {
        const val FIELDS = "msgId, type, isSend, content, talker, createTime, imgPath, msgSvrId"
        const val BODY = "CASE WHEN isSend = 0 AND substr(talker, -9) = '@chatroom' AND instr(content, char(58) || char(10)) > 0 " +
            "THEN substr(content, instr(content, char(58) || char(10)) + 2) ELSE content END"
        fun baseWhere() = "talker = ? AND msgId <= ? AND createTime >= ? AND createTime < ? AND msgId > 0 " +
            "AND type = 1 AND isSend IN (0, 1) AND content IS NOT NULL AND length(trim($BODY)) > 0"
        fun escapeLike(text: String) = text.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
    }
}
