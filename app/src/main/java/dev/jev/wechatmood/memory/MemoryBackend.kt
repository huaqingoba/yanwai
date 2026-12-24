package dev.jev.wechatmood.memory

import android.content.SharedPreferences
import org.json.JSONObject

internal interface LegacyMemoryStore {
    fun rows(): Map<String, String>
    fun read(key: String): String?
    fun write(key: String, raw: String): Boolean
    fun writeAll(rows: Map<String, String>): Boolean
    fun dirtyKeys(): Set<String>
    fun acknowledgeDirty(): Boolean
    fun clearBackup(): Boolean
}

internal class PreferenceMemoryStore(private val prefs: SharedPreferences) : LegacyMemoryStore {
    override fun rows() = prefs.all.mapNotNull { (key, value) ->
        if (key.startsWith("book.") && value is String) key to value else null
    }.toMap()
    override fun read(key: String) = prefs.getString(key, null)
    override fun dirtyKeys() = prefs.getStringSet(DIRTY, emptySet()).orEmpty().toSet()
    override fun write(key: String, raw: String): Boolean = prefs.edit().putString(key, raw)
        .putStringSet(DIRTY, dirtyKeys() + key).commit()
    override fun writeAll(rows: Map<String, String>): Boolean = prefs.edit().apply {
        rows.forEach { (key, raw) -> putString(key, raw) }
        putStringSet(DIRTY, dirtyKeys() + rows.keys)
    }.commit()
    override fun acknowledgeDirty() = prefs.edit().remove(DIRTY).commit()
    override fun clearBackup(): Boolean {
        val edit = prefs.edit()
        prefs.all.keys.filter { it.startsWith("book.") }.forEach(edit::remove)
        return edit.remove(DIRTY).commit()
    }
    private companion object { const val DIRTY = "sqlite_pending_contacts" }
}

/** Selected once per process. Never hide a later write error by reading a stale legacy backup. */
internal class MemoryBackend(
    private val legacy: LegacyMemoryStore,
    private val open: () -> SqliteMemoryStore,
    private val global: () -> Long,
    private val now: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit,
) {
    private var selected = false
    private var sqlite: SqliteMemoryStore? = null
    private var migration: MemoryMigrationState? = null
    private var nextCleanupCheck = 0L

    fun migrateIfNeeded() {
        if (!selected) {
            var candidate: SqliteMemoryStore? = null
            try {
                candidate = open()
                val state = candidate.migrate(legacy::rows, legacy.dirtyKeys(), now(), global())
                // A failed acknowledgement keeps legacy authoritative, so replaying dirty keys is safe.
                check(legacy.acknowledgeDirty()) { "Migration acknowledgement failed" }
                migration = state
                sqlite = candidate
                selected = true
            } catch (error: Exception) {
                runCatching { candidate?.close() }
                selected = true
                log("MEMORY_SQLITE_FALLBACK ${error.javaClass.simpleName}")
            }
        }
        cleanupIfDue()
    }

    private fun cleanupIfDue() {
        val db = sqlite ?: return
        val state = migration ?: return
        val time = now()
        if (state.backupCleaned || time < nextCleanupCheck || time < state.importedAt ||
            time - state.importedAt < BACKUP_RETENTION_MS) return
        // Retry an I/O failure at most hourly, and keep the selected live backend usable.
        nextCleanupCheck = time + 60 * 60_000L
        try {
            db.keys() // Confirm this database is still readable before deleting any legacy backup.
            check(legacy.clearBackup()) { "Legacy backup cleanup failed" }
            db.markBackupCleaned()
            migration = state.copy(backupCleaned = true)
        } catch (error: Exception) {
            log("MEMORY_SQLITE_BACKUP_CLEANUP_FAILED ${error.javaClass.simpleName}")
        }
    }

    fun row(key: String): JSONObject? {
        migrateIfNeeded()
        val db = sqlite
        return if (db != null) db.read(key) else legacy.read(key)?.let(::JSONObject)
    }

    fun save(key: String, row: JSONObject): Boolean {
        migrateIfNeeded()
        // Keep encodeRow's existing normalization and side effects at the API boundary.
        val global = global()
        MemoryStorage.normalizeRow(row, global)
        val db = sqlite
        return if (db != null) { db.save(key, row, global); true } else legacy.write(key, row.toString())
    }

    fun saveAll(rows: Map<String, JSONObject>): Boolean {
        migrateIfNeeded()
        val global = global()
        rows.values.forEach { MemoryStorage.normalizeRow(it, global) }
        val db = sqlite
        return if (db != null) { db.saveAll(rows, global); true }
        else legacy.writeAll(rows.mapValues { it.value.toString() })
    }

    fun keys(): List<String> {
        migrateIfNeeded()
        return sqlite?.keys() ?: legacy.rows().keys.sorted()
    }

    fun rowsForWxids(account: String, wxids: Set<String>): List<Pair<String, JSONObject>> {
        migrateIfNeeded()
        val db = sqlite
        if (db != null) return db.rowsForWxids(account, wxids)
        return legacy.rows().mapNotNull { (key, raw) ->
            val row = JSONObject(raw)
            if (row.optString("account") != account) null else {
                val matches = MemoryStorage.book(row).facts.values.any { WxidProfiles.wxid(row, it) in wxids }
                if (matches) key to row else null
            }
        }
    }

    fun summaries(track: LearningTrack): List<MemoryContactSummary> {
        migrateIfNeeded()
        val global = global()
        return sqlite?.summaries(track, global) ?: legacy.rows().mapNotNull { (key, raw) ->
            val row = JSONObject(raw)
            MemoryContactSummary.from(key, row, track, global)?.let {
                it to maxOf(row.optLong("updated"), MemoryStorage.book(row).facts.values.maxOfOrNull { fact -> fact.time } ?: 0)
            }
        }.sortedByDescending { it.second }.map { it.first }
    }

    fun updateAll(transform: (JSONObject) -> Unit) {
        migrateIfNeeded()
        val db = sqlite
        if (db != null) db.updateAll(global()) { row ->
            transform(row)
            MemoryStorage.normalizeRow(row, global())
        } else for (key in keys()) {
            val row = row(key) ?: continue
            transform(row)
            check(save(key, row)) { "写入本地存储失败" }
        }
    }

    fun close() { sqlite?.close() }

    companion object { const val BACKUP_RETENTION_MS = 7L * 24 * 60 * 60_000L }
}
