package dev.jev.wechatmood.search

import dev.jev.wechatmood.datatools.DataSnapshot
import dev.jev.wechatmood.datatools.MessageHit
import dev.jev.wechatmood.datatools.MessageKind
import dev.jev.wechatmood.datatools.QueryPage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class LocalFtsIndexTest {
    @Test fun bigramSplitsHanRunsAndKeepsLatinDigits() {
        assertEquals("你好 好世 世界", bigram("你好世界"))
        assertEquals("你好 好世 世界 hello 2024", bigram("你好世界 hello 2024"))
        assertEquals("中英 English123", bigram("中英 English123"))
    }

    @Test fun bigramHandlesEmojiPunctuationAndWhitespace() {
        assertEquals("你 😀 好", bigram("你😀！  好"))
        assertEquals(listOf("你好", "好世", "世界", "world", "42"), queryTerms("你好世界 world 42"))
        assertEquals(listOf("foo", "bar"), queryTerms("foo_bar"))
    }

    @Test fun upsertDeduplicatesByDocumentIdAndBindsEveryValue() {
        val backend = FakeBackend()
        val index = LocalFtsIndex(backend)
        index.upsert(listOf(doc(1, "old"), doc(1, "new"), doc(2, "second")))
        val writes = backend.executed.filter { it.sql.startsWith("INSERT OR REPLACE") }
        assertEquals(2, writes.size)
        assertEquals("new", writes[0].args.last())
        assertTrue(writes.all { it.sql.contains("?") })
    }

    @Test fun searchUsesBoundMatchAndFilterArgumentsAndReportsPagination() {
        val backend = FakeBackend().apply {
            queryRows = listOf(
                FtsRow(mapOf("total" to 3L)),
                FtsRow(mapOf("id" to 9L, "kind" to "message", "talker" to "room", "msgId" to 9L,
                    "ts" to 20L, "original_text" to "安全消息", "match_snippet" to "[安全]消息")),
                FtsRow(mapOf("id" to 8L, "kind" to "message", "talker" to "room", "msgId" to 8L,
                    "ts" to 10L, "original_text" to "另一个安全消息", "match_snippet" to "另一个[安全]消息")),
            )
        }
        val index = LocalFtsIndex(backend)
        val page = index.search("安全 room' OR 1=1 --", kind = "message", talker = "room", limit = 2)
        assertEquals(3L, page.total)
        assertEquals(2, page.items.size)
        assertTrue(page.hasMore)
        val totalQuery = backend.queries[0]
        assertTrue(totalQuery.sql.contains("MATCH ?"))
        assertTrue(totalQuery.sql.contains("d.kind = ?"))
        assertTrue(totalQuery.sql.contains("d.talker = ?"))
        assertFalse(totalQuery.sql.contains("安全"))
        assertTrue(totalQuery.args.any { it.toString().contains("安全") })
        assertTrue(totalQuery.args.none { it.toString().contains("OR 1=1") })
        assertEquals(listOf(2, 0), backend.queries[1].args.takeLast(2).map { (it as Number).toInt() })
    }

    @Test fun ftsCreationFailureFallsBackToLike() {
        val backend = FakeBackend(failFts = true)
        val index = LocalFtsIndex(backend)
        assertFalse(index.usesFts5)
        backend.queryRows = listOf(
            FtsRow(mapOf("total" to 1L)),
            FtsRow(mapOf("id" to 1L, "kind" to "message", "talker" to "room", "msgId" to 1L,
                "ts" to 1L, "original_text" to "回退查询")),
        )
        index.search("回退")
        assertTrue(backend.queries[0].sql.contains("LIKE ?"))
        assertTrue(backend.queries[0].args.contains("%回退%"))
    }

    @Test fun rebuildReadsPagesInOrderAndReportsProgress() = runBlocking {
        val backend = FakeBackend()
        val index = LocalFtsIndex(backend)
        val snapshot = DataSnapshot("scope", 99L)
        val queries = mutableListOf<dev.jev.wechatmood.datatools.DataQuery>()
        val progress = mutableListOf<FtsRebuildProgress>()
        var call = 0
        val result = index.rebuildFromPages({ query ->
            queries += query
            call++
            if (call == 1) QueryPage(total = 3, items = listOf(message(1), message(2)), hasMore = true,
                nextCursor = 2, snapshot = snapshot)
            else QueryPage(total = 3, items = listOf(message(3)), hasMore = false, offset = 2, snapshot = snapshot)
        }, talker = "room", batchSize = 2, onProgress = progress::add)
        assertEquals(FtsRebuildResult(3, 3), result)
        assertEquals(listOf(0, 2), queries.map { it.offset })
        assertEquals(listOf("room", "room"), queries.map { it.talker })
        assertEquals(listOf(2, 3), progress.map { it.indexed })
        assertTrue(backend.executed.any { it.sql.startsWith("DELETE FROM docs") })
    }

    @Test fun rebuildCancellationLeavesOnlyCompletedBatches() = runBlocking {
        val backend = FakeBackend()
        val index = LocalFtsIndex(backend)
        var calls = 0
        var cancelled = false
        try {
            index.rebuildFromPages({
                calls++
                if (calls == 1) QueryPage(total = 2, items = listOf(message(1)), hasMore = true, nextCursor = 1)
                else throw CancellationException("test cancellation")
            })
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
        assertEquals(1, backend.executed.count { it.sql.startsWith("INSERT OR REPLACE") })
    }

    @Test fun sourceWiringKeepsSchemaPathAndReadOnlyRepositoryBoundary() {
        val index = File("src/main/java/dev/jev/wechatmood/search/LocalFtsIndex.kt").readText()
        val prefs = File("src/main/java/dev/jev/wechatmood/core/ModulePrefs.kt").readText()
        val provider = File("src/main/java/dev/jev/wechatmood/core/SettingsProvider.kt").readText()
        val sync = File("src/main/java/dev/jev/wechatmood/core/SettingsSync.kt").readText()
        val session = File("src/main/java/dev/jev/wechatmood/core/SettingsSession.kt").readText()
        val tools = File("src/main/java/dev/jev/wechatmood/hook/WeChatDataToolsView.kt").readText()
        assertTrue(index.contains("docs_fts USING fts5"))
        assertTrue(index.contains("tokenize='unicode61'"))
        assertTrue(index.contains("yanwai_fts.db"))
        assertTrue(index.contains("snippet(docs_fts, 0, '[', ']', '…', 12)"))
        assertTrue(index.contains("repo.messages(query)"))
        assertTrue(prefs.contains("KEY_LOCAL_FTS_ENABLED"))
        assertTrue(provider.contains("KEY_LOCAL_FTS_ENABLED"))
        assertTrue(sync.contains("localFtsEnabled"))
        assertTrue(session.contains("localFtsEnabled"))
        assertTrue(tools.contains("全文检索"))
        assertTrue(tools.contains("WeChatDataRepository"))
        assertTrue(tools.contains("index.rebuildFromWeChatMessages(repository"))
    }

    private fun doc(id: Long, text: String) = FtsDoc(id, "message", "room", id, id, text)

    private fun message(id: Long) = MessageHit(id, "room", 0, 1, MessageKind.TEXT, id, "消息$id")

    private data class Call(val sql: String, val args: List<Any?>)

    private class FakeBackend(private val failFts: Boolean = false) : FtsBackend {
        val executed = mutableListOf<Call>()
        val queries = mutableListOf<Call>()
        var queryRows: List<FtsRow> = listOf(FtsRow(mapOf("total" to 0L)))

        override fun execute(sql: String, args: List<Any?>) {
            executed += Call(sql, args)
            if (failFts && sql.contains("USING fts5")) error("FTS5 unavailable")
        }

        override fun query(sql: String, args: List<Any?>): List<FtsRow> {
            queries += Call(sql, args)
            return if (sql.contains("count(*)")) queryRows.take(1) else queryRows.drop(1)
        }

        override fun <T> transaction(block: () -> T): T = block()
        override fun close() = Unit
    }
}
