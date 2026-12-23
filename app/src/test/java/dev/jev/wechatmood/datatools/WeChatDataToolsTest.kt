package dev.jev.wechatmood.datatools

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.sql.Connection
import java.sql.DriverManager

private class DataFixture(private val db: Connection) : WeChatReadSource {
    override val accountScope = "a".repeat(64)
    val transcripts = mutableMapOf<Long, String>()
    override fun ensureCurrent() = Unit
    override fun query(sql: String, selectionArgs: Array<String>, visit: (DataRow) -> Unit) {
        db.prepareStatement(sql).use { statement ->
            selectionArgs.forEachIndexed { index, value -> statement.setString(index + 1, value) }
            statement.executeQuery().use { result ->
                val columns = result.metaData
                while (result.next()) visit(DataRow { requested ->
                    (1..columns.columnCount).firstOrNull {
                        columns.getColumnLabel(it).equals(requested, ignoreCase = true)
                    }?.let(result::getString)
                })
            }
        }
    }
    override fun transcript(voice: dev.jev.wechatmood.voice.VoiceSource) = transcripts[voice.id]
}

private fun <T> withDataFixture(block: (DataFixture) -> T): T = DriverManager.getConnection("jdbc:sqlite::memory:").use { db ->
    db.createStatement().use { statement ->
        statement.execute("CREATE TABLE rcontact (username TEXT, alias TEXT, nickname TEXT, conRemark TEXT, type INTEGER, verifyFlag INTEGER, deleteFlag INTEGER)")
        statement.execute("CREATE TABLE chatroom (chatroomname TEXT, subject TEXT, memberlist TEXT, displayname TEXT, roomowner TEXT, memberCount INTEGER)")
        statement.execute("CREATE TABLE message (msgId INTEGER PRIMARY KEY, type INTEGER, isSend INTEGER, content TEXT, talker TEXT, createTime INTEGER, imgPath TEXT, msgSvrId INTEGER)")
        statement.execute("CREATE TABLE VoiceTransText (msgId INTEGER, cmsgId TEXT, content TEXT)")
    }
    block(DataFixture(db))
}

private fun DataFixture.contact(id: String, name: String, remark: String, type: Int, alias: String = "wx_$id") {
    dbInsert("INSERT INTO rcontact VALUES (?, ?, ?, ?, ?, 0, 0)", listOf(id, alias, name, remark, type.toString()))
}

private fun DataFixture.dbInsert(sql: String, values: List<String> = emptyList()) {
    val field = javaClass.getDeclaredField("db").apply { isAccessible = true }
    val db = field.get(this) as Connection
    db.prepareStatement(sql).use { statement ->
        values.forEachIndexed { index, value -> statement.setString(index + 1, value) }
        statement.executeUpdate()
    }
}

class WeChatDataToolsTest {
    @Test fun contactCategoriesAndDuplicateRemarksUseLocalFlagsAndReturnLimits() = withDataFixture { source ->
        source.contact("mutual-a", "Alice", "Same", 3)
        source.contact("mutual-b", "Ally", "Same", 3)
        source.contact("friend", "Friend", "", 1)
        source.contact("blocked", "Blocked", "", 8)
        source.contact("odd", "Odd", "", 0)
        var rawCount = -1L
        source.query("SELECT COUNT(*) AS amount FROM rcontact", emptyArray()) { rawCount = it.number("amount") ?: -1 }
        assertEquals(5L, rawCount)
        val reader = WeChatDataReader(source)
        assertEquals(5L, reader.contacts(ContactCategory.ALL, "", 0, 50).total)
        val mutual = reader.contacts(ContactCategory.MUTUAL, "", 0, 50)
        assertEquals(2L, mutual.total)
        assertEquals(listOf("mutual-a", "mutual-b"), mutual.items.map { it.username })
        assertEquals(listOf("friend", "mutual-a", "mutual-b"),
            reader.contacts(ContactCategory.FOLLOWING, "", 0, 50).items.map { it.username })
        assertEquals(listOf("blocked"), reader.contacts(ContactCategory.BLACKLIST, "", 0, 50).items.map { it.username })
        assertEquals(listOf("friend"), reader.contacts(ContactCategory.NO_REMARK, "", 0, 50).items.map { it.username })
        assertNull(reader.contacts(ContactCategory.FOLLOWING, "", 0, 50).items.first().isFollowing)
        assertEquals(2L, reader.contacts(ContactCategory.DUPLICATE_REMARK, "", 0, 1).total)
        val duplicatePage = reader.contacts(ContactCategory.DUPLICATE_REMARK, "", 0, 1)
        assertEquals(1, duplicatePage.items.size)
        assertTrue(duplicatePage.hasMore)
        assertEquals(1, duplicatePage.nextCursor)
        val followers = reader.contacts(ContactCategory.FOLLOWERS, "", 0, 20)
        assertTrue(followers.available)
        assertTrue(followers.items.isEmpty())
        assertTrue(followers.warnings.any { "关注我但我未关注" in it })
        assertTrue(reader.contacts(ContactCategory.ABNORMAL, "", 0, 50).warnings.any { "不能据此认定" in it })
    }

    @Test fun contactSearchTreatsPercentUnderscoreBackslashAndParenthesesLiterally() = withDataFixture { source ->
        source.contact("literal", "Name %_\\ (tag)", "Remark", 1)
        source.contact("wildcards", "Name xyz tag", "Remark", 1)
        assertEquals(2L, WeChatDataReader(source).contacts(ContactCategory.ALL, "", 0, 20).total)
        val hit = WeChatDataReader(source).contacts(ContactCategory.ALL, "%_\\ (", 0, 20)
        assertEquals(listOf("literal"), hit.items.map { it.username })
        assertEquals("wx_literal", hit.items.single().alias)
    }

    @Test fun missingContactColumnsDegradeExplicitlyAndNeverThrowFromRepository() = DriverManager.getConnection("jdbc:sqlite::memory:").use { db ->
        db.createStatement().use { it.execute("CREATE TABLE rcontact (username TEXT, nickname TEXT)") }
        val fixture = DataFixture(db)
        val all = WeChatDataReader(fixture).contacts(ContactCategory.ALL, "", 0, 20)
        assertTrue(all.items.isEmpty())
        assertTrue(all.warnings.any { "缺少 type" in it })
        val unavailableCategory = WeChatDataReader(fixture).contacts(ContactCategory.FOLLOWING, "", 0, 20)
        assertTrue(unavailableCategory.available)
        assertTrue(unavailableCategory.items.isEmpty())
        assertTrue(unavailableCategory.warnings.any { "缺少 type" in it })
        runBlocking {
            val unavailable = WeChatDataRepository { throw DataSourceUnavailable("句柄尚未捕获") }
                .contacts(ContactCategory.ALL)
            assertFalse(unavailable.available)
            assertTrue(unavailable.error.orEmpty().contains("句柄尚未捕获"))
            val absentTable = WeChatDataRepository { fixture }.messages(DataQuery())
            assertFalse(absentTable.available)
            assertTrue(absentTable.error.orEmpty().contains("message"))
        }
    }

    @Test fun groupListMembersAndActivityUseTheObservedLocalTables() = withDataFixture { source ->
        source.contact("team@chatroom", "Team nickname", "Team", 0)
        source.contact("quiet@chatroom", "Quiet", "Quiet group", 0)
        source.dbInsert("INSERT INTO chatroom VALUES (?, ?, ?, ?, ?, ?)",
            listOf("team@chatroom", "Team subject", "alice;bob;me", "Alice;Bob;Me", "alice", "3"))
        source.dbInsert("INSERT INTO chatroom VALUES (?, ?, ?, ?, ?, ?)",
            listOf("quiet@chatroom", "Quiet subject", "me", "Me", "me", "1"))
        val reader = WeChatDataReader(source)
        val groups = reader.groups("Team", 0, 20)
        assertEquals(1L, groups.total)
        assertEquals("team@chatroom", groups.items.single().chatroomId)
        assertEquals("Team", groups.items.single().displayName)
        assertEquals(3, groups.items.single().memberCount)
        val members = reader.members("team@chatroom", 1, 1)
        assertEquals(3L, members.total)
        assertEquals("bob", members.items.single().username)
        assertEquals("Bob", members.items.single().displayName)
        assertTrue(members.hasMore)
        assertEquals(false, members.items.single().isOwner)

        val now = 1_000_000L
        fun message(id: Long, room: String, text: String, at: Long, sent: Int = 0) = source.dbInsert(
            "INSERT INTO message VALUES (?, 1, ?, ?, ?, ?, '', ?)", listOf(id.toString(), sent.toString(), text, room, at.toString(), id.toString()))
        message(1, "team@chatroom", "alice:\nstart edge", now - 7 * 86_400L)
        message(2, "team@chatroom", "bad sender", now)
        message(3, "team@chatroom", "self message", now - 1, 1)
        message(4, "team@chatroom", "outside window", now - 7 * 86_400L - 1)
        message(5, "quiet@chatroom", "me:\nhello", now - 5)
        val activity = reader.activity(7, now, null, 0, 1)
        assertEquals(2L, activity.total)
        assertEquals("team@chatroom", activity.items.single().chatroomId)
        assertEquals(3L, activity.items.single().messageCount)
        assertEquals(2L, activity.items.single().activeSenders)
        assertEquals(1L, activity.items.single().unknownSenderMessages)
        assertTrue(activity.hasMore)
        assertEquals("quiet@chatroom", reader.activity(7, now, null, 1, 1).items.single().chatroomId)
    }

    @Test fun messageLiteralSearchTypeTimeSnapshotPaginationAndOrderAreStable() = withDataFixture { source ->
        val quote = "<msg><appmsg><title>quoted title</title><type>57</type><refermsg><type>1</type><content>quoted body</content><displayname>Alice</displayname></refermsg></appmsg></msg>"
        fun message(id: Long, type: Int, text: String, time: Long, chat: String = "friend", sent: Int = 0, path: String = "") =
            source.dbInsert("INSERT INTO message VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                listOf(id.toString(), type.toString(), sent.toString(), text, chat, time.toString(), path, (id + 100).toString()))
        message(1, 1, "literal %_\\ token", 10)
        message(2, 1, "literal xx token", 20)
        message(3, 49, quote, 20)
        message(4, 1, "literal %_\\ token", 30, "other")
        message(5, 34, "", 15, path = "voice-5")
        source.transcripts[5] = "cached spoken words"
        val reader = WeChatDataReader(source)
        val literal = reader.messages(DataQuery(talker = "friend", keyword = "%_\\", kind = MessageKind.TEXT,
            startTimeSec = 10, endTimeSec = 11))
        assertEquals(1L, literal.total)
        assertEquals("literal %_\\ token", literal.items.single().text)

        val first = reader.messages(DataQuery(talker = "friend", limit = 2))
        assertEquals(4L, first.total)
        assertEquals(listOf(3L, 2L), first.items.map { it.msgId })
        assertTrue(first.hasMore)
        val second = reader.messages(DataQuery(talker = "friend", limit = 2, offset = requireNotNull(first.nextCursor), snapshot = first.snapshot))
        assertEquals(listOf(5L, 1L), second.items.map { it.msgId })
        assertFalse(second.hasMore)
        assertTrue((first.items + second.items).map { it.msgId }.distinct().size == 4)
        assertEquals(listOf(1L, 5L, 2L, 3L), reader.messages(DataQuery(talker = "friend", order = MessageOrder.OLDEST_FIRST)).items.map { it.msgId })
        val quoteHit = reader.messages(DataQuery(talker = "friend", kind = MessageKind.QUOTE))
        assertEquals(3L, quoteHit.items.single().msgId)
        assertEquals("quoted body", quoteHit.items.single().quotedText)
        assertEquals("Alice", quoteHit.items.single().quotedSender)
        val voice = reader.messages(DataQuery(talker = "friend", kind = MessageKind.VOICE)).items.single()
        assertEquals("cached spoken words", voice.text)
        assertEquals("cached spoken words", voice.voiceTranscript)
        assertTrue(reader.warnings.any { "已有转写缓存" in it })
    }

    @Test fun millisecondTimestampSchemaIsDetectedAndPublicQueryTimesStaySeconds() = withDataFixture { source ->
        source.dbInsert("INSERT INTO message VALUES (1, 1, 0, 'in', 'friend', 1700000000000, '', 1)")
        source.dbInsert("INSERT INTO message VALUES (2, 1, 0, 'outside', 'friend', 1700000002000, '', 2)")
        val page = WeChatDataReader(source).messages(DataQuery(talker = "friend", startTimeSec = 1_700_000_000,
            endTimeSec = 1_700_000_002))
        assertEquals(1L, page.total)
        assertEquals(1_700_000_000L, page.items.single().createTimeSec)
        assertEquals(1000L, page.snapshot?.timeDivisor)
        assertTrue(page.warnings.any { "毫秒" in it })
    }

    @Test fun appMessageSubtypesAreFilteredAndMappedWithTheExistingXmlParser() = withDataFixture { source ->
        val cards = listOf(
            1L to "<msg><appmsg><type>5</type><title>link</title></appmsg></msg>",
            2L to "<msg><appmsg><type><![CDATA[6]]></type><title>file</title></appmsg></msg>",
            3L to "<msg><appmsg><type>33</type><title>mini</title></appmsg></msg>",
            4L to "<msg><appmsg><type>4</type><title>other</title></appmsg></msg>",
        )
        cards.forEach { (id, content) -> source.dbInsert("INSERT INTO message VALUES (?, 49, 0, ?, 'friend', ?, '', ?)",
            listOf(id.toString(), content, id.toString(), id.toString())) }
        val reader = WeChatDataReader(source)
        assertEquals(1L, reader.messages(DataQuery(talker = "friend", kind = MessageKind.LINK)).items.single().msgId)
        assertEquals(2L, reader.messages(DataQuery(talker = "friend", kind = MessageKind.FILE)).items.single().msgId)
        assertEquals(3L, reader.messages(DataQuery(talker = "friend", kind = MessageKind.MINI_APP)).items.single().msgId)
        assertEquals(4L, reader.messages(DataQuery(talker = "friend", kind = MessageKind.CARD)).items.single().msgId)
        assertEquals(MessageKind.IMAGE, dataMessageKind(3, ""))
        assertEquals(MessageKind.VIDEO, dataMessageKind(43, ""))
        assertEquals(MessageKind.SYSTEM, dataMessageKind(10002, ""))
    }

    @Test fun sourceAndRouteAreReadOnlyAndRegisteredInTheExistingPageCatalog() {
        val sourceDir = File("src/main/java/dev/jev/wechatmood")
        val dataSources = sourceDir.resolve("datatools").walkTopDown().filter { it.isFile && it.extension == "kt" }
            .joinToString("\n") { it.readText() }
        assertFalse(Regex("(?i)\\bINSERT\\s+INTO\\b").containsMatchIn(dataSources))
        assertFalse(Regex("(?i)\\bUPDATE\\s+[^\n]*\\sSET\\b").containsMatchIn(dataSources))
        assertFalse(Regex("(?i)\\bDELETE\\s+FROM\\b").containsMatchIn(dataSources))
        assertFalse(dataSources.contains("hookMethod("))
        assertTrue(dataSources.contains("WECHAT_DATA_SOURCE"))
        assertTrue(dataSources.contains("WECHAT_DATA_QUERY"))
        val hostSource = sourceDir.resolve("hook/ReplyDatabaseHistory.kt").readText()
        assertTrue(hostSource.contains("internal fun dataToolsSource"))
        assertTrue(hostSource.contains("moduleQuery.set(true)"))
        val catalog = sourceDir.resolve("hook/ReplyMorePageCatalog.kt").readText()
        val controller = sourceDir.resolve("hook/ReplyDrawerController.kt").readText()
        assertTrue(catalog.contains("DATA_TOOLS"))
        assertTrue(controller.contains("pageHost.addPage(ReplyPage.DATA_TOOLS"))
    }
}
