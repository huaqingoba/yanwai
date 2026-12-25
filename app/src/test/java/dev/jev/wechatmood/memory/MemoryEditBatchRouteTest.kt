package dev.jev.wechatmood.memory

import dev.jev.wechatmood.core.AnalysisCacheKey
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

    @Test fun appEditorPayloadConfirmsFourPreviewCandidatesAndRefreshesThemAway() {
        val db = Jdbc(folder.newFile("memory.sqlite"))
        val backend = MemoryBackend(EmptyLegacy(), { SqliteMemoryStore(db) }, { 100L }, log = { error(it) })
        try {
            val account = "a".repeat(64)
            val row = JSONObject().put("account", account).put("talker", "synthetic_contact")
            val candidates = (1..4).map { index ->
                UnconfirmedProfileFact("synthetic-candidate-$index", "合成主题 $index", "合成档案内容 $index",
                    setOf(index.toLong() * 100L), reason = ProfileEvidence.INVALID_EVIDENCE, speaker = "对方")
            }
            ProfileTidyPreview.begin(row, enabled = true)
            val working = ProfileTidyPreview.working(row)
            ProfileEvidenceReview.record(working, candidates)
            ProfileTidyPreview.saveWorking(row, working)
            ProfileTidyPreview.finish(row)
            val key = "book." + AnalysisCacheKey.digest("synthetic-contact")
            backend.save(key, row)

            val editor = MemoryEditHarness(backend)
            val before = editor.edit(key, "memory_edit_get", EditBundle().apply { putString("track", "PROFILE") })
            assertEquals(4, JSONArray(before.getString("unconfirmed")).length())
            val result = editor.edit(key, "memory_profile_review_all", EditBundle().apply {
                putString("candidates", before.getString("unconfirmed"))
                putString("sources", "[]")
            })
            val confirmed = JSONArray(result.getString("confirmed"))
            val failures = JSONArray(result.getString("failures"))
            assertTrue(result.getBoolean("saved"))
            assertEquals(4, result.getInt("count"))
            assertEquals(4, confirmed.length())
            assertEquals(0, failures.length())
            val after = editor.edit(key, "memory_edit_get", EditBundle().apply { putString("track", "PROFILE") })
            assertEquals(0, JSONArray(after.getString("unconfirmed")).length())
            assertEquals(4, JSONArray(after.getString("facts")).length())
        } finally { backend.close() }
    }
}
