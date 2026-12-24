package dev.jev.wechatmood.memory

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.lang.reflect.Proxy
import java.sql.DriverManager

class MemoryDatabaseTest {
    @get:Rule val folder = TemporaryFolder()
    private val global = 100L
    private val start = 10_000L
    private val key = "book.contact-a"

    private class Jdbc(file: File, initialize: Boolean = true) : MemorySqlConnection {
        private val connection = DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}")
        val queries = mutableListOf<String>()
        val writes = mutableListOf<String>()
        var reject: ((String) -> Boolean)? = null
        var transactions = 0
            private set
        init {
            execute("PRAGMA foreign_keys = ON")
            execute("PRAGMA journal_mode = WAL")
            if (initialize) transaction { MemorySql.create.forEach { execute(it) } }
        }
        override fun execute(sql: String, args: List<Any?>) {
            if (reject?.invoke(sql) == true) throw IOException("injected SQL failure")
            writes.add(sql)
            connection.prepareStatement(sql).use { statement ->
                args.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
                statement.execute()
            }
        }
        override fun query(sql: String, args: List<String>): List<List<String?>> {
            queries.add(sql)
            connection.prepareStatement(sql).use { statement ->
                args.forEachIndexed { index, value -> statement.setString(index + 1, value) }
                statement.executeQuery().use { cursor -> return buildList {
                    while (cursor.next()) add((1..cursor.metaData.columnCount).map { cursor.getString(it) })
                } }
            }
        }
        override fun <T> transaction(block: () -> T): T {
            check(connection.autoCommit) { "Nested transaction" }
            connection.autoCommit = false
            transactions++
            try {
                val result = block()
                connection.commit()
                return result
            } catch (error: Exception) {
                connection.rollback()
                throw error
            } finally { connection.autoCommit = true }
        }
        override fun close() = connection.close()
    }

    /** Exercise the real SharedPreferences adapter without adding an Android test dependency. */
    private class Prefs(seed: Map<String, Any> = emptyMap()) {
        val values = seed.toMutableMap()
        var rowsReads = 0
        var failCommit = false
        val api: SharedPreferences = proxy(SharedPreferences::class.java) { method, args ->
            when (method) {
                "getAll" -> { rowsReads++; values.toMap() }
                "getString" -> values[args[0]] ?: args[1]
                "getStringSet" -> (values[args[0]] as? Set<*>)?.toSet() ?: args[1]
                "edit" -> editor()
                else -> error("Unexpected preferences call: $method")
            }
        }
        private fun editor(): SharedPreferences.Editor {
            val changes = mutableMapOf<String, Any?>()
            lateinit var edit: SharedPreferences.Editor
            edit = proxy(SharedPreferences.Editor::class.java) { method, args ->
                when (method) {
                    "putString", "putStringSet" -> { changes[args[0] as String] = args[1]; edit }
                    "remove" -> { changes[args[0] as String] = null; edit }
                    "commit" -> if (failCommit) false else {
                        changes.forEach { (key, value) -> if (value == null) values.remove(key) else values[key] = value }
                        true
                    }
                    else -> error("Unexpected editor call: $method")
                }
            }
            return edit
        }
        companion object {
            private fun <T : Any> proxy(type: Class<T>, call: (String, Array<out Any?>) -> Any?): T = requireNotNull(type.cast(
                Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args -> call(method.name, args ?: emptyArray()) }))
        }
    }

    private fun backend(prefs: Prefs, db: Jdbc, time: () -> Long = { start }, logs: MutableList<String> = mutableListOf()) =
        MemoryBackend(PreferenceMemoryStore(prefs.api), { SqliteMemoryStore(db) }, { global }, time, logs::add)

    private fun fact(id: Long, topic: String = "主题$id") = MemoryFact(topic, "喜欢清淡饮食$id", "我喜欢清淡饮食$id", "对方", id, id * 1000,
        manual = id % 2 == 0L, support = 3, supportIds = setOf(id, id + 100, id + 200),
        proposal = MemoryMessage(id - 1, id * 1000 - 1, "我", "这周一起吃饭？"),
        question = MemoryMessage(id - 2, id * 1000 - 2, "我", "有什么偏好？"))

    private fun legacyRow(): JSONObject {
        val kept = fact(12)
        val forgotten = fact(13)
        val book = MemoryBook(linkedMapOf(kept.key to kept, forgotten.key to forgotten))
        book.processed.record((1L..2200L).toList())
        book.forget(forgotten.key, now = 50_000)
        book.pending[kept.key] = MemoryChange(kept.copy(text = "有待确认的新结论"))
        val row = JSONObject().put("talker", "wxid_a").put("name", "联系人甲").put("alias", "甲")
            .put("account", "account-a").put("captureSince", 200L).put("styleCaptureSince", -400L)
            .put("updated", 6000L).put("lastOrganized", 5000L).put("styleLastOrganized", 4000L)
            .put("ownStyle", "短句，语气轻松").put("ownSamples", JSONArray(listOf("这样就好呀", "周末一起去吧")))
            .put("styleProcessed", JSONObject().put("seenRecent", JSONArray(listOf(99L, 90L)))
                .put("processedUpTo", 99).put("olderProcessedIds", JSONArray(listOf(1L, -5))))
            .put("learning", JSONObject().put("pending", JSONArray()).put("status", "等待整理"))
            .put("lastNotice", "已跳过图片").put("profileTidyHistorySkipped", 2)
            .put("profileTidyHistoryCheckpoint", BatchCheckpoint(2100, 7000, 2, 4, 2200).json())
            .put("futureExtension", JSONObject().put("unknown", JSONArray(listOf("保留", 3))))
        MemoryStorage.storeBook(row, book)
        // A book emitted by an older version can carry processing state inside the nested string.
        val storedBook = JSONObject(row.getString("book")).put("futureBookField", true)
        row.put("book", storedBook.toString(2))
        return row
    }

    private fun contents(value: Any): Any = when (value) {
        is JSONObject -> value.keys().asSequence().associateWith { contents(value.get(it)) }
        is JSONArray -> (0 until value.length()).map { contents(value.get(it)) }
        else -> value
    }
    private fun decoded(row: JSONObject): Any = contents(JSONObject(row.toString()).apply {
        optString("book").takeIf { it.isNotEmpty() }?.let { raw ->
            val book = JSONObject(raw)
            book.optJSONArray("facts")?.let { facts ->
                for (index in 0 until facts.length()) facts.optJSONObject(index)?.apply {
                    // These are the intentional additive fields introduced by the transactional semantic migration.
                    remove("fact_id")
                    remove("validity")
                }
            }
            put("book", book)
        }
    })

    @Test fun migratesLegacyPreferencesAndPreservesRetiredAndSeenRecent() {
        val row = legacyRow()
        val original = row.toString()
        val prefs = Prefs(mapOf(key to original, "preview_after_tidy" to false))
        val db = Jdbc(folder.newFile())
        val store = backend(prefs, db)
        store.migrateIfNeeded()
        val restored = requireNotNull(store.row(key))
        assertEquals(decoded(row), decoded(restored))
        val before = MemoryStorage.book(row)
        val after = MemoryStorage.book(restored)
        assertEquals(before.facts, after.facts)
        assertEquals(before.retired, after.retired)
        assertEquals(before.pending, after.pending)
        assertEquals(before.processed.seenRecent.toList(), after.processed.seenRecent.toList())
        assertEquals(before.processed.through(Long.MAX_VALUE), after.processed.through(Long.MAX_VALUE))
        assertEquals(2200, after.processed.count)
        assertTrue(1L in after.processed)
        assertEquals(2200L, after.processed.processedUpTo)
        val forgotten = fact(13)
        assertTrue(after.apply(listOf(MemoryChange(forgotten.copy(topic = "重命名主题"))), emptyList(), fromStart = true).isEmpty())
        assertEquals(original, prefs.values[key])
        assertEquals(listOf("1"), db.query("SELECT COUNT(*) FROM fact").single())
        assertEquals(listOf("2"), db.query("SELECT COUNT(*) FROM retired").single())
        assertEquals(listOf("200", null, "-400", "2200", "2100", "7000"), db.query(
            "SELECT captureSince, profileCaptureSince, styleCaptureSince, processedUpTo, lastBatchUpTo, lastBatchAt FROM contact").single())
        assertEquals(listOf("短句，语气轻松", "6000"), db.query("SELECT ownStyle, updatedAt FROM style").single())
        assertEquals(false, prefs.values["preview_after_tidy"])
        store.close()
    }

    @Test fun importsLegacyRowsAndRoundTripsReviewTraceInsideFactPayload() {
        val original = fact(13, "近期打算").copy(reviews = listOf(FactReview(
            FactReviewState.STALE, FactReviewOrigin.MODEL, 80_000, 70_000, "batch-review",
            "本轮原话表明计划有变化", listOf(MemoryMessage(70, 70_000, "对方", "后来计划改了")))))
        val row = JSONObject().put("talker", "wxid_a").put("name", "联系人甲").put("account", "account-a")
        MemoryStorage.storeBook(row, MemoryBook(mutableMapOf(original.key to original)))
        val prefs = Prefs(mapOf(key to row.toString()))
        val db = Jdbc(folder.newFile())
        val store = backend(prefs, db)
        store.migrateIfNeeded()
        val restored = MemoryStorage.book(requireNotNull(store.row(key))).facts.getValue(original.key)
        assertEquals(original.reviews, restored.reviews)
        assertEquals(FactFreshness.STALE, MemoryFreshness.info(restored, 90_000).state)
        assertEquals(FactValidity.PLAN, MemoryFreshness.classify(restored))
        assertEquals("3", db.query("SELECT value FROM memory_meta WHERE key='fact_semantics'").single().single())
        store.close()
    }

    @Test fun confirmedAgreementTodoAndCalendarDateSurviveSqliteReopen() {
        val sourceTime = 1_700_000_000_000L
        val modelSuggestedDate = sourceTime + 3 * 86_400_000L
        val fact = MemoryFact("搬家约定", "约好帮忙搬家", "周五我可以帮你搬家", "对方", 202,
            sourceTime, proposal = MemoryMessage(201, sourceTime - 60_000, "我", "周五一起搬家"),
            validity = FactValidity.AGREEMENT,
            evidenceSources = listOf(FactEvidenceSource(202, sourceTime, "对方", "周五我可以帮你搬家")),
            dueAt = modelSuggestedDate, dueAtFromModel = true, dueAllDay = true)
        val row = MemoryStorage.storeBook(JSONObject().put("account", "account-a").put("talker", "wxid_a"),
            MemoryBook(mutableMapOf(fact.key to fact)))
        val candidate = AgreementRadar.candidates(row, sourceTime + 1_000, java.time.ZoneId.of("UTC")).single()
        val dueAt = sourceTime + 86_400_000L
        val todo = AgreementRadar.decide(row, candidate, AgreementStatus.TODO, dueAt, allDay = true,
            now = sourceTime + 2_000)
        val file = folder.newFile()
        SqliteMemoryStore(Jdbc(file)).use { it.save(key, row, global) }

        SqliteMemoryStore(Jdbc(file)).use { reopened ->
            val restored = requireNotNull(reopened.read(key))
            assertEquals(listOf(todo), AgreementRadar.saved(restored))
            assertEquals(todo, AgreementEntry.read(todo.json()))
            assertEquals(dueAt, AgreementRadar.saved(restored).single().dueAt)
            assertEquals("对方", AgreementRadar.saved(restored).single().fact.speaker)
            assertEquals(modelSuggestedDate, AgreementRadar.saved(restored).single().fact.dueAt)
            assertTrue(AgreementRadar.saved(restored).single().fact.dueAtFromModel)
        }
    }

    @Test fun v1SqliteSchemaUpgradeAddsPriorityFieldsAndPreservesExistingFacts() {
        val db = Jdbc(folder.newFile(), initialize = false)
        db.execute("""CREATE TABLE fact (
            contact TEXT NOT NULL, factKey TEXT NOT NULL, topic TEXT NOT NULL, text TEXT NOT NULL,
            manual INTEGER NOT NULL, time INTEGER NOT NULL, messageId INTEGER NOT NULL,
            support INTEGER NOT NULL, payload TEXT NOT NULL, position INTEGER NOT NULL,
            PRIMARY KEY(contact, factKey))""")
        db.execute("""INSERT INTO fact(contact, factKey, topic, text, manual, time, messageId, support, payload, position)
            VALUES ('book.1', 'legacy', '饮食', '不吃辣', 0, 1234, 5, 2, '{}', 0)""")

        MemorySql.upgrade(1, MemorySql.VERSION).forEach(db::execute)

        assertEquals(listOf("0", null, null), db.query("SELECT important, longTerm, wxid FROM fact WHERE factKey='legacy'").single())
        assertEquals(listOf("important", "longTerm", "wxid"), db.query("PRAGMA table_info(fact)")
            .mapNotNull { it[1] }.filter { it in setOf("important", "longTerm", "wxid") })
        assertTrue(db.query("SELECT name FROM sqlite_master WHERE type='index' AND name='fact_wxid'").isNotEmpty())
        db.close()
    }

    @Test fun v2SqliteUpgradeAddsWxidWithoutChangingExistingFactRows() {
        val db = Jdbc(folder.newFile(), initialize = false)
        db.execute("""CREATE TABLE fact (
            contact TEXT NOT NULL, factKey TEXT NOT NULL, topic TEXT NOT NULL, text TEXT NOT NULL,
            manual INTEGER NOT NULL, time INTEGER NOT NULL, messageId INTEGER NOT NULL,
            support INTEGER NOT NULL, payload TEXT NOT NULL, position INTEGER NOT NULL,
            important INTEGER NOT NULL DEFAULT 0, longTerm INTEGER, PRIMARY KEY(contact, factKey))""")
        db.execute("""INSERT INTO fact(contact, factKey, topic, text, manual, time, messageId, support, payload, position)
            VALUES ('book.1', 'legacy', '饮食', '喜欢清淡', 0, 1234, 5, 2, '{}', 0)""")

        MemorySql.upgrade(2, MemorySql.VERSION).forEach(db::execute)

        assertEquals(listOf("喜欢清淡", null), db.query("SELECT text, wxid FROM fact WHERE factKey='legacy'").single())
        assertTrue(db.query("SELECT name FROM sqlite_master WHERE type='index' AND name='fact_wxid'").isNotEmpty())
        db.close()
    }

    @Test fun legacyGroupFactWithoutWxidIsBackfilledAndReadableAfterImport() {
        val legacy = MemoryFact("居住地", "wxid_member_1234：现居杭州", "我现在住杭州",
            "群成员 · wxid_member_1234", 17, 17_000, factId = "member-home")
        val row = JSONObject().put("talker", "room@chatroom").put("account", "account-scope").put("name", "老群")
        MemoryStorage.storeBook(row, MemoryBook(mutableMapOf(legacy.key to legacy)))
        val root = JSONObject(row.getString("book"))
        root.getJSONArray("facts").getJSONObject(0).remove("wxid")
        row.put("book", root.toString())
        val prefs = Prefs(mapOf(key to row.toString()))
        val db = Jdbc(folder.newFile())

        backend(prefs, db).also { store ->
            store.migrateIfNeeded()
            val restored = requireNotNull(store.row(key))
            val fact = MemoryStorage.book(restored).facts.values.single()
            assertEquals("wxid_member_1234", fact.wxid)
            assertEquals("wxid_member_1234", db.query("SELECT wxid FROM fact WHERE contact=?", listOf(key)).single().single())
            assertEquals("老群", restored.getString("name"))
            store.close()
        }
    }

    @Test fun manuallyCreatedPriorityFieldsRoundTripThroughSqliteFactRows() {
        val id = java.util.UUID.randomUUID().toString()
        val manual = ManualProfileFact.add(MemoryBook(), id, "边界", "不接语音电话", important = true,
            longTerm = false, now = start)
        val row = MemoryStorage.storeBook(JSONObject().put("account", "test").put("profileCaptureSince", 1),
            MemoryBook(mutableMapOf(manual.key to manual)))
        val file = folder.newFile()
        SqliteMemoryStore(Jdbc(file)).use { it.save(key, row, global) }
        SqliteMemoryStore(Jdbc(file)).use { store ->
            val restored = MemoryStorage.book(requireNotNull(store.read(key))).facts.getValue(manual.key)
            assertEquals(manual, restored)
            assertEquals(listOf("1", "0", "0"), Jdbc(file).use {
                it.query("SELECT important, longTerm, support FROM fact WHERE factKey=?", listOf(manual.key)).single()
            })
        }
    }

    @Test fun repeatedMigrationAndReopenNeverImportBackupTwice() {
        val file = folder.newFile()
        val prefs = Prefs(mapOf(key to legacyRow().toString()))
        backend(prefs, Jdbc(file)).also { store ->
            store.migrateIfNeeded()
            store.migrateIfNeeded()
            val row = requireNotNull(store.row(key)).put("alias", "数据库内的新名称")
            assertTrue(store.save(key, row))
            store.close()
        }
        val db = Jdbc(file)
        backend(prefs, db).also { store ->
            store.migrateIfNeeded()
            store.migrateIfNeeded()
            assertEquals("数据库内的新名称", store.row(key)?.getString("alias"))
            assertEquals(listOf("1"), db.query("SELECT COUNT(*) FROM contact").single())
            assertEquals(listOf("1"), db.query("SELECT COUNT(*) FROM fact").single())
            assertEquals(listOf("2"), db.query("SELECT COUNT(*) FROM retired").single())
            assertEquals(listOf("2"), db.query("SELECT COUNT(*) FROM contact_index").single())
            store.close()
        }
    }

    @Test fun sqliteOpenFailureFallsBackToUsablePreferencesAndLogsOnce() {
        val prefs = Prefs(mapOf(key to legacyRow().toString()))
        val logs = mutableListOf<String>()
        var opens = 0
        val store = MemoryBackend(PreferenceMemoryStore(prefs.api), { opens++; throw IOException("cannot open") },
            { global }, { start }, logs::add)
        store.migrateIfNeeded()
        store.migrateIfNeeded()
        val row = requireNotNull(store.row(key))
        val book = MemoryStorage.book(row)
        val expected = book.facts.values.single()
        assertTrue(book.correct(listOf(FactEdit(expected, "用户回退期间的修正"))))
        assertTrue(store.save(key, MemoryStorage.storeBook(row, book)))
        assertEquals("用户回退期间的修正", MemoryStorage.book(requireNotNull(store.row(key))).facts.values.single().text)
        assertEquals(1, store.summaries(LearningTrack.PROFILE).single().factCount)
        assertEquals(setOf(key), PreferenceMemoryStore(prefs.api).dirtyKeys())
        assertEquals(listOf("MEMORY_SQLITE_FALLBACK IOException"), logs)
        assertEquals(1, opens)
        store.close()
    }

    @Test fun importFailureRollsBackEveryContactAndRetriesWithoutDuplicates() {
        val file = folder.newFile()
        val raw = legacyRow().toString()
        val prefs = Prefs(linkedMapOf(key to raw, "book.second" to raw))
        val db = Jdbc(file)
        var inserted = 0
        db.reject = { sql -> sql.contains("INSERT OR REPLACE INTO fact(") && ++inserted == 2 }
        val logs = mutableListOf<String>()
        backend(prefs, db, logs = logs).also { store ->
            store.migrateIfNeeded()
            assertEquals(raw, prefs.values[key])
            assertEquals(2, store.keys().size)
            assertEquals(1, logs.size)
            store.close()
        }
        val reopened = Jdbc(file)
        assertEquals(listOf("0"), reopened.query("SELECT COUNT(*) FROM contact").single())
        assertTrue(reopened.query("SELECT value FROM memory_meta WHERE key='imported_at'").isEmpty())
        backend(prefs, reopened).also { store ->
            store.migrateIfNeeded()
            assertEquals(listOf("2"), reopened.query("SELECT COUNT(*) FROM contact").single())
            assertEquals(listOf("2"), reopened.query("SELECT COUNT(*) FROM fact").single())
            store.close()
        }
    }

    @Test fun backupIsRetainedForSevenDaysAndOnlyBookPreferencesAreCleaned() {
        val raw = legacyRow().toString()
        val prefs = Prefs(mapOf(key to raw, "preview_after_tidy" to false, "contact_learning_since" to global))
        var now = start
        val db = Jdbc(folder.newFile())
        val store = backend(prefs, db, { now })
        store.migrateIfNeeded()
        now += MemoryBackend.BACKUP_RETENTION_MS - 1
        store.migrateIfNeeded()
        assertEquals(raw, prefs.values[key])
        now++
        store.migrateIfNeeded()
        assertFalse(prefs.values.containsKey(key))
        assertEquals(false, prefs.values["preview_after_tidy"])
        assertEquals(global, prefs.values["contact_learning_since"])
        assertEquals("1", db.query("SELECT value FROM memory_meta WHERE key='backup_cleaned'").single().single())
        assertEquals(decoded(legacyRow()), decoded(requireNotNull(store.row(key))))
        store.close()
    }

    @Test fun fallbackEditsAfterMigrationAreReconciledBeforeSelectingSqlite() {
        val file = folder.newFile()
        val prefs = Prefs(mapOf(key to legacyRow().toString()))
        backend(prefs, Jdbc(file)).also { it.migrateIfNeeded(); it.close() }
        val fallback = MemoryBackend(PreferenceMemoryStore(prefs.api), { throw IOException("offline") },
            { global }, { start + 50 }, {})
        val row = requireNotNull(fallback.row(key)).put("alias", "回退时编辑")
        assertTrue(fallback.save(key, row))
        val added = JSONObject(legacyRow().toString()).put("name", "新联系人")
        assertTrue(fallback.save("book.added", added))
        backend(prefs, Jdbc(file), { start + 100 }).also { recovered ->
            recovered.migrateIfNeeded()
            assertEquals("回退时编辑", recovered.row(key)?.getString("alias"))
            assertEquals(2, recovered.keys().size)
            assertTrue(PreferenceMemoryStore(prefs.api).dirtyKeys().isEmpty())
            recovered.close()
        }
    }

    @Test fun failedBackupCleanupKeepsLiveDataAndCanRetry() {
        val raw = legacyRow().toString()
        val prefs = Prefs(mapOf(key to raw))
        var now = start
        val logs = mutableListOf<String>()
        val store = backend(prefs, Jdbc(folder.newFile()), { now }, logs)
        store.migrateIfNeeded()
        prefs.failCommit = true
        now += MemoryBackend.BACKUP_RETENTION_MS
        store.migrateIfNeeded()
        assertEquals(raw, prefs.values[key])
        assertEquals(decoded(legacyRow()), decoded(requireNotNull(store.row(key))))
        assertEquals(1, logs.size)
        assertTrue(logs.single().startsWith("MEMORY_SQLITE_BACKUP_CLEANUP_FAILED"))
        prefs.failCommit = false
        now += 60 * 60_000L
        store.migrateIfNeeded()
        assertFalse(prefs.values.containsKey(key))
        assertEquals(1, store.summaries(LearningTrack.PROFILE).single().factCount)
        store.close()
    }

    @Test fun malformedContactAbortsMigrationAndKeepsEveryLegacyPreference() {
        val raw = legacyRow().toString()
        val prefs = Prefs(linkedMapOf(key to raw, "book.damaged" to "{broken"))
        val file = folder.newFile()
        val logs = mutableListOf<String>()
        backend(prefs, Jdbc(file), logs = logs).also { store ->
            store.migrateIfNeeded()
            assertEquals(raw, prefs.values[key])
            assertEquals("{broken", prefs.values["book.damaged"])
            assertEquals(decoded(legacyRow()), decoded(requireNotNull(store.row(key))))
            assertEquals(1, logs.size)
            store.close()
        }
        Jdbc(file).use { db ->
            assertEquals(listOf("0"), db.query("SELECT COUNT(*) FROM contact").single())
            assertTrue(db.query("SELECT value FROM memory_meta WHERE key='imported_at'").isEmpty())
        }
    }

    @Test fun listQueriesOnlyScalarIndexFieldsAndDoesNotReadPreferencesAgain() {
        val row = legacyRow()
        val prefs = Prefs(mapOf(key to row.toString()))
        val db = Jdbc(folder.newFile())
        val store = backend(prefs, db)
        store.migrateIfNeeded()
        val reads = prefs.rowsReads
        db.queries.clear()
        val tx = db.transactions
        val summary = store.summaries(LearningTrack.PROFILE).single()
        assertEquals(MemoryContactSummary.from(key, row, LearningTrack.PROFILE, global), summary)
        assertEquals(reads, prefs.rowsReads)
        assertEquals(tx + 1, db.transactions)
        assertEquals(1, db.queries.size)
        val sql = db.queries.single()
        assertTrue(sql.contains("FROM contact c JOIN contact_index i"))
        for (largeField in listOf("contact_state", "FROM fact", "JOIN fact", "FROM style", "payload", "document", "bookTemplate", "ownStyle"))
            assertFalse("List touched $largeField", sql.contains(largeField))
        assertEquals(1, summary.factCount)
        assertEquals(5000, summary.lastOrganized)
        assertEquals("甲", summary.label)
        store.close()
    }

    @Test fun pendingPreviewRemainsConfirmableAfterJsonIsReconstructed() {
        val row = legacyRow()
        ProfileTidyPreview.begin(row, enabled = true)
        row.getJSONObject(ProfileTidyPreview.FIELD).getJSONObject("base").put("book", row.getString("book"))
        val working = ProfileTidyPreview.working(row)
        val book = MemoryStorage.book(working)
        val fact = book.facts.values.single()
        book.facts[fact.key] = fact.copy(text = "预览的新结论")
        ProfileTidyPreview.saveWorking(row, MemoryStorage.storeBook(working, book))
        ProfileTidyPreview.finish(row)
        val prefs = Prefs(mapOf(key to row.toString()))
        val store = backend(prefs, Jdbc(folder.newFile()))
        val restored = requireNotNull(store.row(key))
        assertEquals(decoded(row), decoded(restored))
        val preview = requireNotNull(ProfileTidyPreview.result(restored))
        assertEquals(preview.id, store.summaries(LearningTrack.PROFILE).single().previewId)
        assertTrue(ProfileTidyPreview.confirm(restored, preview.id, emptySet()))
        assertEquals("预览的新结论", MemoryStorage.book(restored).facts.values.single().text)
        store.close()
    }

    @Test fun legacyBookLocalProcessedStateAndIndependentTracksSurviveMigration() {
        val row = legacyRow()
        val book = MemoryStorage.book(row)
        val legacyBook = JSONObject(row.getString("book"))
        book.processed.write(legacyBook)
        legacyBook.put("seen", legacyBook.remove("seenRecent"))
        ProcessedMessages.clear(row)
        row.put("book", legacyBook.toString())
        val store = backend(Prefs(mapOf(key to row.toString())), Jdbc(folder.newFile()))
        val restored = requireNotNull(store.row(key))
        assertEquals(decoded(row), decoded(restored))
        assertEquals(book.processed.through(Long.MAX_VALUE), MemoryStorage.book(restored).processed.through(Long.MAX_VALUE))
        assertTrue(store.summaries(LearningTrack.PROFILE).single().captureEnabled)
        assertFalse(store.summaries(LearningTrack.STYLE).single().captureEnabled)
        MemoryStorage.clearTrack(restored, LearningTrack.PROFILE)
        assertTrue(store.save(key, restored))
        val cleared = requireNotNull(store.row(key))
        assertTrue(MemoryStorage.book(cleared).facts.isEmpty())
        assertFalse(cleared.has("book"))
        assertEquals("短句，语气轻松", cleared.getString("ownStyle"))
        assertTrue(99L in MemoryStorage.processed(cleared, LearningTrack.STYLE))
        assertEquals(0, store.summaries(LearningTrack.PROFILE).single().factCount)
        store.close()
    }

    @Test fun oneFactEditWritesOneFactAndFailureRollsBackFactAndIndex() {
        val row = JSONObject().put("account", "test").put("profileCaptureSince", 1)
        val facts = (1L..30).map { fact(it) }
        MemoryStorage.storeBook(row, MemoryBook(facts.associateBy { it.key }.toMutableMap()))
        val db = Jdbc(folder.newFile())
        val store = backend(Prefs(mapOf(key to row.toString())), db)
        val loaded = requireNotNull(store.row(key))
        val book = MemoryStorage.book(loaded)
        val first = book.facts.values.first()
        book.facts[first.key] = first.copy(text = "手动修改", manual = true)
        db.writes.clear()
        assertTrue(store.save(key, MemoryStorage.storeBook(loaded, book)))
        assertEquals(1, db.writes.count { it.contains("INSERT OR REPLACE INTO fact(") })
        assertEquals(30, MemoryStorage.book(requireNotNull(store.row(key))).facts.size)
        book.forget(first.key)
        db.reject = { it.contains("INSERT OR REPLACE INTO contact_index(") }
        assertThrows(IOException::class.java) { store.save(key, MemoryStorage.storeBook(loaded, book)) }
        db.reject = null
        assertEquals(30, store.summaries(LearningTrack.PROFILE).single().factCount)
        assertEquals("手动修改", MemoryStorage.book(requireNotNull(store.row(key))).facts[first.key]?.text)
        store.close()
    }

    @Test fun skippedEvidenceReviewAndProcessedWatermarkSurviveSqliteReopen() {
        val file = folder.newFile()
        val row = JSONObject().put("account", "test").put("name", "联系人").put("lastOrganized", start)
        val candidate = UnconfirmedProfileFact("skipped-300", "居住地", "现居杭州", setOf(300L))
        ProfileEvidenceReview.record(row, listOf(candidate))
        MemoryStorage.applyProfileBatch(row, emptyList(), (1L..300L).toList(), start, false)
        SqliteMemoryStore(Jdbc(file)).use { it.save(key, row, global) }
        SqliteMemoryStore(Jdbc(file)).use { store ->
            val restored = requireNotNull(store.read(key))
            assertEquals(listOf(candidate), ProfileEvidenceReview.read(restored))
            assertEquals(300L, MemoryStorage.processed(restored, LearningTrack.PROFILE).processedUpTo)
            assertTrue(MemoryStorage.book(restored).facts.isEmpty())
        }
    }

    @Test fun hundredContactsThirtyFactsHaveIndexedListAndBoundedWriteWork() {
        val rows = (1..100).associate { contact ->
            val facts = (1L..30).map { id -> fact(id).copy(text = "日常偏好".repeat(15), quote = "完整证据".repeat(20)) }
            "book.$contact" to MemoryStorage.storeBook(JSONObject().put("account", "test").put("name", "联系人$contact")
                .put("profileCaptureSince", global).put("lastOrganized", contact * 1000L),
                MemoryBook(facts.associateBy { it.key }.toMutableMap())).toString()
        }
        val db = Jdbc(folder.newFile())
        val store = backend(Prefs(rows), db)
        val importStarted = System.nanoTime()
        store.migrateIfNeeded()
        val importMs = (System.nanoTime() - importStarted) / 1_000_000.0
        assertEquals(listOf("3000"), db.query("SELECT COUNT(*) FROM fact").single())
        val plan = db.query("EXPLAIN QUERY PLAN " + MemorySql.summaries(LearningTrack.PROFILE), listOf(global.toString(), "PROFILE"))
            .joinToString("\n") { it.last().orEmpty() }
        assertTrue(plan, plan.contains("contact_list_order"))
        assertFalse(plan, plan.contains("TEMP B-TREE"))
        val indexNames = db.query("SELECT name FROM sqlite_master WHERE type='index'").map { it[0] }
        assertTrue(indexNames.containsAll(listOf("fact_contact_time", "fact_contact_topic", "contact_list_order")))
        val talkerIndex = db.query("PRAGMA index_list(contact)").first { it[2] == "1" }[1]
        assertEquals("talkerHash", db.query("PRAGMA index_info('$talkerIndex')").single()[2])
        val firstListStarted = System.nanoTime()
        assertEquals(100, store.summaries(LearningTrack.PROFILE).size)
        val firstListMs = (System.nanoTime() - firstListStarted) / 1_000_000.0
        repeat(10) { store.summaries(LearningTrack.PROFILE) }
        val lists = (1..30).map {
            val began = System.nanoTime()
            assertEquals(100, store.summaries(LearningTrack.PROFILE).size)
            (System.nanoTime() - began) / 1_000_000.0
        }.sorted()
        val saves = mutableListOf<Double>()
        val writes = (1..30).map { number ->
            // Include compatibility row read, fact edit and the complete transaction, not just an INSERT.
            val began = System.nanoTime()
            val row = requireNotNull(store.row("book.1"))
            val book = MemoryStorage.book(row)
            val existing = book.facts.values.first()
            book.facts[existing.key] = existing.copy(text = "用户编辑$number", manual = true)
            val saveStarted = System.nanoTime()
            assertTrue(store.save("book.1", MemoryStorage.storeBook(row, book)))
            saves.add((System.nanoTime() - saveStarted) / 1_000_000.0)
            (System.nanoTime() - began) / 1_000_000.0
        }.sorted()
        saves.sort()
        val sizes = rows.values.map { it.toByteArray(Charsets.UTF_8).size }
        println("MEMORY_BENCH contacts=100 facts=3000 legacy_bytes=${sizes.sum()} contact_bytes=${sizes.min()}..${sizes.max()} " +
            "import_ms=$importMs first_list_ms=$firstListMs " +
            "list_p50_ms=${lists[15]} list_p95_ms=${lists[28]} list_max_ms=${lists.last()} " +
            "save_p50_ms=${saves[15]} save_p95_ms=${saves[28]} save_max_ms=${saves.last()} " +
            "write_p50_ms=${writes[15]} write_p95_ms=${writes[28]} write_max_ms=${writes.last()}")
        store.close()
    }
}
