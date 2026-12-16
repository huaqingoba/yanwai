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
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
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
    test(reportHistory(db, talker, transcript), db)
}

private fun reportHistory(db: Connection, talker: String, transcript: (VoiceSource) -> String? = { null }): ReportHistory {
    val (total, through) = db.prepareStatement(TidyHistoryReader.CHAT_COUNT_SQL).use { query ->
        query.setString(1, talker)
        query.executeQuery().use { check(it.next()); it.getInt(1) to it.getLong(2) }
    }
    return ReportHistory("a".repeat(64), talker, total, through, { sql, args, visit ->
        db.prepareStatement(sql).use { query ->
            args.forEachIndexed { index, arg -> query.setString(index + 1, arg) }
            query.executeQuery().use { result ->
                while (result.next()) visit(MessageMetadata(result.getInt("type"), result.getInt("isSend"),
                    result.getString("content").orEmpty(), result.getString("talker"), result.getLong("msgId"),
                    result.getLong("createTime"), result.getString("imgPath").orEmpty(), result.getLong("msgSvrId")))
            }
        }
    }, transcript)
}

class ReportHistoryTest {
    @get:Rule val temp = TemporaryFolder()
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

    @Test fun readOnlyDatabaseReopenKeepsUnseenHistoryAcrossReportSessions() {
        val file = java.io.File(temp.root, "EnMicroMsg.db")
        val total = 12_037
        withReportHistory(talker, (1L..total.toLong()).map(::row) + row(total + 1L).copy(talker = "other")) { _, db ->
            db.prepareStatement("VACUUM INTO ?").use {
                it.setString(1, file.absolutePath)
                it.execute()
            }
        }
        val original = file.readBytes()
        repeat(2) {
            DriverManager.getConnection("jdbc:sqlite:file:${file.absolutePath}?mode=ro").use { db ->
                // Recreate only the reader: no visible-page rows or second message cache are supplied.
                val history = reportHistory(db, talker)
                assertEquals(total, history.total)
                assertEquals((total - 299L..total.toLong()).toList(),
                    history.read(ReportRange.fixed.single { it.requested == 300 }).messages.map { it.id })
                val all = history.read(ReportRange.fixed.last())
                assertEquals((1L..total.toLong()).toList(), all.messages.map { it.id })
                assertEquals(total, all.available)
            }
        }
        assertArrayEquals(original, file.readBytes())
    }

    @Test fun recentDatabaseWindowUsesTimeBeforeSparseMessageIds() {
        val records = listOf(row(3).copy(createdAt = 900), row(70).copy(createdAt = 100),
            row(500).copy(createdAt = 500), row(800).copy(createdAt = 500), row(900).copy(talker = "other", createdAt = 1000))
        withReportHistory(talker, records) { history, _ ->
            assertEquals(listOf(500L, 800L, 3L), history.read(requireNotNull(ReportRange.custom("3"))).messages.map { it.id })
            assertEquals(listOf(70L, 500L, 800L, 3L), history.read(ReportRange.fixed.last()).messages.map { it.id })
        }
    }

    @Test fun groupRoleScanUsesTheVerifiedSnapshotAndKeepsRepliesConservative() {
        val quote = "<msg><appmsg><title>周末聚餐</title><type>57</type><refermsg><type>1</type>" +
            "<content>今晚去哪儿吃饭？</content><displayname>陈</displayname><svrid>104</svrid></refermsg></appmsg></msg>"
        val share = "<msg><appmsg><title>文件</title><type>5</type></appmsg></msg>"
        val rows = listOf(
            row(6).copy(content = "林:\n项目上线", createdAt = 4_000_000),
            row(5).copy(content = "周:\n$quote", createdAt = 3_900_000, type = 49, serverId = 105),
            row(4).copy(content = "陈:\n$share", createdAt = 3_800_000, type = 49, serverId = 104),
            row(3).copy(content = "林:\n周末去聚餐", createdAt = 700_000),
            row(2).copy(content = "周:\n我可以", createdAt = 600_000),
            row(1).copy(content = "戴:\n好", createdAt = 500_000),
        )
        withReportHistory(talker, rows) { history, db ->
            val roles = history.groupRoles(requireNotNull(ReportRange.custom("6")), includeTopics = true,
                zone = java.time.ZoneId.of("UTC"))
            assertEquals(6, roles.rows)
            assertEquals(6, roles.messages)
            assertEquals(1, roles.members.single { it.speaker == "群成员 · 周" }.quotedReplies)
            assertEquals(1, roles.members.single { it.speaker == "群成员 · 陈" }.starts)
            assertTrue(roles.toString().isNotEmpty())

            db.createStatement().use { it.execute("DELETE FROM message WHERE msgId = 1") }
            val changed = assertThrows(ChatHistoryUnavailable::class.java) {
                history.groupRoles(ReportRange.fixed.last())
            }
            assertTrue(changed.message.orEmpty().contains("已变化"))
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
