package dev.jev.wechatmood.datatools

import dev.jev.wechatmood.hook.ReplyDatabaseHistory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Every entry point moves to IO, including schema discovery and failure paths. */
internal class WeChatDataRepository(private val openSource: () -> WeChatReadSource) {
    companion object {
        fun inWeChat(account: String?) = WeChatDataRepository { ReplyDatabaseHistory.dataToolsSource(account) }
    }

    suspend fun contacts(category: ContactCategory = ContactCategory.ALL, keyword: String = "", offset: Int = 0,
        limit: Int = 50): QueryPage<ContactRecord> = reading { contacts(category, keyword, offset, limit) }

    suspend fun groups(keyword: String = "", offset: Int = 0, limit: Int = 50): QueryPage<GroupRecord> =
        reading { groups(keyword, offset, limit) }

    suspend fun members(chatroomId: String, offset: Int = 0, limit: Int = 50): QueryPage<GroupMember> =
        reading { members(chatroomId, offset, limit) }

    suspend fun activity(days: Int = 7, nowSec: Long = System.currentTimeMillis() / 1000, chatroomId: String? = null,
        offset: Int = 0, limit: Int = 50): QueryPage<GroupActivity> = reading { activity(days, nowSec, chatroomId, offset, limit) }

    suspend fun messages(query: DataQuery): QueryPage<MessageHit> = reading { messages(query) }

    private suspend fun <T> reading(block: WeChatDataReader.() -> QueryPage<T>): QueryPage<T> = withContext(Dispatchers.IO) {
        val active = currentCoroutineContext()
        try {
            active.ensureActive()
            val source = try { openSource() } catch (error: Throwable) {
                WeChatDataLog.failure(WeChatDataLog.SOURCE, error)
                throw error
            }
            WeChatDataReader(source) { active.ensureActive() }.block().also { active.ensureActive() }
        } catch (error: Throwable) {
            val reason = dataFailure(error)
            WeChatDataLog.failure(WeChatDataLog.QUERY, error)
            QueryPage(error = reason)
        }
    }
}

internal class DataSchema(val table: String, names: List<String>) {
    private val columns = names.associateBy { it.lowercase(java.util.Locale.ROOT) }
    val available get() = columns.isNotEmpty()
    fun find(vararg names: String): String? = names.firstNotNullOfOrNull { columns[it.lowercase(java.util.Locale.ROOT)] }
    fun need(vararg names: String): String = find(*names)
        ?: throw DataSourceUnavailable("$table 缺少 ${names.first()} 列，当前微信数据结构暂不支持此查询")
    fun field(name: String, alias: String = name, prefix: String = ""): String =
        (find(name)?.let { prefix + identifier(it) } ?: "NULL") + " AS " + identifier(alias)
}

internal fun identifier(name: String): String = "\"" + name.replace("\"", "\"\"") + "\""
internal fun escapeDataLike(value: String): String = value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
internal fun DataRow.nonblank(column: String): String? = text(column)?.takeIf(String::isNotBlank)

/** Platform-free SQL reader shared by WCDB and the real SQLite JVM fixtures. */
internal class WeChatDataReader(val source: WeChatReadSource, val checkActive: () -> Unit = {}) {
    companion object {
        const val MAX_PAGE = 200
        const val RELATION_NOTE = "联系人分类使用本机 type 标记，未在 8.0.78 真机核对；双向仅为候选，不能证明对方未删除你或仍关注你。"
        const val VOICE_NOTE = "语音只读取微信已有转写缓存；没有缓存时保留 [语音]，不会发起转写。"
    }
    val warnings = linkedSetOf<String>()
    private val schemas = HashMap<String, DataSchema>()

    fun schema(table: String, required: Boolean = false): DataSchema {
        check(table in setOf("rcontact", "chatroom", "message", "VoiceTransText", "chatroom_member", "chatroommember"))
        val result = schemas.getOrPut(table) {
            val names = mutableListOf<String>()
            read("PRAGMA table_info(${identifier(table)})") { it.text("name")?.let(names::add) }
            DataSchema(table, names)
        }
        if (required && !result.available) throw DataSourceUnavailable("微信数据源缺少 $table 表，请打开聊天或联系人页后再试")
        return result
    }

    fun read(sql: String, args: List<String> = emptyList(), visit: (DataRow) -> Unit) {
        checkActive()
        source.ensureCurrent()
        source.query(sql, args.toTypedArray()) { row -> checkActive(); visit(row) }
        source.ensureCurrent()
        checkActive()
    }

    fun count(fromAndWhere: String, args: List<String>): Long {
        var count: Long? = null
        read("SELECT COUNT(*) AS total $fromAndWhere", args) { count = it.number("total") }
        return count ?: throw DataSourceUnavailable("微信数据统计结果不可用，请重试")
    }

    fun pageSize(limit: Int, offset: Int): Int {
        require(limit > 0 && offset in 0..Int.MAX_VALUE - MAX_PAGE) { "分页范围无效" }
        if (limit > MAX_PAGE) warnings += "每页最多 $MAX_PAGE 条，请翻页或导出全部结果。"
        return limit.coerceAtMost(MAX_PAGE)
    }

    fun keyword(value: String) {
        require(value.length <= 256 && '\u0000' !in value) { "关键词最多 256 字，不能包含空字符" }
    }

    fun talker(value: String, group: Boolean = false) {
        require(value.isNotBlank() && value.length <= 256 && value.none(Char::isISOControl) &&
            (!group || value.endsWith("@chatroom"))) { if (group) "请输入以 @chatroom 结尾的完整群 ID" else "会话 ID 无效" }
    }

    fun <T> page(total: Long, items: List<T>, offset: Int, limit: Int, snapshot: DataSnapshot? = null): QueryPage<T> {
        if (items.size < minOf(limit.toLong(), (total - offset).coerceAtLeast(0)).toInt())
            throw DataSourceUnavailable("数据在读取期间发生变化，请重新查询")
        val more = offset.toLong() + items.size < total
        return QueryPage(total, items, more, if (more) offset + items.size else null, offset,
            warnings = warnings.toList(), snapshot = snapshot)
    }

    fun snapshot(previous: DataSnapshot? = null): DataSnapshot {
        val table = schema("message", true)
        if (previous != null) {
            require(previous.accountScope == source.accountScope && previous.throughMsgId >= 0 && previous.timeDivisor in setOf(1L, 1000L)) {
                "查询账号或分页快照无效，请重新查询"
            }
            if (previous.timeDivisor == 1000L) warnings += "宿主时间戳探测为毫秒；本页日期与导出均已换算为秒。"
            return previous
        }
        var through = 0L
        var latest = 0L
        read("SELECT MAX(${identifier(table.need("msgId"))}) AS throughId, MAX(${identifier(table.need("createTime"))}) AS latest FROM message") {
            through = it.number("throughId") ?: 0
            latest = it.number("latest") ?: 0
        }
        val divisor = if (latest >= 100_000_000_000L) 1000L else 1L
        if (divisor == 1000L) warnings += "宿主时间戳探测为毫秒；本页日期与导出均已换算为秒。"
        return DataSnapshot(source.accountScope, through, divisor)
    }

    fun storedTime(seconds: Long, snapshot: DataSnapshot): Long = Math.multiplyExact(seconds, snapshot.timeDivisor)
}
