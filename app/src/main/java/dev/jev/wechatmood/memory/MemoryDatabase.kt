package dev.jev.wechatmood.memory

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.io.Closeable

/** A small SQL boundary also exercised by the existing sqlite-jdbc offline test dependency. */
internal interface MemorySqlConnection : Closeable {
    fun execute(sql: String, args: List<Any?> = emptyList())
    fun query(sql: String, args: List<String> = emptyList()): List<List<String?>>
    fun <T> transaction(block: () -> T): T
}

internal object MemorySql {
    const val VERSION = 3
    val upgradeTo2 = listOf(
        "ALTER TABLE fact ADD COLUMN important INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE fact ADD COLUMN longTerm INTEGER",
    )
    val upgradeTo3 = listOf(
        "ALTER TABLE fact ADD COLUMN wxid TEXT",
        "CREATE INDEX IF NOT EXISTS fact_wxid ON fact(wxid, time)",
    )

    fun upgrade(oldVersion: Int, newVersion: Int): List<String> {
        require(oldVersion in 1..VERSION && newVersion in oldVersion..VERSION)
        return buildList {
            if (oldVersion < 2 && newVersion >= 2) addAll(upgradeTo2)
            if (oldVersion < 3 && newVersion >= 3) addAll(upgradeTo3)
        }
    }

    val create = listOf(
        """CREATE TABLE IF NOT EXISTS contact (
            talkerHash TEXT NOT NULL PRIMARY KEY, name TEXT NOT NULL, alias TEXT NOT NULL,
            account TEXT NOT NULL, talker TEXT NOT NULL, captureSince INTEGER,
            styleCaptureSince INTEGER, profileCaptureSince INTEGER, processedUpTo INTEGER NOT NULL,
            lastBatchUpTo INTEGER NOT NULL, lastBatchAt INTEGER NOT NULL,
            factCount INTEGER NOT NULL, sortAt INTEGER NOT NULL, visible INTEGER NOT NULL)""",
        """CREATE TABLE IF NOT EXISTS fact (
            contact TEXT NOT NULL REFERENCES contact(talkerHash) ON DELETE CASCADE,
            factKey TEXT NOT NULL, topic TEXT NOT NULL, text TEXT NOT NULL, manual INTEGER NOT NULL,
            time INTEGER NOT NULL, messageId INTEGER NOT NULL, support INTEGER NOT NULL,
            payload TEXT NOT NULL, position INTEGER NOT NULL, important INTEGER NOT NULL DEFAULT 0,
            longTerm INTEGER, wxid TEXT, PRIMARY KEY(contact, factKey))""",
        "CREATE INDEX IF NOT EXISTS fact_contact_time ON fact(contact, time)",
        "CREATE INDEX IF NOT EXISTS fact_contact_topic ON fact(contact, topic)",
        "CREATE INDEX IF NOT EXISTS fact_wxid ON fact(wxid, time)",
        // talkerHash's primary-key index is the required unique contact(talkerHash) index.
        "CREATE INDEX IF NOT EXISTS contact_list_order ON contact(visible, sortAt DESC, talkerHash)",
        """CREATE TABLE IF NOT EXISTS style (
            contact TEXT NOT NULL PRIMARY KEY REFERENCES contact(talkerHash) ON DELETE CASCADE,
            ownStyle TEXT NOT NULL, updatedAt INTEGER NOT NULL)""",
        """CREATE TABLE IF NOT EXISTS retired (
            contact TEXT NOT NULL REFERENCES contact(talkerHash) ON DELETE CASCADE,
            retiredKey TEXT NOT NULL, time INTEGER NOT NULL, position INTEGER NOT NULL,
            PRIMARY KEY(contact, retiredKey))""",
        """CREATE TABLE IF NOT EXISTS contact_state (
            contact TEXT NOT NULL PRIMARY KEY REFERENCES contact(talkerHash) ON DELETE CASCADE,
            document TEXT NOT NULL, bookTemplate TEXT)""",
        """CREATE TABLE IF NOT EXISTS contact_index (
            contact TEXT NOT NULL REFERENCES contact(talkerHash) ON DELETE CASCADE,
            track TEXT NOT NULL, pending INTEGER NOT NULL, status TEXT NOT NULL,
            lastOrganized INTEGER NOT NULL, hasSupplement INTEGER NOT NULL, notice TEXT NOT NULL,
            previewId TEXT NOT NULL, styleChars INTEGER NOT NULL, stylePreview TEXT NOT NULL,
            PRIMARY KEY(contact, track))""",
        "CREATE TABLE IF NOT EXISTS memory_meta (key TEXT NOT NULL PRIMARY KEY, value TEXT NOT NULL)",
    )

    fun summaries(track: LearningTrack) = """SELECT c.talkerHash, c.name, c.alias, c.account, c.talker,
        c.factCount, COALESCE(c.${track.captureField}, c.captureSince, ?),
        i.pending, i.status, i.lastOrganized, i.hasSupplement, i.notice, i.previewId, i.styleChars, i.stylePreview
        FROM contact c JOIN contact_index i ON i.contact = c.talkerHash AND i.track = ?
        WHERE c.visible = 1 ORDER BY c.sortAt DESC, c.talkerHash"""
}

/** Only the module process opens this file; host processes keep using the Provider channels. */
internal class MemoryDatabase(context: Context) : SQLiteOpenHelper(context, FILE, null, MemorySql.VERSION) {
    init { setWriteAheadLoggingEnabled(true) }

    override fun onConfigure(db: SQLiteDatabase) {
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) { MemorySql.create.forEach(db::execSQL) }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        MemorySql.upgrade(oldVersion, newVersion).forEach(db::execSQL)
    }

    fun store(): SqliteMemoryStore {
        // Open now, so an open/create failure is caught before this backend is selected.
        val db = writableDatabase
        return SqliteMemoryStore(object : MemorySqlConnection {
            override fun execute(sql: String, args: List<Any?>) {
                if (args.isEmpty()) db.execSQL(sql) else db.execSQL(sql, args.toTypedArray())
            }
            override fun query(sql: String, args: List<String>): List<List<String?>> =
                db.rawQuery(sql, args.toTypedArray()).use { cursor -> buildList {
                    while (cursor.moveToNext()) add((0 until cursor.columnCount).map {
                        if (cursor.isNull(it)) null else cursor.getString(it)
                    })
                } }
            override fun <T> transaction(block: () -> T): T {
                db.beginTransactionNonExclusive()
                try {
                    val result = block()
                    db.setTransactionSuccessful()
                    return result
                } finally { db.endTransaction() }
            }
            override fun close() = this@MemoryDatabase.close()
        })
    }

    companion object { const val FILE = "yanwai_memory.db" }
}
