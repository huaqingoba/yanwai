package dev.jev.wechatmood.memory

import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable

/** All fields needed to render the list, without books, queues or full style text. */
internal data class MemoryContactSummary(
    val key: String, val label: String, val account: String, val talker: String, val rawName: String,
    val factCount: Int, val pending: Int, val styleChars: Int, val stylePreview: String,
    val status: String, val lastOrganized: Long, val hasSupplement: Boolean, val captureEnabled: Boolean,
    val group: Boolean, val notice: String, val previewId: String,
) {
    companion object {
        fun from(key: String, row: JSONObject, track: LearningTrack, global: Long,
            book: MemoryBook = MemoryStorage.book(row)): MemoryContactSummary? {
            val queues = LearningTrack.entries.map { row.optJSONObject(it.queueField) }
            if (book.facts.isEmpty() && queues.all {
                    (it?.optJSONArray("pending")?.length() ?: 0) == 0 &&
                        (it?.optJSONArray("supplement")?.length() ?: 0) == 0
                } && row.optString("ownStyle").isBlank() &&
                LearningTrack.entries.none { row.optLong(it.lastOrganizedField) > 0 || row.has(it.captureField) } &&
                !row.has("captureSince")) return null
            val talker = row.optString("talker")
            val name = row.optString("name")
            val queue = row.optJSONObject(track.queueField)
            val preview = if (track == LearningTrack.PROFILE) ProfileTidyPreview.result(row) else null
            val style = row.optString("ownStyle").trim()
            return MemoryContactSummary(key, row.optString("alias").ifBlank { name.ifBlank { talker } },
                row.getString("account"), talker, name, book.facts.size,
                queue?.optJSONArray("pending")?.length() ?: 0, style.length, style.take(48),
                preview?.let { "待确认写入 · ${it.summary}" } ?: queue?.optString("status").orEmpty(),
                row.optLong(track.lastOrganizedField), (queue?.optJSONArray("supplement")?.length() ?: 0) > 0,
                MemoryStorage.captureSince(track, global, row) > 0, talker.endsWith("@chatroom"),
                FullTidy.notice(row, track), preview?.id.orEmpty())
        }
    }
}

internal data class MemoryMigrationState(val importedAt: Long, val backupCleaned: Boolean)

/** Contact documents remain an in-memory compatibility boundary, never a prefs write in SQLite mode. */
internal class SqliteMemoryStore(private val db: MemorySqlConnection) : Closeable {
    private fun meta(key: String) = db.query("SELECT value FROM memory_meta WHERE key = ?", listOf(key)).firstOrNull()?.get(0)
    private fun putMeta(key: String, value: String) = db.execute(
        "INSERT OR REPLACE INTO memory_meta(key, value) VALUES (?, ?)", listOf(key, value))

    fun migrate(legacy: () -> Map<String, String>, dirty: Set<String>, now: Long, global: Long): MemoryMigrationState = db.transaction {
        val imported = meta("imported_at")?.toLong()
        val state = if (imported == null || dirty.isNotEmpty()) {
            // Import all-or-nothing. The completion marker commits with the last contact.
            val rows = legacy()
            val selected = if (imported == null) rows else rows.filterKeys { it in dirty }
            for ((key, raw) in selected) write(key, JSONObject(raw), global)
            putMeta("imported_at", now.toString())
            putMeta("backup_cleaned", "0")
            MemoryMigrationState(now, false)
        } else MemoryMigrationState(imported, meta("backup_cleaned") == "1")
        migrateFactSemantics(global)
        state
    }

    /** Record the additive fact payload contract atomically; old facts derive metadata on read. */
    private fun migrateFactSemantics(global: Long) {
        if ((meta("fact_semantics")?.toIntOrNull() ?: 0) >= FACT_SEMANTICS_VERSION) return
        val keys = db.query("SELECT talkerHash FROM contact ORDER BY talkerHash").map { requireNotNull(it[0]) }
        for (key in keys) readInTransaction(key)?.let { write(key, it, global) }
        putMeta("fact_semantics", FACT_SEMANTICS_VERSION.toString())
    }

    fun markBackupCleaned() = db.transaction { putMeta("backup_cleaned", "1") }
    fun keys(): List<String> = db.transaction {
        db.query("SELECT talkerHash FROM contact ORDER BY talkerHash").map { requireNotNull(it[0]) }
    }

    /** Only account-matched source documents with facts for these identifiers are loaded. */
    fun rowsForWxids(account: String, wxids: Set<String>): List<Pair<String, JSONObject>> = db.transaction {
        if (wxids.isEmpty()) return@transaction emptyList()
        val placeholders = wxids.joinToString(",") { "?" }
        val keys = db.query("SELECT DISTINCT c.talkerHash FROM contact c JOIN fact f ON f.contact = c.talkerHash " +
            "WHERE c.account = ? AND f.wxid IN ($placeholders) ORDER BY c.talkerHash", listOf(account) + wxids.sorted())
            .map { requireNotNull(it[0]) }
        keys.mapNotNull { key -> readInTransaction(key)?.let { key to it } }
    }

    fun read(key: String): JSONObject? = db.transaction { readInTransaction(key) }

    private fun readInTransaction(key: String): JSONObject? {
        val state = db.query("SELECT document, bookTemplate FROM contact_state WHERE contact = ?", listOf(key))
            .firstOrNull() ?: return null
        val row = JSONObject(requireNotNull(state[0]))
        state[1]?.let { template ->
            val book = JSONObject(template)
            book.put("facts", JSONArray(db.query("SELECT payload FROM fact WHERE contact = ? ORDER BY position", listOf(key))
                .map { JSONObject(requireNotNull(it[0])) }))
            book.put("retired", JSONObject().apply {
                for (entry in db.query("SELECT retiredKey, time FROM retired WHERE contact = ? ORDER BY position", listOf(key)))
                    put(requireNotNull(entry[0]), requireNotNull(entry[1]).toLong())
            })
            row.put("book", book.toString())
        }
        db.query("SELECT ownStyle FROM style WHERE contact = ?", listOf(key)).firstOrNull()?.let {
            row.put("ownStyle", requireNotNull(it[0]))
        }
        return row
    }

    fun save(key: String, row: JSONObject, global: Long) = db.transaction { write(key, row, global) }

    fun saveAll(rows: Map<String, JSONObject>, global: Long) = db.transaction {
        rows.forEach { (key, row) -> write(key, row, global) }
    }

    /** Opt-out clears queues and drafts atomically across every contact, including their indexes. */
    fun updateAll(global: Long, transform: (JSONObject) -> Unit) = db.transaction {
        val keys = db.query("SELECT talkerHash FROM contact ORDER BY talkerHash").map { requireNotNull(it[0]) }
        for (key in keys) {
            val row = requireNotNull(readInTransaction(key))
            transform(row)
            write(key, row, global)
        }
    }

    fun summaries(track: LearningTrack, global: Long): List<MemoryContactSummary> = db.transaction {
        db.query(MemorySql.summaries(track), listOf(global.toString(), track.name)).map { c ->
            fun string(i: Int) = requireNotNull(c[i])
            fun number(i: Int) = string(i).toLong()
            val talker = string(4)
            MemoryContactSummary(string(0), string(2).ifBlank { string(1).ifBlank { talker } }, string(3), talker,
                string(1), number(5).toInt(), number(7).toInt(), number(13).toInt(), string(14), string(8),
                number(9), number(10) != 0L, global > 0 && number(6) > 0, talker.endsWith("@chatroom"), string(11), string(12))
        }
    }

    private fun write(key: String, source: JSONObject, global: Long) {
        require(key.startsWith("book."))
        // Copy the outer object: only its book/style keys are removed below. Nested protocol state
        // is read under MemoryStorage's lock and is never mutated by this store.
        val row = JSONObject().apply { source.keys().forEach { put(it, source.get(it)) } }
        val template = row.optString("book").takeIf { it.isNotEmpty() }?.let(::JSONObject)
        val book = MemoryBook.fromJson(template, row) // Validate before recording a successful migration.
        val facts = template?.getJSONArray("facts")?.objects().orEmpty()
        require(facts.size == (template?.getJSONArray("facts")?.length() ?: 0))
        val parsed = book.facts.values.toList()
        val factKeys = book.facts.keys.toList()
        require(parsed.size == facts.size)
        val retired = template?.getJSONObject("retired")
        val profile = MemoryContactSummary.from(key, row, LearningTrack.PROFILE, global, book)
        val style = MemoryContactSummary.from(key, row, LearningTrack.STYLE, global, book)
        fun epoch(field: String): Long? = if (row.has(field)) row.getLong(field) else null
        val checkpoint = row.optJSONObject(LearningTrack.PROFILE.checkpointField)
        val contactValues = listOf(key, row.optString("name"), row.optString("alias"), row.optString("account"), row.optString("talker"),
            epoch("captureSince"), epoch("styleCaptureSince"), epoch("profileCaptureSince"), book.processed.processedUpTo,
            checkpoint?.optLong("lastBatchUpTo") ?: row.optLong("lastBatchUpTo"),
            checkpoint?.optLong("lastBatchAt") ?: row.optLong("lastBatchAt"), book.facts.size,
            maxOf(row.optLong("updated"), book.facts.values.maxOfOrNull { it.time } ?: 0), if (profile == null) 0 else 1)
        // Android 9 ships SQLite 3.22: use INSERT OR IGNORE + UPDATE, without newer UPSERT syntax
        // or REPLACE (which would cascade-delete every child row).
        db.execute("""INSERT OR IGNORE INTO contact(talkerHash, name, alias, account, talker, captureSince,
            styleCaptureSince, profileCaptureSince, processedUpTo, lastBatchUpTo, lastBatchAt, factCount, sortAt, visible)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""", contactValues)
        db.execute("""UPDATE contact SET name=?, alias=?, account=?, talker=?, captureSince=?, styleCaptureSince=?,
            profileCaptureSince=?, processedUpTo=?, lastBatchUpTo=?, lastBatchAt=?, factCount=?, sortAt=?, visible=?
            WHERE talkerHash=?""", contactValues.drop(1) + key)

        // Compare payload and position so one fact edit writes one fact row, not all facts.
        val oldFacts = db.query("SELECT factKey, payload, position FROM fact WHERE contact = ?", listOf(key))
            .associate { requireNotNull(it[0]) to (requireNotNull(it[1]) to requireNotNull(it[2]).toInt()) }.toMutableMap()
        facts.forEachIndexed { position, payload ->
            val sourceFact = parsed[position]
            val fact = sourceFact.copy(wxid = WxidProfiles.wxid(row, sourceFact))
            fact.wxid?.let { payload.put("wxid", it) } ?: payload.remove("wxid")
            val factKey = factKeys[position]
            val raw = payload.toString()
            if (oldFacts.remove(factKey) != (raw to position)) db.execute("""INSERT OR REPLACE INTO fact(
                contact, factKey, topic, text, manual, time, messageId, support, payload, position, important, longTerm, wxid)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                listOf(key, factKey, fact.topic, fact.text, if (fact.manual) 1 else 0, fact.time, fact.messageId, fact.support, raw, position,
                    if (fact.important) 1 else 0, fact.longTerm?.let { if (it) 1 else 0 }, fact.wxid))
        }
        oldFacts.keys.forEach { db.execute("DELETE FROM fact WHERE contact = ? AND factKey = ?", listOf(key, it)) }

        val oldRetired = db.query("SELECT retiredKey, time, position FROM retired WHERE contact = ?", listOf(key))
            .associate { requireNotNull(it[0]) to (requireNotNull(it[1]).toLong() to requireNotNull(it[2]).toInt()) }.toMutableMap()
        retired?.keys()?.asSequence()?.forEachIndexed { position, retiredKey ->
            val time = retired.getLong(retiredKey)
            if (oldRetired.remove(retiredKey) != (time to position)) db.execute(
                "INSERT OR REPLACE INTO retired(contact, retiredKey, time, position) VALUES (?, ?, ?, ?)", listOf(key, retiredKey, time, position))
        }
        oldRetired.keys.forEach { db.execute("DELETE FROM retired WHERE contact = ? AND retiredKey = ?", listOf(key, it)) }

        if (row.has("ownStyle")) {
            db.execute("INSERT OR REPLACE INTO style(contact, ownStyle, updatedAt) VALUES (?, ?, ?)",
                listOf(key, row.optString("ownStyle"), row.optLong("updated")))
            row.remove("ownStyle")
        } else db.execute("DELETE FROM style WHERE contact = ?", listOf(key))
        if (template != null) {
            template.put("facts", JSONArray()).put("retired", JSONObject())
            row.remove("book")
        }
        db.execute("INSERT OR REPLACE INTO contact_state(contact, document, bookTemplate) VALUES (?, ?, ?)",
            listOf(key, row.toString(), template?.toString()))
        for ((track, summary) in listOf(LearningTrack.PROFILE to profile, LearningTrack.STYLE to style)) {
            db.execute("""INSERT OR REPLACE INTO contact_index(contact, track, pending, status, lastOrganized,
                hasSupplement, notice, previewId, styleChars, stylePreview) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                listOf(key, track.name, summary?.pending ?: 0, summary?.status.orEmpty(), summary?.lastOrganized ?: 0,
                    if (summary?.hasSupplement == true) 1 else 0, summary?.notice.orEmpty(), summary?.previewId.orEmpty(),
                    summary?.styleChars ?: 0, summary?.stylePreview.orEmpty()))
        }
    }

    override fun close() = db.close()

    private companion object { const val FACT_SEMANTICS_VERSION = 3 }
}
