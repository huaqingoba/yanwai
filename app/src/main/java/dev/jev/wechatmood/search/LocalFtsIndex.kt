package dev.jev.wechatmood.search

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import dev.jev.wechatmood.datatools.DataQuery
import dev.jev.wechatmood.datatools.MessageHit
import dev.jev.wechatmood.datatools.MessageOrder
import dev.jev.wechatmood.datatools.QueryPage
import dev.jev.wechatmood.datatools.WeChatDataRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import java.util.Locale

internal data class FtsDoc(
    val id: Long,
    val kind: String,
    val talker: String,
    val msgId: Long,
    val ts: Long,
    val text: String,
)

internal data class FtsHit(val doc: FtsDoc, val snippet: String)

internal data class FtsPage(
    val total: Long,
    val items: List<FtsHit>,
    val offset: Int,
    val hasMore: Boolean,
)

internal data class FtsRebuildProgress(val read: Int, val indexed: Int)

internal data class FtsRebuildResult(val read: Int, val indexed: Int)

internal data class FtsRow(val values: Map<String, Any?>)

internal interface FtsBackend : Closeable {
    fun execute(sql: String, args: List<Any?> = emptyList())
    fun query(sql: String, args: List<Any?> = emptyList()): List<FtsRow>
    fun <T> transaction(block: () -> T): T
}

internal fun bigram(text: String): String {
    val tokens = mutableListOf<String>()
    var index = 0
    while (index < text.length) {
        val codePoint = text.codePointAt(index)
        val count = Character.charCount(codePoint)
        when {
            Character.UnicodeScript.of(codePoint) == Character.UnicodeScript.HAN -> {
                val start = index
                index += count
                while (index < text.length) {
                    val next = text.codePointAt(index)
                    if (Character.UnicodeScript.of(next) != Character.UnicodeScript.HAN) break
                    index += Character.charCount(next)
                }
                val run = text.substring(start, index)
                val codePoints = run.codePoints().toArray().map { String(Character.toChars(it)) }
                if (codePoints.size == 1) tokens += codePoints
                else codePoints.windowed(2).forEach { tokens += it.joinToString(separator = "") }
            }
            Character.isLetterOrDigit(codePoint) -> {
                val start = index
                index += count
                while (index < text.length) {
                    val next = text.codePointAt(index)
                    if (!Character.isLetterOrDigit(next)) break
                    index += Character.charCount(next)
                }
                tokens += text.substring(start, index)
            }
            Character.isWhitespace(codePoint) || isPunctuation(codePoint) -> index += count
            else -> {
                tokens += String(Character.toChars(codePoint))
                index += count
            }
        }
    }
    return tokens.joinToString(" ")
}

internal fun queryTerms(query: String): List<String> = bigram(query)
    .split(Regex("\\s+"))
    .filter(String::isNotBlank)
    .distinct()

private fun isPunctuation(codePoint: Int): Boolean = when (Character.getType(codePoint)) {
    Character.CONNECTOR_PUNCTUATION.toInt(),
    Character.DASH_PUNCTUATION.toInt(),
    Character.START_PUNCTUATION.toInt(),
    Character.END_PUNCTUATION.toInt(),
    Character.INITIAL_QUOTE_PUNCTUATION.toInt(),
    Character.FINAL_QUOTE_PUNCTUATION.toInt(),
    Character.OTHER_PUNCTUATION.toInt() -> true
    else -> false
}

internal fun ftsMatchQuery(terms: List<String>): String = terms.joinToString(" AND ") {
    "\"${it.replace("\"", "\"\"")}\""
}

internal fun likePattern(term: String): String = "%${term.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")}%"

internal fun highlightSnippet(text: String, terms: List<String>, maxChars: Int = 240): String {
    if (text.isEmpty()) return text
    val lower = text.lowercase(Locale.ROOT)
    val match = terms.mapNotNull { term ->
        val at = lower.indexOf(term.lowercase(Locale.ROOT))
        if (at >= 0) at to term.length else null
    }.minByOrNull { it.first } ?: return text.take(maxChars)
    val windowStart = (match.first - 72).coerceAtLeast(0)
    val windowEnd = (match.first + match.second + 168).coerceAtMost(text.length).coerceAtMost(windowStart + maxChars)
    val selected = text.substring(windowStart, windowEnd)
    val local = match.first - windowStart
    val marked = selected.substring(0, local) + "[" + selected.substring(local, local + match.second) + "]" +
        selected.substring(local + match.second)
    return (if (windowStart > 0) "…" else "") + marked + if (windowEnd < text.length) "…" else ""
}

internal class LocalFtsIndex internal constructor(private val backend: FtsBackend) : Closeable {
    companion object {
        const val DATABASE_NAME = "yanwai_fts.db"
        const val SOURCE_WECHAT_MESSAGE = "wechat_message"

        private const val CREATE_DOCS = """
            CREATE TABLE IF NOT EXISTS docs(
                id INTEGER PRIMARY KEY,
                kind TEXT,
                talker TEXT,
                msgId INTEGER,
                ts INTEGER,
                text TEXT,
                original_text TEXT NOT NULL DEFAULT ''
            )
        """
        private const val CREATE_FTS = "CREATE VIRTUAL TABLE IF NOT EXISTS docs_fts USING fts5(text, content='docs', content_rowid='id', tokenize='unicode61')"
        private const val CREATE_INSERT_TRIGGER = """
            CREATE TRIGGER IF NOT EXISTS docs_ai AFTER INSERT ON docs BEGIN
                INSERT INTO docs_fts(rowid, text) VALUES (new.id, new.text);
            END
        """
        private const val CREATE_DELETE_TRIGGER = """
            CREATE TRIGGER IF NOT EXISTS docs_ad AFTER DELETE ON docs BEGIN
                INSERT INTO docs_fts(docs_fts, rowid, text) VALUES ('delete', old.id, old.text);
            END
        """
        private const val CREATE_UPDATE_TRIGGER = """
            CREATE TRIGGER IF NOT EXISTS docs_au AFTER UPDATE ON docs BEGIN
                INSERT INTO docs_fts(docs_fts, rowid, text) VALUES ('delete', old.id, old.text);
                INSERT INTO docs_fts(rowid, text) VALUES (new.id, new.text);
            END
        """

        fun open(context: Context): LocalFtsIndex = LocalFtsIndex(
            AndroidFtsBackend(File(context.filesDir, DATABASE_NAME)))

        internal fun createDocsSqlForTest() = CREATE_DOCS
        internal fun createFtsSqlForTest() = CREATE_FTS
    }

    private var schemaEnsured = false
    private var fts5 = false

    val usesFts5: Boolean
        get() {
            ensureSchema()
            return fts5
        }

    @Synchronized
    fun ensureSchema() {
        if (schemaEnsured) return
        backend.execute(CREATE_DOCS)
        fts5 = try {
            backend.execute(CREATE_FTS)
            backend.execute(CREATE_INSERT_TRIGGER)
            backend.execute(CREATE_DELETE_TRIGGER)
            backend.execute(CREATE_UPDATE_TRIGGER)
            true
        } catch (_: Exception) {
            false
        }
        schemaEnsured = true
    }

    fun documentCount(): Long {
        ensureSchema()
        return backend.query("SELECT count(*) AS total FROM docs").firstOrNull()?.long("total") ?: 0L
    }

    fun upsert(docs: List<FtsDoc>) {
        ensureSchema()
        val unique = LinkedHashMap<Long, FtsDoc>()
        docs.forEach { unique[it.id] = it }
        if (unique.isEmpty()) return
        backend.transaction {
            unique.values.forEach { doc ->
                backend.execute(
                    "INSERT OR REPLACE INTO docs(id, kind, talker, msgId, ts, text, original_text) VALUES (?, ?, ?, ?, ?, ?, ?)",
                    listOf(doc.id, doc.kind, doc.talker, doc.msgId, doc.ts, bigram(doc.text), doc.text))
            }
        }
    }

    fun deleteSource(kind: String, talker: String? = null) {
        ensureSchema()
        require(kind.isNotBlank())
        if (talker.isNullOrBlank()) backend.execute("DELETE FROM docs WHERE kind = ?", listOf(kind))
        else backend.execute("DELETE FROM docs WHERE kind = ? AND talker = ?", listOf(kind, talker))
    }

    fun search(q: String, kind: String? = null, talker: String? = null, limit: Int = 50, offset: Int = 0): FtsPage {
        ensureSchema()
        require(q.isNotBlank()) { "搜索关键词不能为空" }
        require(limit in 1..200 && offset >= 0)
        val terms = queryTerms(q)
        if (terms.isEmpty()) return FtsPage(0, emptyList(), offset, false)
        val where = mutableListOf<String>()
        val args = mutableListOf<Any?>()
        if (fts5) {
            where += "docs_fts MATCH ?"
            args += ftsMatchQuery(terms)
        } else {
            terms.forEach {
                where += "d.text LIKE ? ESCAPE '\\'"
                args += likePattern(it)
            }
        }
        kind?.takeIf(String::isNotBlank)?.let { where += "d.kind = ?"; args += it }
        talker?.takeIf(String::isNotBlank)?.let { where += "d.talker = ?"; args += it }
        val from = if (fts5) "FROM docs_fts JOIN docs d ON d.id = docs_fts.rowid" else "FROM docs d"
        val predicate = where.joinToString(" AND ")
        val totalSql = "SELECT count(*) AS total $from WHERE $predicate"
        val total = backend.query(totalSql, args).firstOrNull()?.long("total") ?: 0L
        val itemArgs = args.toMutableList().apply { add(limit); add(offset) }
        val itemSql = if (fts5) {
            "SELECT d.id, d.kind, d.talker, d.msgId, d.ts, d.original_text, " +
                "snippet(docs_fts, 0, '[', ']', '…', 12) AS match_snippet " +
                "$from WHERE $predicate ORDER BY d.ts DESC, d.id DESC LIMIT ? OFFSET ?"
        } else {
            "SELECT d.id, d.kind, d.talker, d.msgId, d.ts, d.original_text " +
                "$from WHERE $predicate ORDER BY d.ts DESC, d.id DESC LIMIT ? OFFSET ?"
        }
        val items = backend.query(itemSql, itemArgs).map { row ->
            val text = row.string("original_text")
            val doc = FtsDoc(row.long("id"), row.string("kind"), row.string("talker"),
                row.long("msgId"), row.long("ts"), text)
            val snippet = row.stringOrNull("match_snippet")?.takeIf(String::isNotBlank)
                ?: highlightSnippet(text, terms)
            FtsHit(doc, snippet)
        }
        return FtsPage(total, items, offset, offset.toLong() + items.size < total)
    }

    suspend fun rebuildFromWeChatMessages(
        repo: WeChatDataRepository,
        talker: String? = null,
        startTimeSec: Long? = null,
        endTimeSec: Long? = null,
        batchSize: Int = 100,
        onProgress: (FtsRebuildProgress) -> Unit = {},
    ): FtsRebuildResult = rebuildFromPages(
        pageSource = { query -> repo.messages(query) },
        talker = talker,
        startTimeSec = startTimeSec,
        endTimeSec = endTimeSec,
        batchSize = batchSize,
        onProgress = onProgress)

    internal suspend fun rebuildFromPages(
        pageSource: suspend (DataQuery) -> QueryPage<MessageHit>,
        talker: String? = null,
        startTimeSec: Long? = null,
        endTimeSec: Long? = null,
        batchSize: Int = 100,
        onProgress: (FtsRebuildProgress) -> Unit = {},
    ): FtsRebuildResult = withContext(Dispatchers.IO) {
        ensureSchema()
        val normalizedTalker = talker?.trim()?.takeIf(String::isNotEmpty)
        deleteSource(SOURCE_WECHAT_MESSAGE, normalizedTalker)
        var offset = 0
        var snapshot: dev.jev.wechatmood.datatools.DataSnapshot? = null
        var read = 0
        var indexed = 0
        val pageLimit = batchSize.coerceIn(1, 200)
        while (true) {
            currentCoroutineContext().ensureActive()
            val page = pageSource(DataQuery(talker = normalizedTalker.orEmpty(), startTimeSec = startTimeSec,
                endTimeSec = endTimeSec, order = MessageOrder.OLDEST_FIRST, limit = pageLimit,
                offset = offset, snapshot = snapshot))
            if (!page.available) error(page.error ?: "微信消息读取失败")
            if (snapshot == null) snapshot = page.snapshot
            currentCoroutineContext().ensureActive()
            val docs = page.items.map { it.toFtsDoc() }
            upsert(docs)
            read += page.items.size
            indexed += docs.size
            onProgress(FtsRebuildProgress(read, indexed))
            if (!page.hasMore || page.items.isEmpty()) break
            val nextOffset = page.nextCursor ?: offset + page.items.size
            require(nextOffset > offset) { "微信消息分页游标未前进" }
            offset = nextOffset
        }
        FtsRebuildResult(read, indexed)
    }

    override fun close() = backend.close()

    private fun FtsRow.long(name: String): Long = (values[name] as? Number)?.toLong() ?: 0L
    private fun FtsRow.string(name: String): String = values[name]?.toString().orEmpty()
    private fun FtsRow.stringOrNull(name: String): String? = values[name]?.toString()
    private fun MessageHit.toFtsDoc() = FtsDoc(msgId, SOURCE_WECHAT_MESSAGE, talker, msgId, createTimeSec, text)
}

private class AndroidFtsBackend(file: File) : FtsBackend {
    private val db = SQLiteDatabase.openOrCreateDatabase(file, null)

    override fun execute(sql: String, args: List<Any?>) {
        if (args.isEmpty()) db.execSQL(sql) else db.execSQL(sql, args.toTypedArray())
    }

    override fun query(sql: String, args: List<Any?>): List<FtsRow> {
        val selectionArgs = args.map { it?.toString() }.toTypedArray()
        return db.rawQuery(sql, selectionArgs).use { cursor -> cursor.rows() }
    }

    override fun <T> transaction(block: () -> T): T {
        db.beginTransaction()
        return try {
            val result = block()
            db.setTransactionSuccessful()
            result
        } finally {
            db.endTransaction()
        }
    }

    override fun close() = db.close()
}

private fun Cursor.rows(): List<FtsRow> {
    val rows = mutableListOf<FtsRow>()
    while (moveToNext()) {
        val values = columnNames.associateWith { name ->
            val index = getColumnIndex(name)
            when (getType(index)) {
                Cursor.FIELD_TYPE_NULL -> null
                Cursor.FIELD_TYPE_INTEGER -> getLong(index)
                Cursor.FIELD_TYPE_FLOAT -> getDouble(index)
                Cursor.FIELD_TYPE_BLOB -> getBlob(index)
                else -> getString(index)
            }
        }
        rows += FtsRow(values)
    }
    return rows
}
