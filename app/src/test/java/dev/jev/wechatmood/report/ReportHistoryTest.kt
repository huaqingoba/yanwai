package dev.jev.wechatmood.report

import dev.jev.wechatmood.hook.MessageMetadata
import dev.jev.wechatmood.memory.TidyHistoryReader
import dev.jev.wechatmood.reply.ChatHistoryUnavailable
import dev.jev.wechatmood.reply.ReplyAccountIdentity
import dev.jev.wechatmood.reply.ReplyContext
import dev.jev.wechatmood.reply.ReplyHistoryQuery
import dev.jev.wechatmood.usage.UsageScope
import dev.jev.wechatmood.voice.VoiceSource
import dev.jev.wechatmood.voice.VoiceState
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.StringWriter
import java.lang.reflect.InvocationTargetException
import java.sql.Connection
import java.sql.DriverManager
import java.util.concurrent.CancellationException

/** Exercise the same parameterized count and range SQL as the WCDB cursor. */
internal fun <T> withReportHistory(talker: String, rows: List<MessageMetadata>, transcript: (VoiceSource) -> String? = { null },
    test: (ReportHistory, Connection) -> T): T = DriverManager.getConnection("jdbc:sqlite::memory:").use { db ->
    db.createStatement().use { it.execute("CREATE TABLE message (msgId INTEGER PRIMARY KEY, type INTEGER, isSend INTEGER, " +
        "content TEXT, talker TEXT, createTime INTEGER, imgPath TEXT, msgSvrId INTEGER)") }
    db.prepareStatement("INSERT OR IGNORE INTO message VALUES (?, ?, ?, ?, ?, ?, ?, ?)").use { insert ->
        for (row in rows) {
            insert.setLong(1, row.messageId); insert.setInt(2, row.type); insert.setInt(3, row.isSend)
            insert.setString(4, row.content); insert.setString(5, row.talker); insert.setLong(6, row.createdAt)
            insert.setString(7, row.imagePath); insert.setLong(8, row.serverId); insert.addBatch()
        }
        insert.executeBatch()
    }
    val (total, through) = db.prepareStatement(TidyHistoryReader.CHAT_COUNT_SQL).use { query ->
        query.setString(1, talker)
        query.executeQuery().use { check(it.next()); it.getInt(1) to it.getLong(2) }
    }
    val history = ReportHistory("a".repeat(64), talker, total, through, { sql, args, visit ->
        db.prepareStatement(sql).use { query ->
            args.forEachIndexed { index, arg -> query.setString(index + 1, arg) }
            query.executeQuery().use { result ->
                while (result.next()) visit(MessageMetadata(result.getInt("type"), result.getInt("isSend"),
                    result.getString("content").orEmpty(), result.getString("talker"), result.getLong("msgId"),
                    result.getLong("createTime"), result.getString("imgPath").orEmpty(), result.getLong("msgSvrId")))
            }
        }
    }, transcript)
    test(history, db)
}

class ReportHistoryTest {
    private val talker = "family@chatroom"
    private fun row(id: Long) = MessageMetadata(1, 0, "梅:\n消息$id", talker, id, id / 2)

    @Test fun twelveVisibleRowsResolveOnlyTheirAccountAndReadThreeHundredOrAll() {
        val records = (1L..6100L).map(::row) + row(6101).copy(talker = "other")
        val visible = ReplyContext.collect(talker, records.take(20).takeLast(12))
        val anchor = records[19]
        val account = "a".repeat(64)
        val other = "b".repeat(64)
        fun source(message: MessageMetadata) = ReplyHistoryQuery { _, args ->
            assertArrayEquals(arrayOf(talker, anchor.messageId.toString()), args)
            listOf(message)
        }
        val match = account to source(anchor)
        assertNull(ReplyAccountIdentity.resolve(visible, listOf(match, other to source(anchor))))
        assertEquals(account, ReplyAccountIdentity.resolve(visible, listOf(other to source(anchor.copy(content = "其他账号")), match)))
        withReportHistory(talker, records) { history, db ->
            assertEquals(12, visible.messages.size)
            assertEquals(6100, history.total)
            db.createStatement().use { it.execute("INSERT INTO message VALUES (6102, 1, 1, '后来收到', 'family@chatroom', 0, '', 0)") }
            // Even a backdated new message must stay outside the previewed snapshot.
            for (range in ReportRange.fixed + requireNotNull(ReportRange.custom("5000"))) {
                val size = range.requested ?: 6100
                val sample = history.read(range)
                assertEquals((6101L - size..6100L).toList(), sample.messages.map { it.id })
                assertEquals(history.total, sample.available)
            }
        }
    }

    @Test fun rawWindowCountsMediaAndKeepsQuotesAndExistingVoiceText() {
        val quote = "<msg><appmsg><title>周日见</title><type>57</type></appmsg></msg>"
        val records = listOf(row(1), row(2).copy(type = 34, imagePath = "voice2"), row(3).copy(type = 34),
            row(4).copy(type = 49, content = "梅:\n$quote"), row(5).copy(type = 47, content = "PRIVATE_MEDIA"),
            row(6).copy(createdAt = 0))
        withReportHistory(talker, records, { if (it.fileToken == "voice2") "已有转写" else null }) { history, _ ->
            val sample = history.read(requireNotNull(ReportRange.custom("4")))
            assertEquals(6, sample.available)
            assertEquals(listOf(2L, 3L, 4L), sample.messages.map { it.id })
            assertEquals(listOf(VoiceState.READY, VoiceState.WAITING, VoiceState.NONE), sample.messages.map { it.voiceState })
            assertEquals("已有转写", sample.messages.first().text)
            assertEquals("周日见", sample.messages.last().text)
            val encoded = StringWriter().also(ReportInput(sample, UsageScope.unknown)::writeTo).toString()
            assertFalse(encoded.contains("PRIVATE_MEDIA"))
            assertEquals(3, ReportInput.readFrom(encoded.reader().buffered()).sample.messages.size)
            val truncated = encoded.trimEnd().substringBeforeLast('\n')
            assertThrows(IllegalArgumentException::class.java) { ReportInput.readFrom(truncated.reader().buffered()) }
        }
    }

    @Test fun emptyHistoryPermissionFailureAndChangedSnapshotStayDistinct() {
        val all = ReportRange.fixed.last()
        withReportHistory(talker, emptyList()) { history, _ -> assertTrue(history.read(all).messages.isEmpty()) }
        withReportHistory(talker, listOf(row(1))) { history, db ->
            db.createStatement().use { it.execute("DELETE FROM message") }
            val changed = assertThrows(ChatHistoryUnavailable::class.java) { history.read(all) }
            assertTrue(changed.message.orEmpty().contains("已变化"))
        }
        val denied = ReportHistory("a".repeat(64), talker, 1, 1,
            { _, _, _ -> throw InvocationTargetException(SecurityException()) }, { null })
        assertEquals("需要 root 才能读取完整历史", assertThrows(ChatHistoryUnavailable::class.java) { denied.read(all) }.message)
        assertThrows(CancellationException::class.java) { denied.read(all) { throw CancellationException() } }
    }

    @Test fun legacyAllPageDraftRetainsItsOriginalScopeOnResume() {
        val legacy = JSONObject().put("range", "all").put("available", 0).put("messages", JSONArray())
            .put("talker", talker).put("key", "").put("label", talker)
        val restored = ReportInput.readFrom(legacy.toString().reader().buffered())
        fun roundTrip(input: ReportInput) = ReportInput.readFrom(StringWriter().also(input::writeTo).toString().reader().buffered())
        assertEquals("全部本屏", roundTrip(restored).sample.range.title)
        assertEquals("全部聊天记录", roundTrip(ReportInput(ReportSample(talker, ReportRange.fixed.last(), 0, emptyList()), UsageScope.unknown)).sample.range.title)
    }
}
