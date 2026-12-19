package dev.jev.wechatmood.usage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.sql.DriverManager

class UsageDatabaseMigrationTest {
    private fun createVersion2(db: java.sql.Connection) {
        db.createStatement().use { it.execute("""CREATE TABLE usage_event (
            id TEXT NOT NULL PRIMARY KEY, at_ms INTEGER NOT NULL, model TEXT NOT NULL,
            input INTEGER, output INTEGER, cached INTEGER, total INTEGER,
            kind TEXT NOT NULL DEFAULT 'UNKNOWN', chat_key TEXT NOT NULL DEFAULT '',
            label TEXT NOT NULL DEFAULT '未分类', action TEXT NOT NULL DEFAULT '')""") }
    }

    private fun insertV2(db: java.sql.Connection, id: String) {
        db.prepareStatement(UsageSql.INSERT_V2).use { statement ->
            listOf(id, 1L, "model-v2", 100L, 20L, 5L, 120L, "GROUP", "stable-chat-key", "项目群", "帮我回")
                .forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            statement.executeUpdate()
        }
    }

    @Test fun version2MigrationAddsTalkerAndPreservesExistingRows() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { db ->
            createVersion2(db)
            insertV2(db, "legacy")
            db.createStatement().use { it.execute(UsageSql.migrateV2) }

            val columns = db.createStatement().use { statement ->
                statement.executeQuery("PRAGMA table_info(usage_event)").use { rows ->
                    buildSet { while (rows.next()) add(rows.getString("name")) }
                }
            }
            assertTrue(columns.containsAll(listOf("action", "talker")))
            db.createStatement().use { statement ->
                statement.executeQuery("SELECT id, input, total, kind, chat_key, label, action, talker FROM usage_event")
                    .use { row ->
                        assertTrue(row.next())
                        assertEquals("legacy", row.getString("id"))
                        assertEquals(100L, row.getLong("input"))
                        assertEquals(120L, row.getLong("total"))
                        assertEquals("GROUP", row.getString("kind"))
                        assertEquals("stable-chat-key", row.getString("chat_key"))
                        assertEquals("项目群", row.getString("label"))
                        assertEquals("帮我回", row.getString("action"))
                        assertEquals("", row.getString("talker"))
                        assertTrue(!row.next())
                    }
            }
        }
    }

    @Test fun legacyFallbackQueriesAndWritesKeepVersion2ColumnsReadable() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { db ->
            createVersion2(db)
            insertV2(db, "legacy")

            db.createStatement().use { statement ->
                statement.executeQuery("${UsageSql.fields(false)} ORDER BY at_ms").use { rows ->
                    assertTrue(rows.next())
                    assertEquals("legacy", rows.getString("id"))
                    assertEquals("", rows.getString("talker"))
                }
                statement.executeQuery(UsageSql.costFields(false)).use { rows -> assertTrue(rows.next()) }
            }
            insertV2(db, "new-without-talker")
            db.createStatement().use { statement ->
                statement.executeQuery("SELECT COUNT(*) FROM usage_event").use { rows ->
                    assertTrue(rows.next())
                    assertEquals(2L, rows.getLong(1))
                }
            }
        }
    }
}
