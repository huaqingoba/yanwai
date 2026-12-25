package dev.jev.wechatmood.memory

import dev.jev.wechatmood.support.EditBundle
import dev.jev.wechatmood.support.MemoryEditHarness
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.sql.DriverManager

class MemoryEditBatchRouteTest {
    @get:Rule val folder = TemporaryFolder()

    private class Jdbc(file: File) : MemorySqlConnection {
        private val connection = DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}")
        init { MemorySql.create.forEach { connection.createStatement().use { statement -> statement.execute(it) } } }
        override fun execute(sql: String, args: List<Any?>) {
            connection.prepareStatement(sql).use { statement ->
                args.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
                statement.execute()
            }
        }
        override fun query(sql: String, args: List<String>): List<List<String?>> =
            connection.prepareStatement(sql).use { statement ->
                args.forEachIndexed { index, value -> statement.setString(index + 1, value) }
                statement.executeQuery().use { cursor -> buildList {
                    while (cursor.next()) add((1..cursor.metaData.columnCount).map { cursor.getString(it) })
                } }
            }
        override fun <T> transaction(block: () -> T): T {
            check(connection.autoCommit)
            connection.autoCommit = false
            try { val result = block(); connection.commit(); return result }
            catch (error: Exception) { connection.rollback(); throw error }
            finally { connection.autoCommit = true }
        }
        override fun close() = connection.close()
    }

    private class EmptyLegacy : LegacyMemoryStore {
        override fun rows() = emptyMap<String, String>()
        override fun read(key: String): String? = null
        override fun write(key: String, raw: String) = error("unexpected preference fallback")
        override fun writeAll(rows: Map<String, String>) = error("unexpected preference fallback")
        override fun dirtyKeys() = emptySet<String>()
        override fun acknowledgeDirty() = true
        override fun clearBackup() = true
    }

    @Test fun embeddedPanelPayloadDispatchesBothBatchAndSingleConfirmationThroughHostIdentity() {
        val db = Jdbc(folder.newFile("memory.sqlite"))
        val backend = MemoryBackend(EmptyLegacy(), { SqliteMemoryStore(db) }, { 100L }, log = { error(it) })
        try {
            val uid = 42
            val account = "a".repeat(64)
            val talker = "synthetic_contact"
            val row = JSONObject().put("account", account).put("talker", talker)
            val candidates = (1..5).map { index ->
                UnconfirmedProfileFact("synthetic-candidate-$index", "合成主题 $index", "合成档案内容 $index",
                    setOf(index.toLong() * 100L), reason = ProfileEvidence.INVALID_EVIDENCE, speaker = "对方")
            }
            ProfileTidyPreview.begin(row, enabled = true)
            val working = ProfileTidyPreview.working(row)
            ProfileEvidenceReview.record(working, candidates)
            ProfileTidyPreview.saveWorking(row, working)
            ProfileTidyPreview.finish(row)
            backend.save(MemoryStorage.key(uid, account, talker), row)

            fun hostArgs() = EditBundle().apply { putString("talker", talker); putString("track", "PROFILE") }
            val editor = MemoryEditHarness(backend)
            val before = editor.dispatch(uid, account, "memory_edit_get", hostArgs())
            val pending = JSONArray(before.getString("unconfirmed"))
            assertEquals(5, pending.length())
            val batchPayload = JSONArray().apply { repeat(4) { put(pending.getJSONObject(it)) } }
            val batch = editor.dispatch(uid, account, "memory_profile_review_all", hostArgs().apply {
                putString("candidates", batchPayload.toString())
                putString("sources", "[]")
            })
            val confirmed = JSONArray(batch.getString("confirmed"))
            val failures = JSONArray(batch.getString("failures"))
            assertTrue(batch.getBoolean("saved"))
            assertEquals(4, batch.getInt("count"))
            assertEquals(4, confirmed.length())
            assertEquals(0, failures.length())
            val afterBatch = editor.dispatch(uid, account, "memory_edit_get", hostArgs())
            assertEquals(1, JSONArray(afterBatch.getString("unconfirmed")).length())
            assertEquals(4, JSONArray(afterBatch.getString("facts")).length())

            val remaining = JSONArray(afterBatch.getString("unconfirmed")).getJSONObject(0)
            val single = editor.dispatch(uid, account, "memory_profile_review", hostArgs().apply {
                putString("candidate", remaining.toString())
                putString("decision", "confirm")
                putString("sources", "[]")
            })
            assertTrue(single.getBoolean("saved"))
            val final = editor.dispatch(uid, account, "memory_edit_get", hostArgs())
            assertEquals(0, JSONArray(final.getString("unconfirmed")).length())
            assertEquals(5, JSONArray(final.getString("facts")).length())
        } finally { backend.close() }
    }

    @Test fun persistedLegacyPreviewRecoversNineToElevenReviewedFactsAndPublishesFourNewFactsOnce() {
        val backend = MemoryBackend(EmptyLegacy(), { SqliteMemoryStore(Jdbc(folder.newFile("legacy-preview.sqlite"))) },
            { 100L }, log = { error(it) })
        try {
            val uid = 42
            val account = "b".repeat(64)
            val talker = "synthetic_legacy_p143"
            val key = MemoryStorage.key(uid, account, talker)
            val row = JSONObject().put("account", account).put("talker", talker)
            fun fact(id: Long) = MemoryFact("合成主题$id", "合成档案$id", "合成原文$id", "对方", id, id * 1000)
            fun sample(id: Long) = ContactSample(MemoryMessage(id, id * 1000, "对方", "合成消息$id"),
                false, null, null, "text", id * 1000)
            val original = (1L..9L).map(::fact)
            MemoryStorage.storeBook(row, MemoryBook(original.associateByTo(linkedMapOf()) { it.key },
                processed = ProcessedMessages().apply { record((1L..9L).toList()) }))
            row.put("learning", ConversationQueue().append(14, (11L..14L).map(::sample)).flush(0).json())
            ProfileTidyPreview.begin(row, true)
            val base = JSONObject(row.getJSONObject(ProfileTidyPreview.FIELD).getJSONObject("base").toString())
            val working = ProfileTidyPreview.working(row)
            MemoryStorage.applyProfileBatch(working, (11L..14L).map { MemoryChange(fact(it)) },
                (11L..14L).toList(), 100_000, false)
            val queue = ConversationQueue.read(working.getJSONObject("learning"))
            working.put("learning", queue.finished(queue.batch(20)).json())
            val candidates = listOf(1L, 2L, 21L, 22L).map { id ->
                UnconfirmedProfileFact("synthetic-candidate-$id", "合成主题$id", "审阅后的合成结论$id", setOf(id + 100),
                    speaker = "对方")
            }
            ProfileEvidenceReview.record(working, candidates)
            ProfileTidyPreview.saveWorking(row, working)
            ProfileTidyPreview.finish(row)
            backend.save(key, row)

            val editor = MemoryEditHarness(backend)
            val result = editor.dispatch(uid, account, "memory_profile_review_all", EditBundle().apply {
                putString("talker", talker)
                putString("candidates", JSONArray(candidates.map { it.json() }).toString())
                putString("sources", "[]")
            })
            assertTrue(result.getBoolean("saved"))
            assertEquals(4, result.getInt("count"))
            assertEquals(0, JSONArray(result.getString("failures")).length())
            val reviewed = requireNotNull(backend.row(key))
            assertEquals(11, MemoryStorage.book(reviewed).facts.size)
            assertEquals(15, MemoryStorage.book(ProfileTidyPreview.working(reviewed)).facts.size)
            // Reproduce the old on-disk state: ready reviews were mirrored but never rebased.
            reviewed.getJSONObject(ProfileTidyPreview.FIELD).put("base", base)
            reviewed.put("learning", ConversationQueue.read(reviewed.getJSONObject("learning"))
                .append(30, listOf(sample(30))).json())
            backend.save(key, reviewed)

            val reopened = requireNotNull(backend.row(key))
            val preview = requireNotNull(ProfileTidyPreview.result(reopened))
            assertEquals("新增 4 条 / 更新 0 条 / 删除 0 条", preview.summary)
            val stagedBook = MemoryStorage.book(ProfileTidyPreview.working(reopened))
            val liveBook = MemoryStorage.book(reopened)
            val stagedByKey = stagedBook.facts
            val missingOrChanged = liveBook.facts.filter { (factKey, fact) ->
                val staged = stagedByKey[factKey]
                staged == null || staged.json().apply { remove("wxid") }.toString() !=
                    fact.json().apply { remove("wxid") }.toString()
            }.keys
            assertTrue("review facts not mirrored: $missingOrChanged", missingOrChanged.isEmpty())
            assertTrue("workspace mismatch: ${ProfileTidyPreview.reviewMismatch(reopened)}",
                runCatching { ProfileTidyPreview.confirm(reopened, preview.id, emptySet()) }.isSuccess)
            assertTrue(backend.save(key, reopened))
            val published = requireNotNull(backend.row(key))
            assertEquals(15, MemoryStorage.book(published).facts.size)
            assertEquals(4, MemoryStorage.book(published).facts.values.count { it.manual })
            assertTrue(ProfileFactReview.candidates(published).isEmpty())
            val remaining = ConversationQueue.read(published.getJSONObject("learning"))
            assertEquals(listOf(30L), remaining.pending.map { it.sent.id })
            assertEquals((11L..14L).toSet(), remaining.receipts.keys)
            val once = published.toString()
            assertTrue(!ProfileTidyPreview.confirm(published, preview.id, emptySet()))
            assertEquals(once, published.toString())
        } finally { backend.close() }
    }
}
