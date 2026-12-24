package dev.jev.wechatmood.core

import dev.jev.wechatmood.hook.MessageMetadata
import dev.jev.wechatmood.reply.ReplyAccountIdentity
import dev.jev.wechatmood.reply.ReplyContext
import dev.jev.wechatmood.reply.ReplyHistoryQuery
import dev.jev.wechatmood.reply.ReplyIdentityOwner
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SqliteAnalysisCacheTest {
    @get:Rule val folder = TemporaryFolder()
    private val mood = Mood("平静", 0.0, 0, "", "分析内容🙂")
    private fun key(value: String) = AnalysisCacheKey(AnalysisCacheKey.digest(value))
    private fun jdbc() = PersistentAnalysisCacheTest.Jdbc(folder.newFile())

    @Test fun `stats count rows and UTF8 payload bytes exactly including empty database`() {
        SqliteAnalysisCache(jdbc(), now = { 1000L }).use { store ->
            assertEquals(AnalysisCacheStats(0, 0), store.stats())
            val first = CachedAnalysisResult(mood, "中文证据", 1L)
            val second = CachedAnalysisResult(mood.copy(detail = "🙂".repeat(50)), "{}", 2L)
            store.save(key("a"), first, "conversation-a")
            store.save(key("b"), second, "conversation-b")
            val bytes = (first.encode().toByteArray(Charsets.UTF_8).size + second.encode().toByteArray(Charsets.UTF_8).size).toLong()
            assertEquals(AnalysisCacheStats(2, bytes), store.stats())
            assertTrue(bytes > first.encode().length + second.encode().length)
            assertEquals(2, store.clear())
            assertEquals(AnalysisCacheStats(0, 0), store.stats())
            assertEquals(0, store.clear())
        }
    }

    @Test fun `conversation deletion preserves other chats accounts callers and unassigned legacy rows`() {
        val account = AnalysisCacheKey.digest("account-a")
        val conversation = AnalysisCacheKey.conversationKey(account, "alice")
        val targeted = AnalysisCacheKey.forCaller(1001, conversation)
        SqliteAnalysisCache(jdbc()).use { store ->
            val markers = listOf(targeted, targeted,
                AnalysisCacheKey.forCaller(1001, AnalysisCacheKey.conversationKey(account, "bob")),
                AnalysisCacheKey.forCaller(1001, AnalysisCacheKey.conversationKey(AnalysisCacheKey.digest("account-b"), "alice")),
                AnalysisCacheKey.forCaller(1002, conversation), "")
            markers.forEachIndexed { index, marker -> store.save(key("$index"), mood, "{}", marker) }
            assertEquals(2, store.clearConversation(targeted))
            assertEquals(0, store.clearConversation(targeted))
            assertEquals(4, store.stats().count)
            assertNull(store.find(key("0")))
            assertNull(store.find(key("1")))
            (2..5).forEach { assertNotNull(store.find(key("$it"))) }
        }
    }

    @Test fun `drawer verified account produces the exact analysis conversation hash for direct and group chats`() {
        for (talker in listOf("wxid_alice", "123@chatroom")) {
            val account = AnalysisCacheKey.digest("/data/user/0/com.tencent.mm/MicroMsg/account/EnMicroMsg.db")
            val row = MessageMetadata(1, 0, "你好", talker, 42, 1000)
            val input = AnalysisInput(row.analysisText()!!, row.talker, messageId = row.messageId,
                createdAt = row.createdAt, speaker = row.speaker(), accountScope = account)
            assertTrue(AnalysisAccountIdentity.matches(input, row))
            val page = ReplyContext.collect(talker, listOf(row))
            val resolved = ReplyAccountIdentity.resolve(page, listOf(account to ReplyHistoryQuery { _, _ -> listOf(row) }))
            val owner = ReplyIdentityOwner("page", resolved, talker)
            assertEquals(input.accountScope, owner.account)
            val drawerHash = AnalysisCacheKey.conversationKey(requireNotNull(owner.account), owner.talker)
            assertEquals(AnalysisCacheKey.digest(input.accountScope, input.talker), drawerHash)
            assertEquals(AnalysisCacheKey.conversationKey(input), drawerHash)
            SqliteAnalysisCache(jdbc()).use { store ->
                val marker = AnalysisCacheKey.forCaller(1001, AnalysisCacheKey.conversationKey(input))
                store.save(key(talker), mood, "{}", marker)
                assertEquals(1, store.clearConversation(AnalysisCacheKey.forCaller(1001, drawerHash)))
            }
        }
    }

    @Test fun `conversation marker survives reopening and replacement updates the marker`() {
        val file = folder.newFile()
        SqliteAnalysisCache(PersistentAnalysisCacheTest.Jdbc(file)).use { it.save(key("a"), mood, "{}", "a") }
        SqliteAnalysisCache(PersistentAnalysisCacheTest.Jdbc(file)).use { store ->
            assertEquals(0, store.clearConversation("b"))
            store.save(key("a"), CachedAnalysisResult(mood, "new", 100), "b")
            assertEquals(0, store.clearConversation("a"))
            assertEquals(1, store.clearConversation("b"))
        }
    }

    @Test fun `time cleanup uses original creation excluding zero negative and exact cutoff timestamps`() {
        var now = 1000L
        SqliteAnalysisCache(jdbc(), now = { now }).use { store ->
            listOf(-1L, 0L, 1L, 99L, 100L, 101L).forEach { time ->
                store.save(key("$time"), CachedAnalysisResult(mood, "{}", time), "a")
            }
            now = 2000L
            assertNotNull(store.find(key("1"))) // Accessing an old row cannot make its creation newer.
            assertEquals(2, store.clearOlderThan(100L))
            assertEquals(4, store.stats().count)
            assertNull(store.find(key("1")))
            assertNull(store.find(key("99")))
            listOf(-1L, 0L, 100L, 101L).forEach { assertNotNull(store.find(key("$it"))) }
            assertEquals(0, store.clearOlderThan(0L))
        }
    }

    @Test fun `keep newest honors LRU access and deterministic rowid ties then supports keeping zero`() {
        var now = 1L
        SqliteAnalysisCache(jdbc(), now = { now }).use { store ->
            (0..3).forEach { store.save(key("$it"), mood, "{}") }
            now = 2L
            assertNotNull(store.find(key("0")))
            assertEquals(2, store.keepNewest(2))
            assertEquals(2, store.stats().count)
            assertNull(store.find(key("1")))
            assertNull(store.find(key("2")))
            assertNotNull(store.find(key("0")))
            assertNotNull(store.find(key("3")))
            assertEquals(0, store.keepNewest(10))
            assertEquals(2, store.keepNewest(0))
            assertEquals(0, store.keepNewest(0))
        }
    }

    @Test fun `clear newest zero preserves entries bytes and access order`() {
        SqliteAnalysisCache(jdbc(), now = { 1L }).use { store ->
            (0..2).forEach { store.save(key("$it"), mood, "{}") }
            val before = store.stats()
            assertEquals(0, store.clearNewest(0))
            assertEquals(before, store.stats())
            assertEquals(1, store.clearNewest(1))
            assertNull(store.find(key("2")))
            assertNotNull(store.find(key("0")))
            assertNotNull(store.find(key("1")))
        }
    }

    @Test fun `clear newest deletes at most the requested rows including equal and surplus counts`() {
        for (count in listOf(1, 3, 10)) {
            SqliteAnalysisCache(jdbc(), now = { 1L }).use { store ->
                (0..2).forEach { store.save(key("$it"), mood, "{}") }
                val deleted = minOf(count, 3)
                assertEquals(deleted, store.clearNewest(count))
                assertEquals(3 - deleted, store.stats().count)
                (0 until 3 - deleted).forEach { assertNotNull(store.find(key("$it"))) }
                (3 - deleted..2).forEach { assertNull(store.find(key("$it"))) }
                if (count >= 3) {
                    assertEquals(0, store.clearNewest(count))
                    assertEquals(0, store.clearNewest(0))
                    assertEquals(AnalysisCacheStats(0, 0), store.stats())
                }
            }
        }
    }

    @Test fun `clear newest orders by last access rather than insertion or creation`() {
        var now = 1L
        SqliteAnalysisCache(jdbc(), now = { now }).use { store ->
            listOf(30L, 10L, 20L).forEachIndexed { index, accessed ->
                now = accessed
                store.save(key("$index"), CachedAnalysisResult(mood, "{}", 100L + index))
            }
            assertEquals(2, store.clearNewest(2))
            assertNull(store.find(key("0")))
            assertNull(store.find(key("2")))
            assertNotNull(store.find(key("1")))
        }
    }

    @Test fun `clear newest deletes a freshly accessed entry before rowid tie winners`() {
        var now = 1L
        SqliteAnalysisCache(jdbc(), now = { now }).use { store ->
            (0..3).forEach { store.save(key("$it"), mood, "{}") }
            now = 2L
            assertNotNull(store.find(key("0")))
            assertEquals(2, store.clearNewest(2))
            assertNull(store.find(key("0")))
            assertNull(store.find(key("3")))
            assertNotNull(store.find(key("1")))
            assertNotNull(store.find(key("2")))
        }
    }

    @Test fun `invalid purge counts and empty conversation never delete anything`() {
        SqliteAnalysisCache(jdbc()).use { store ->
            store.save(key("a"), mood, "{}", "a")
            assertTrue(runCatching { store.keepNewest(-1) }.exceptionOrNull() is IllegalArgumentException)
            assertTrue(runCatching { store.clearNewest(-1) }.exceptionOrNull() is IllegalArgumentException)
            assertTrue(runCatching { store.clearNewest(Int.MIN_VALUE) }.exceptionOrNull() is IllegalArgumentException)
            assertTrue(runCatching { store.clearConversation("") }.exceptionOrNull() is IllegalArgumentException)
            assertEquals(0, store.clearConversation("' OR 1=1 --"))
            assertEquals(1, store.stats().count)
        }
    }

    @Test fun `migration adds conversation to previous schema without changing zero creation or payload`() {
        val file = folder.newFile()
        val db = PersistentAnalysisCacheTest.Jdbc(file)
        db.execute("CREATE TABLE analysis_results (cache_key TEXT PRIMARY KEY, payload TEXT, accessed INTEGER, created_at INTEGER)")
        val payload = CachedAnalysisResult(mood, "original", 0).encode()
        db.execute("INSERT INTO analysis_results VALUES (?, ?, ?, ?)", listOf(key("a").value, payload, "100", "0"))
        SqliteAnalysisCache(db).use { store ->
            assertEquals("", db.query("SELECT conversation FROM analysis_results"))
            assertEquals("0", db.query("SELECT created_at FROM analysis_results"))
            assertEquals(payload, db.query("SELECT payload FROM analysis_results"))
            assertEquals(0, store.clearConversation("a"))
            assertEquals(0, store.clearOlderThan(Long.MAX_VALUE))
            store.save(key("b"), mood, "{}", "a")
            assertEquals(1, store.clearConversation("a"))
        }
        SqliteAnalysisCache(PersistentAnalysisCacheTest.Jdbc(file)).use { store ->
            assertEquals(1, store.stats().count)
            assertEquals(0L, store.find(key("a"))?.createdAt)
        }
    }

    @Test fun `oldest schema migrates both columns and backfills creation from accessed exactly once`() {
        val file = folder.newFile()
        val db = PersistentAnalysisCacheTest.Jdbc(file)
        db.execute("CREATE TABLE analysis_results (cache_key TEXT PRIMARY KEY, payload TEXT, accessed INTEGER)")
        db.execute("INSERT INTO analysis_results VALUES (?, ?, ?)", listOf(key("a").value, CachedAnalysisResult(mood, "{}").encode(), "42"))
        SqliteAnalysisCache(db, now = { 1000L }).use { store ->
            assertEquals(42L, store.find(key("a"))?.createdAt)
            assertEquals("", db.query("SELECT conversation FROM analysis_results"))
        }
        SqliteAnalysisCache(PersistentAnalysisCacheTest.Jdbc(file)).use { store ->
            assertEquals(1, store.clearOlderThan(43L))
        }
    }

    @Test fun `reopened smaller capacity trims immediately without another save`() {
        val file = folder.newFile()
        var now = 1L
        SqliteAnalysisCache(PersistentAnalysisCacheTest.Jdbc(file), capacity = 10, now = { now }).use { store ->
            (0..4).forEach { store.save(key("$it"), mood, "{}", "conversation") }
            now = 2L
            store.find(key("0"))
        }
        SqliteAnalysisCache(PersistentAnalysisCacheTest.Jdbc(file), capacity = 2).use { store ->
            assertEquals(3, store.trim())
            assertEquals(2, store.stats().count)
            assertNotNull(store.find(key("0")))
            assertNotNull(store.find(key("4")))
            assertEquals(0, store.trim())
        }
    }

    @Test fun `smaller byte limit trims unicode payloads in deterministic LRU order`() {
        val file = folder.newFile()
        val result = CachedAnalysisResult(mood.copy(detail = "汉字🙂".repeat(100)), "{}", 1L)
        val bytes = result.encode().toByteArray(Charsets.UTF_8).size.toLong()
        SqliteAnalysisCache(PersistentAnalysisCacheTest.Jdbc(file), now = { 1L }).use { store ->
            (0..2).forEach { store.save(key("$it"), result, "conversation") }
        }
        SqliteAnalysisCache(PersistentAnalysisCacheTest.Jdbc(file), maxBytes = bytes * 2 - 1).use { store ->
            assertEquals(2, store.trim())
            assertEquals(AnalysisCacheStats(1, bytes), store.stats())
            assertNotNull(store.find(key("2")))
            assertNull(store.find(key("0")))
            assertNull(store.find(key("1")))
        }
    }

    @Test fun `conversation save preserves five minute failure expiry`() {
        var now = 1L
        SqliteAnalysisCache(jdbc(), now = { now }).use { store ->
            store.save(key("a"), CachedAnalysisResult(CachedAnalysisResult.failure(), "{}", now), "a")
            now += CachedAnalysisResult.FAILURE_TTL_MILLIS - 1
            assertNotNull(store.find(key("a")))
            now++
            assertNull(store.find(key("a")))
            assertEquals(0, store.clearConversation("a"))
            assertEquals(AnalysisCacheStats(0, 0), store.stats())
        }
    }
}
