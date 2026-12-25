package dev.jev.wechatmood.memory

import java.sql.DriverManager
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

/** Temporary diagnostic: reads the owner's snapshot in SQLite read-only/immutable mode. */
class P137SnapshotDiagnosticTest {
    @get:Rule val folder = TemporaryFolder()

    private class Jdbc(private val connection: java.sql.Connection) : MemorySqlConnection {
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
        override fun <T> transaction(block: () -> T): T = block()
        override fun close() = connection.close()
    }

    @Test fun confirmFourRealSnapshotCandidates() {
        val source = File("/workspace/logs/p137-data/yanwai_memory.db")
        org.junit.Assume.assumeTrue(source.isFile)
        DriverManager.getConnection("jdbc:sqlite:file:${source.absolutePath}?mode=ro&immutable=1").use { db ->
            val key = db.createStatement().use { statement ->
                statement.executeQuery("SELECT talkerHash FROM contact WHERE talker='wxid_gpcz0cjkjjzq22'").use {
                    check(it.next()); it.getString(1)
                }
            }
            val row = db.prepareStatement("SELECT document, bookTemplate FROM contact_state WHERE contact=?").use { statement ->
                statement.setString(1, key)
                statement.executeQuery().use {
                    check(it.next())
                    val document = JSONObject(it.getString(1))
                    document.put("book", JSONObject(it.getString(2)).toString())
                }
            }
            val book = JSONObject(row.getString("book"))
            val facts = JSONArray()
            db.prepareStatement("SELECT payload FROM fact WHERE contact=? ORDER BY position").use { statement ->
                statement.setString(1, key)
                statement.executeQuery().use { while (it.next()) facts.put(JSONObject(it.getString(1))) }
            }
            val retired = JSONObject()
            db.prepareStatement("SELECT retiredKey, time FROM retired WHERE contact=? ORDER BY position").use { statement ->
                statement.setString(1, key)
                statement.executeQuery().use { while (it.next()) retired.put(it.getString(1), it.getLong(2)) }
            }
            row.put("book", book.put("facts", facts).put("retired", retired).toString())
            assertEquals(10, MemoryStorage.book(row).facts.size)
            assertEquals(183, row.getJSONObject("learning").getJSONArray("pending").length())
            val candidates = ProfileFactReview.candidates(row)
            assertEquals(4, candidates.size)
            for (candidate in candidates) {
                try {
                    val result = ProfileFactReview.change(key, row, emptyList(), candidate, true)
                    println("P137 single ${candidate.key} ${candidate.topic}: saved=${result.fact != null}")
                } catch (error: Exception) {
                    println("P137 single ${candidate.key} ${candidate.topic}: ${error.javaClass.name}: ${error.message}")
                    error.printStackTrace(System.out)
                }
            }
            val sources = candidates.flatMap { candidate -> candidate.sourceIds }.distinct().map { id -> ProfileSource(id, "对方") }
            val result = ProfileFactReview.confirmAll(key, row, listOf(ProfileDocument(key, row)), candidates.map { ProfileFactReview.Confirmation(it, sources) })
            println("P137 batch confirmed=${result.confirmed}")
            result.failures.forEach { (key, reason) -> println("P137 batch failure $key: $reason") }
            assertEquals(emptyMap<String, String>(), result.failures)
            assertEquals(4, result.confirmed.size)
            val saved = result.rows.getValue(key)
            assertTrue(ProfileFactReview.candidates(saved).isEmpty())
        }
    }

    @Test fun realSnapshotBatchAlsoPersistsThroughTheSqliteFactStore() {
        val source = File("/workspace/logs/p137-data/yanwai_memory.db")
        org.junit.Assume.assumeTrue(source.isFile)
        val copy = folder.newFile("yanwai_memory.db")
        Files.copy(source.toPath(), copy.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        DriverManager.getConnection("jdbc:sqlite:${copy.absolutePath}").use { connection ->
            val store = SqliteMemoryStore(Jdbc(connection))
            val key = connection.createStatement().use { statement ->
                statement.executeQuery("SELECT talkerHash FROM contact WHERE talker='wxid_gpcz0cjkjjzq22'").use {
                    check(it.next()); it.getString(1)
                }
            }
            val row = requireNotNull(store.read(key))
            val candidates = ProfileFactReview.candidates(row)
            assertEquals(4, candidates.size)
            val sources = candidates.flatMap { it.sourceIds }.distinct().map { ProfileSource(it, "对方") }
            val result = ProfileFactReview.confirmAll(key, row, listOf(ProfileDocument(key, row)),
                candidates.map { ProfileFactReview.Confirmation(it, sources) })
            assertTrue(result.failures.isEmpty())
            store.saveAll(result.rows, 1L)
            val saved = requireNotNull(store.read(key))
            assertTrue(ProfileFactReview.candidates(saved).isEmpty())
            assertEquals(11, MemoryStorage.book(saved).facts.size)
            assertTrue(MemoryStorage.book(saved).facts.values.count { it.manual } >= 4)
            store.close()
        }
    }
}
