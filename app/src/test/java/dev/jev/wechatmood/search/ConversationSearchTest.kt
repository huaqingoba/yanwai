package dev.jev.wechatmood.search

import dev.jev.wechatmood.hook.MessageMetadata
import dev.jev.wechatmood.reply.ReplyHistoryAnchor
import dev.jev.wechatmood.reply.ReplySettings
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.sql.Connection
import java.sql.DriverManager
import java.time.LocalDate
import java.time.ZoneId

private val account = "a".repeat(64)
private const val talker = "friend"

private fun searchRow(id: Long, text: String, time: Long, sent: Int = 0, chat: String = talker,
    type: Int = 1) = MessageMetadata(type, sent, text, chat, id, time)

private fun <T> withSearchDb(rows: List<MessageMetadata>, block: (Connection, (String, Array<String>) -> List<MessageMetadata>) -> T): T =
    DriverManager.getConnection("jdbc:sqlite::memory:").use { db ->
        db.createStatement().use { it.execute("CREATE TABLE message (msgId INTEGER PRIMARY KEY, type INTEGER, isSend INTEGER, content TEXT, talker TEXT, createTime INTEGER, imgPath TEXT, msgSvrId INTEGER)") }
        db.prepareStatement("INSERT INTO message VALUES (?, ?, ?, ?, ?, ?, ?, ?)").use { insert ->
            rows.forEach { row ->
                insert.setLong(1, row.messageId); insert.setInt(2, row.type); insert.setInt(3, row.isSend)
                insert.setString(4, row.content); insert.setString(5, row.talker); insert.setLong(6, row.createdAt)
                insert.setString(7, row.imagePath); insert.setLong(8, row.serverId); insert.addBatch()
            }
            insert.executeBatch()
        }
        val query: (String, Array<String>) -> List<MessageMetadata> = { sql, args ->
            db.prepareStatement(sql).use { statement ->
                args.forEachIndexed { index, value -> statement.setString(index + 1, value) }
                statement.executeQuery().use { result ->
                    buildList {
                        while (result.next()) add(MessageMetadata(result.getInt("type"), result.getInt("isSend"),
                            result.getString("content").orEmpty(), result.getString("talker"), result.getLong("msgId"),
                            result.getLong("createTime"), result.getString("imgPath").orEmpty(), result.getLong("msgSvrId")))
                    }
                }
            }
        }
        block(db, query)
    }

private fun reader(query: (String, Array<String>) -> List<MessageMetadata>, rows: List<MessageMetadata>) =
    rows.filter { it.talker == talker }.let { own ->
        val latest = own.maxBy { it.messageId }
        ConversationSearchReader(SearchScope(account, talker), latest.messageId, ReplyHistoryAnchor.from(latest),
            dev.jev.wechatmood.reply.ReplyHistoryQuery(query))
    }

class ConversationSearchTest {
    private val baseDay = LocalDate.of(2026, 1, 1)
    private fun time(day: Int, hour: Int = 12) = baseDay.plusDays(day.toLong())
        .atTime(hour, 0).atZone(ZoneId.of("UTC")).toInstant().toEpochMilli()
    private fun request(text: String, mode: SearchMode = SearchMode.KEYWORDS, sender: SearchSender = SearchSender.ALL,
        member: String = "", from: Long = 1, before: Long = Long.MAX_VALUE) =
        SearchRequest(SearchScope(account, talker), text, SearchDates(from, before), sender, member, mode)

    @Test fun chinesePhrasesAreMatchedLocallyWithoutSplittingThePhrase() {
        val rows = listOf(searchRow(4, "她上次推荐了杭州的青木咖啡店", time(3)),
            searchRow(3, "杭州咖啡馆", time(2)), searchRow(2, "青木咖啡店", time(1), sent = 1))
        withSearchDb(rows) { _, query ->
            val page = reader(query, rows).search(request("杭州 青木"))
            assertEquals(listOf(4L), page.hits.map { it.message.id })
            val question = reader(query, rows).search(request("她上次说的那家店叫什么", SearchMode.QUESTION))
            assertTrue(question.hits.isNotEmpty())
            assertTrue(question.hits.all { it.message.id in rows.map(MessageMetadata::messageId) })
        }
    }

    @Test fun senderMemberAndInclusiveDatesAreBoundToOneConversation() {
        val room = "team@chatroom"
        val rows = listOf(searchRow(1, "alice:\n周末去木木餐厅", time(0), chat = room),
            searchRow(2, "bob:\n周末去木木餐厅", time(1), chat = room),
            searchRow(3, "我也去木木餐厅", time(2), sent = 1, chat = room),
            searchRow(4, "隔壁木木餐厅", time(1), chat = "other"))
        val scoped = rows.filter { it.talker == room }
        withSearchDb(rows) { _, query ->
            val roomReader = ConversationSearchReader(SearchScope(account, room), 4,
                ReplyHistoryAnchor.from(scoped.last()), dev.jev.wechatmood.reply.ReplyHistoryQuery(query))
            val date = SearchDates.of(baseDay.plusDays(1), baseDay.plusDays(1), ZoneId.of("UTC"))
            val found = roomReader.search(SearchRequest(SearchScope(account, room), "木木 餐厅", date,
                SearchSender.OTHER, "bob"))
            assertEquals(listOf(2L), found.hits.map { it.message.id })
            assertEquals("bob", found.hits.single().message.speaker)
            val outgoing = roomReader.search(SearchRequest(SearchScope(account, room), "木木 餐厅",
                SearchDates.of(baseDay, baseDay.plusDays(3), ZoneId.of("UTC")), SearchSender.SELF))
            assertEquals(listOf(3L), outgoing.hits.map { it.message.id })
            assertEquals("我", outgoing.hits.single().message.speaker)
        }
    }

    @Test fun keysetPaginationIsStableAcrossEqualTimestampsAndUnrelatedChats() {
        val rows = listOf(searchRow(5, "咖啡", time(2)), searchRow(4, "咖啡", time(2)),
            searchRow(3, "咖啡", time(1)), searchRow(9, "咖啡", time(3), chat = "other"))
        withSearchDb(rows) { _, query ->
            val searcher = reader(query, rows)
            val first = searcher.search(request("咖啡"), pageSize = 2)
            assertEquals(listOf(5L, 4L), first.hits.map { it.message.id })
            val second = searcher.search(request("咖啡"), first.next, pageSize = 2)
            assertEquals(listOf(3L), second.hits.map { it.message.id })
            assertNull(second.next)
            assertTrue(runCatching { searcher.search(request("餐厅"), first.next, pageSize = 2) }.isFailure)
        }
    }

    @Test fun wildcardInputIsLiteralAndSearchesUseOnlyBoundParameters() {
        val rows = listOf(searchRow(1, "店名%_", time(0)), searchRow(2, "店名xy", time(1)))
        withSearchDb(rows) { _, query ->
            var statement = ""
            val checked = { sql: String, args: Array<String> ->
                statement = sql
                assertFalse(sql.contains("店名"))
                query(sql, args)
            }
            val result = reader(checked, rows).search(request("店名%_"))
            assertEquals(listOf(1L), result.hits.map { it.message.id })
            assertTrue(statement.contains("ESCAPE"))
        }
    }

    @Test fun originalEvidenceRechecksTheAnchorAndReturnsOnlyNearbyMessages() {
        val rows = (1L..9L).map { searchRow(it, "第$it 条", time(it.toInt())) }
        withSearchDb(rows) { _, query ->
            val searcher = reader(query, rows)
            val request = request("第6")
            val hit = searcher.search(request).hits.single()
            val evidence = searcher.original(request, hit)
            assertEquals((3L..9L).toList(), evidence.messages.map { it.message.id })
            assertEquals(hit, evidence.selected)
            val changedAnchor = hit.copy(anchor = ReplyHistoryAnchor.from(searchRow(6, "被修改", time(6))))
            assertTrue(runCatching { searcher.original(request, changedAnchor) }.isFailure)
        }
    }

    @Test fun queryTermsAreCappedAndQuestionModeAddsOnlyLocalChineseBigrams() {
        assertEquals(listOf("青木店"), SearchTerms.of("青木店", SearchMode.KEYWORDS))
        assertTrue(SearchTerms.of("她上次说的那家店叫什么", SearchMode.QUESTION).contains("餐厅"))
        assertTrue(runCatching { SearchTerms.of((1..9).joinToString(" ") { "关键词$it" }, SearchMode.KEYWORDS) }.isFailure)
        assertTrue(runCatching { SearchDates.of(baseDay.plusDays(1), baseDay, ZoneId.of("UTC")) }.isFailure)
    }

    @Test fun evidenceBundleAndPayloadAreExplicitlyBounded() {
        val rows = listOf(searchRow(1, "好消息".repeat(500), time(1)))
        withSearchDb(rows) { _, query ->
            val hit = reader(query, rows).search(request("好消息")).hits.single()
            val bundle = ConversationSearchQa.bundle("那件事后来怎么样", List(12) { hit })
            assertEquals(1, bundle.snippets.size)
            assertTrue(bundle.characterCount <= ConversationSearchQa.MAX_TOTAL_CHARS)
            assertTrue(bundle.snippets.single().truncated)
            val settings = ReplySettings.fromInput("https://api.openai.com/v1", "test-key", "gpt-test")
            val payload = ConversationSearchQa.payload(settings, bundle)
            assertEquals("gpt-test", payload.getString("model"))
            val encoded = payload.toString()
            assertTrue(encoded.contains("那件事后来怎么样"))
            assertTrue(encoded.contains("好消息".repeat(ConversationSearchQa.MAX_SNIPPET_CHARS / "好消息".length)))
            assertFalse(encoded.contains("青木咖啡店"))
            assertTrue(bundle.preview().contains("[该条只发送了前 1,000 字]"))
        }
    }

    @Test fun modelCitationsAreRestrictedToTheUserApprovedEvidenceAndNoEvidenceMeansNotFound() {
        val rows = listOf(searchRow(1, "青木咖啡店", time(1)), searchRow(2, "别家餐厅", time(2)))
        withSearchDb(rows) { _, query ->
            val searcher = reader(query, rows)
            val candidates = searcher.search(request("青木")).hits
            val bundle = ConversationSearchQa.bundle("店叫什么", candidates)
            fun response(answer: String, ids: JSONArray) = JSONObject()
                .put("choices", JSONArray().put(JSONObject().put("finish_reason", "stop")
                    .put("message", JSONObject().put("content", JSONObject().put("answer", answer)
                        .put("evidence_ids", ids).toString())))).toString()
            val valid = ConversationSearchQa.parse(response("青木咖啡店", JSONArray().put(1)), bundle)
            assertEquals("青木咖啡店", valid.text)
            assertEquals(listOf(1L), valid.citations.map { it.message.id })
            val unsupported = ConversationSearchQa.parse(response("肯定是青木咖啡店", JSONArray()), bundle)
            assertEquals(ConversationSearchQa.NOT_FOUND, unsupported.text)
            assertTrue(unsupported.citations.isEmpty())
            assertTrue(runCatching { ConversationSearchQa.parse(response("越权引用", JSONArray().put(2)), bundle) }.isFailure)
        }
    }
}
