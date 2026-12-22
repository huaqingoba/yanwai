package dev.jev.wechatmood.hook

import android.database.Cursor
import android.os.SystemClock
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import dev.jev.wechatmood.core.MoodLog
import java.lang.ref.WeakReference
import java.util.WeakHashMap

/** Read-only access to the SnsMicroMsg WCDB handle already opened by WeChat. */
object MomentsDatabaseHistory {
    private const val DATABASE_SUFFIX = "SnsMicroMsg.db"
    private const val TABLE = "SnsInfo"
    private const val MAX_ROWS = 500
    private const val MAX_INDEX_ROWS = MomentsDbIndexPaging.MAX_ROWS_PER_RUN
    private const val INDEX_PAGE_SIZE = MomentsDbIndexPaging.PAGE_SIZE
    private const val INDEX_TIMEOUT_MS = MomentsDbIndexPaging.TIMEOUT_MS
    private const val CACHE_TTL_MS = 60_000L
    private val known = WeakHashMap<Any, Boolean>()
    private val handles = ArrayList<WeakReference<Any>>()
    private val moduleQuery = ThreadLocal<Boolean>()
    private val observedDatabase = ThreadLocal<ObservedDatabase>()
    @Volatile private var cachedPage: Page? = null
    @Volatile private var cachedLimit = 0
    @Volatile private var cachedAt = 0L
    @Volatile private var hooksInstalled = false

    private data class ObservedDatabase(val reference: WeakReference<Any>, val isSnsDatabase: Boolean)

    internal data class Page(
        val total: Int,
        val records: List<SavedMoment>,
        val handles: Int,
        val schema: List<String>,
    )

    fun install(loader: ClassLoader) {
        if (hooksInstalled) return
        var hooks = 0
        for (className in listOf("com.tencent.wcdb.compat.SQLiteDatabase", "com.tencent.wcdb.database.SQLiteDatabase")) {
            runCatching {
                val databaseClass = Class.forName(className, false, loader)
                for (method in databaseClass.declaredMethods.filter {
                    it.name == "rawQuery" || it.name == "rawQueryWithFactory" || it.name == "query"
                }) {
                    XposedBridge.hookMethod(method, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            param.thisObject?.let { database -> runCatching { observe(database) } }
                        }
                    })
                    hooks++
                }
            }.onFailure { MoodLog.w("WEKIT_MOMENTS_HOOK_UNAVAILABLE class=$className ${it.javaClass.simpleName}") }
        }
        hooksInstalled = true
        MoodLog.i("WEKIT_MOMENTS_HOOKS count=$hooks")
    }

    private fun observe(database: Any) {
        if (moduleQuery.get() == true) return
        if (observedDatabase.get()?.reference?.get() === database) return
        val isSnsDatabase = synchronized(this) {
            val knownValue = known[database] ?: runCatching {
                (database.javaClass.getMethod("getPath").invoke(database) as? String)
                    ?.replace('\\', '/')?.endsWith(DATABASE_SUFFIX) == true
            }.getOrDefault(false).also { known[database] = it }
            if (knownValue) {
                val firstObservation = handles.none { it.get() === database }
                handles.removeAll { it.get() == null || it.get() === database }
                handles.add(0, WeakReference(database))
                while (handles.size > 4) handles.removeAt(handles.lastIndex)
                if (firstObservation) {
                    invalidateLocked()
                    MomentsDbIndexCache.invalidate()
                    MoodLog.i("WEKIT_MOMENTS_HANDLE_OBSERVED count=${handles.size}")
                }
            }
            knownValue
        }
        observedDatabase.set(ObservedDatabase(WeakReference(database), isSnsDatabase))
    }

    fun invalidate() {
        synchronized(this) { invalidateLocked() }
        MomentsDbIndexCache.invalidate()
    }

    internal fun isModuleQuery(): Boolean = moduleQuery.get() == true

    /** On-demand, worker-thread access. Blobs are not retained in the full-library index or a global cache. */
    internal fun loadSnsContentBySnsId(snsId: String): ByteArray? {
        val id = MomentsSnsId.canonical(snsId).toLongOrNull() ?: return null
        val databases = synchronized(this) {
            handles.mapNotNull { it.get() }.distinct().filter { database -> runCatching {
                database.javaClass.getMethod("isOpen").invoke(database) == true
            }.getOrDefault(false) }
        }
        for (database in databases) {
            val content = runCatching {
                // query() protects this exact lookup from the active timeline SQL rewrite hooks.
                query(database, "SELECT content FROM $TABLE WHERE snsId = ? LIMIT 1", arrayOf(id.toString())).use { cursor ->
                    if (!cursor.moveToFirst()) null else when (val value = cursor.valueOrNull(0)) {
                        is ByteArray -> value
                        is String -> value.toByteArray(Charsets.UTF_8)
                        else -> null
                    }
                }
            }.getOrNull()
            if (content != null) return content
        }
        return null
    }

    internal fun loadFilterIndex(cancelled: () -> Boolean = { false }): MomentsDbIndex {
        check(Thread.currentThread().name == "yanwai-moments-db-index") { "Index loading requires its worker" }
        val startedAt = SystemClock.elapsedRealtime()
        val runtime = Runtime.getRuntime()
        val heapBefore = runtime.totalMemory() - runtime.freeMemory()
        val databases = synchronized(this) {
            val candidates = handles.mapNotNull { it.get() }.distinct()
            val open = candidates.filter { database -> runCatching {
                database.javaClass.getMethod("isOpen").invoke(database) == true
            }.getOrDefault(false) }
            if (open.size != candidates.size) {
                handles.removeAll { reference -> reference.get() == null || reference.get() !in open }
                invalidateLocked()
            }
            open
        }
        if (databases.isEmpty()) {
            MoodLog.w("MOMENTS_FILTER_DB_INDEX noOpenHandles=true")
            error("No open SnsMicroMsg database handle")
        }
        val totalRowCount = runCatching {
            query(databases.first(), "SELECT COUNT(*) FROM $TABLE", emptyArray()).use { cursor ->
                if (cursor.moveToFirst()) cursor.getLong(0).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt() else 0
            }
        }.onFailure { MoodLog.w("MOMENTS_FILTER_DB_COUNT_FAILED ${it.javaClass.simpleName}") }
            .getOrDefault(0)
        val builder = MomentsDbIndex.Builder()
        val readableHandles = HashSet<Any>()
        var after: MomentsDbIndexPaging.Key? = null
        var scanned = 0
        var chunkNumber = 0
        var databaseIndex = 0
        var noProgressTimeouts = 0
        var exhausted = false
        while (databaseIndex < databases.size && !cancelled()) {
            val database = databases[databaseIndex]
            val deadline = SystemClock.elapsedRealtime() + INDEX_TIMEOUT_MS
            val chunk = MomentsDbIndexPaging.readKeysetChunk(
                after = after,
                maxRows = MAX_INDEX_ROWS,
                pageSize = INDEX_PAGE_SIZE,
                deadlineReached = { SystemClock.elapsedRealtime() >= deadline },
                cancelled = cancelled,
                keyOf = { row: MomentsDbIndex.Row ->
                    MomentsDbIndexPaging.Key(row.createTimeSeconds ?: 0L, row.snsId.orEmpty())
                },
                onRow = { row ->
                    builder.add(row.snsId, row.userName, row.createTimeSeconds, row.type, row.sourceType, row.content)
                },
                readPage = { key, limit, consume ->
                    val where = if (key == null) "" else
                        "WHERE (createTime < ? OR (createTime = ? AND snsId < ?)) "
                    val args = if (key == null) emptyArray() else arrayOf(
                        key.createTimeSeconds.toString(), key.createTimeSeconds.toString(), key.snsId,
                    )
                    val sql = "SELECT snsId, userName, createTime, type, sourceType, content FROM $TABLE " +
                        where + "ORDER BY createTime DESC, snsId DESC LIMIT $limit"
                    query(database, sql, args).use { cursor ->
                        val snsIdColumn = cursor.getColumnIndex("snsId")
                        val userNameColumn = cursor.getColumnIndex("userName")
                        val createTimeColumn = cursor.getColumnIndex("createTime")
                        val typeColumn = cursor.getColumnIndex("type")
                        val sourceTypeColumn = cursor.getColumnIndex("sourceType")
                        val contentColumn = cursor.getColumnIndex("content")
                        while (cursor.moveToNext()) {
                            val row = MomentsDbIndex.Row(
                                snsId = cursor.stringOrNull(snsIdColumn),
                                userName = cursor.stringOrNull(userNameColumn),
                                createTimeSeconds = cursor.longOrNull(createTimeColumn),
                                type = cursor.intOrNull(typeColumn),
                                sourceType = cursor.intOrNull(sourceTypeColumn),
                                content = cursor.valueOrNull(contentColumn),
                            )
                            // Decode now. The original ByteArray becomes unreachable before the next row/page.
                            if (!consume(row)) break
                        }
                    }
                },
                onPageFailure = { key, error ->
                    MoodLog.e("MOMENTS_FILTER_DB_INDEX_PAGE_FAILED after=${key?.createTimeSeconds ?: 0}", error)
                },
            )
            chunkNumber++
            scanned += chunk.scanned
            after = chunk.after
            if (chunk.readable) readableHandles += database
            if (chunk.stop == MomentsDbIndexPaging.Stop.TIMEOUT && chunk.scanned == 0 && noProgressTimeouts < 1) {
                noProgressTimeouts++
                continue
            }
            if (chunk.scanned > 0) noProgressTimeouts = 0
            if (chunkNumber > 1) {
                MoodLog.i("MOMENTS_DB_INDEX_EXTEND scanned=$scanned total=$totalRowCount " +
                    "posts=${builder.size} chunk=$chunkNumber")
            }
            if (chunk.stop == MomentsDbIndexPaging.Stop.EXHAUSTED) {
                if (totalRowCount == 0 || builder.size >= totalRowCount || databaseIndex == databases.lastIndex) {
                    exhausted = true
                    break
                }
                databaseIndex++
                noProgressTimeouts = 0
                after = null
                continue
            }
            if (chunk.stop == MomentsDbIndexPaging.Stop.CANCELLED) break
            if (!chunk.canContinue) {
                databaseIndex++
                noProgressTimeouts = 0
                after = null
            }
            // A failed page with successful earlier rows gets one retry at its last successful key.
            // A repeated failure makes no progress, advances to a fallback handle, and eventually stops.
        }
        check(!cancelled()) { "Index generation invalidated" }
        if (readableHandles.isEmpty()) error("No readable SnsInfo database handle")
        val truncated = !exhausted || totalRowCount > builder.size
        val contactNames = ReplyDatabaseHistory.contactNames(builder.authorIds())
        check(!cancelled()) { "Index generation invalidated" }
        val index = builder.build(contactNames, readableHandles.size, truncated, totalRowCount)
        if (builder.truncatedTextCount > 0) {
            MoodLog.w("MOMENTS_DB_INDEX_TEXT_TRUNCATED count=${builder.truncatedTextCount} " +
                "longest=${builder.longestText} limit=${MomentsDbIndex.Builder.MAX_TEXT_LENGTH}")
        }
        MoodLog.i(
            "MOMENTS_FILTER_DB_INDEX total=${index.posts.size} indexed=${index.posts.size} totalRows=${index.totalRowCount} " +
                "authors=${index.authors.size} " +
                "minDate=${index.minCreateTimeSeconds ?: 0} maxDate=${index.maxCreateTimeSeconds ?: 0} " +
                "types=${index.typeCounts.entries.joinToString(",") { "${it.key.name}:${it.value}" }} " +
                "tags=${index.tagCounts.size} truncated=${index.truncated} fullRows=${index.totalRowCount}",
        )
        if (!index.truncated) {
            MoodLog.i("MOMENTS_DB_INDEX_COMPLETE total=${index.totalRowCount} posts=${index.posts.size} " +
                "ms=${SystemClock.elapsedRealtime() - startedAt}")
        }
        val heapUsed = runtime.totalMemory() - runtime.freeMemory()
        MoodLog.i("MOMENTS_DB_INDEX_MEM used=$heapUsed heapDeltaMB=${(heapUsed - heapBefore) / (1024.0 * 1024.0)}")
        return index
    }

    /** Runs an active keyword filter directly over SnsInfo for a complete export candidate set. */
    internal fun loadFullDbFilterMatches(
        criteria: MomentsFilterCriteria,
        contactLabels: MomentsContactLabelSnapshot,
        contactWxids: Set<String>,
    ): List<SavedMoment> {
        val filter = criteria.normalized()
        require(filter.query.isNotBlank()) { "A keyword is required for full-database search" }
        val databases = synchronized(this) {
            handles.mapNotNull { it.get() }.distinct().filter { database -> runCatching {
                database.javaClass.getMethod("isOpen").invoke(database) == true
            }.getOrDefault(false) }
        }
        if (databases.isEmpty()) error("No open SnsMicroMsg database handle")

        val builder = MomentsDbIndex.Builder()
        val seenSnsIds = HashSet<String>()
        var readableHandles = 0
        for (database in databases) {
            val baseSql = "SELECT snsId, userName, createTime, type, sourceType, content FROM $TABLE " +
                "ORDER BY createTime DESC, snsId DESC"
            val rewritten = MomentsFilterSql.rewrite(
                sql = baseSql,
                criteria = filter,
                contactLabels = contactLabels,
                index = null,
                contactLabelsReady = contactLabels.loaded,
                contactWxids = contactWxids,
            )
            runCatching {
                query(database, rewritten.sql, rewritten.args).use { cursor ->
                    readableHandles++
                    val snsIdColumn = cursor.getColumnIndex("snsId")
                    val userNameColumn = cursor.getColumnIndex("userName")
                    val createTimeColumn = cursor.getColumnIndex("createTime")
                    val typeColumn = cursor.getColumnIndex("type")
                    val sourceTypeColumn = cursor.getColumnIndex("sourceType")
                    val contentColumn = cursor.getColumnIndex("content")
                    while (cursor.moveToNext()) {
                        val row = MomentsDbIndex.Row(
                            snsId = cursor.stringOrNull(snsIdColumn),
                            userName = cursor.stringOrNull(userNameColumn),
                            createTimeSeconds = cursor.longOrNull(createTimeColumn),
                            type = cursor.intOrNull(typeColumn),
                            sourceType = cursor.intOrNull(sourceTypeColumn),
                            content = cursor.valueOrNull(contentColumn),
                        )
                        val snsId = row.snsId.orEmpty()
                        if (snsId.isBlank() || seenSnsIds.add(snsId)) {
                            builder.add(row.snsId, row.userName, row.createTimeSeconds, row.type, row.sourceType, row.content)
                        }
                    }
                }
            }.onFailure { error -> MoodLog.e("MOMENTS_FILTER_FULL_SEARCH_FAILED", error) }
        }
        if (readableHandles == 0) error("No readable SnsInfo database handle")
        val index = builder.build(ReplyDatabaseHistory.contactNames(builder.authorIds()), readableHandles, truncated = false)
        MoodLog.i("MOMENTS_FILTER_FULL_SEARCH indexed=${index.posts.size} handles=$readableHandles")
        return index.toSavedMoments()
    }

    internal fun load(limit: Int = MAX_ROWS, force: Boolean = false): Page {
        val boundedLimit = limit.coerceIn(1, MAX_ROWS)
        val now = SystemClock.elapsedRealtime()
        if (!force) synchronized(this) {
            cachedPage?.takeIf { cachedLimit == boundedLimit && now - cachedAt < CACHE_TTL_MS }?.let { return it }
        }
        val page = loadFresh(boundedLimit)
        synchronized(this) {
            cachedPage = page
            cachedLimit = boundedLimit
            cachedAt = SystemClock.elapsedRealtime()
        }
        return page
    }

    private fun invalidateLocked() {
        cachedPage = null
        cachedLimit = 0
        cachedAt = 0L
    }

    private fun loadFresh(boundedLimit: Int): Page {
        val databases = synchronized(this) { handles.mapNotNull { it.get() }.distinct() }
        if (databases.isEmpty()) {
            MoodLog.w("WEKIT_MOMENTS_NO_HANDLE SnsMicroMsg.db 尚未被微信打开")
            return Page(0, emptyList(), 0, emptyList())
        }
        val records = LinkedHashMap<String, SavedMoment>()
        var total = 0
        var schema = emptyList<String>()
        for (database in databases) {
            runCatching {
                val columns = readColumns(database)
                schema = (schema + columns.names).distinct()
                if (columns.userName == null && columns.content == null) {
                    MoodLog.w("WEKIT_MOMENTS_SCHEMA_MISSING columns=${columns.names.joinToString(",")}")
                    return@runCatching
                }
                val where = buildWhere(columns)
                total += count(database, where)
                queryRows(database, columns, where, boundedLimit).forEach { record ->
                    val key = record.snsId.ifBlank { "${record.author.id}:${record.createdAt}:${record.body}" }
                    records.putIfAbsent(key, record)
                }
            }.onFailure { error ->
                MoodLog.e("WEKIT_MOMENTS_QUERY_FAILED database=${database.javaClass.name}", error)
            }
        }
        val ordered = records.values.sortedByDescending { it.createdAt }.take(boundedLimit)
        MoodLog.i("WEKIT_MOMENTS_RESULT handles=${databases.size} total=$total unique=${records.size} returned=${ordered.size} " +
            "schema=${schema.joinToString(",")}")
        return Page(total.coerceAtLeast(ordered.size), ordered, databases.size, schema)
    }

    private data class Columns(
        val names: List<String>,
        val snsId: String?,
        val userName: String?,
        val content: String?,
        val createTime: String?,
        val sourceType: String?,
        val type: String?,
        val attrBuf: String?,
        val postBuf: String?,
    )

    private fun readColumns(database: Any): Columns {
        val names = query(database, "PRAGMA table_info(\"$TABLE\")", emptyArray()).use { cursor ->
            buildList {
                while (cursor.moveToNext() && cursor.columnCount > 1) {
                    cursor.getString(1)?.takeIf(String::isNotBlank)?.let(::add)
                }
            }
        }.ifEmpty {
            query(database, "SELECT * FROM $TABLE LIMIT 0", emptyArray()).use { it.columnNames.toList() }
        }
        fun find(name: String): String? = names.firstOrNull { it.equals(name, ignoreCase = true) }
        return Columns(names, find("snsId"), find("userName"), find("content"), find("createTime"),
            find("sourceType"), find("type"), find("attrBuf"), find("postBuf"))
    }

    private data class Where(val sql: String, val args: Array<String>)

    private fun buildWhere(columns: Columns): Where {
        val clauses = ArrayList<String>()
        val args = ArrayList<String>()
        columns.content?.let {
            clauses += "instr(CAST(${quote(it)} AS TEXT), ?) > 0"
            args += MomentsContentDecoder.INTERCEPTED_MARKER
        }
        columns.sourceType?.let {
            clauses += "${quote(it)} = ?"
            args += "0"
        }
        return if (clauses.isEmpty()) Where("1 = 0", emptyArray())
        else Where(clauses.joinToString(" OR ", prefix = "(", postfix = ")"), args.toTypedArray())
    }

    private fun count(database: Any, where: Where): Int = query(
        database,
        "SELECT COUNT(*) FROM $TABLE WHERE ${where.sql}",
        where.args,
    ).use { cursor ->
        if (cursor.moveToFirst()) cursor.getLong(0).coerceAtMost(Int.MAX_VALUE.toLong()).toInt() else 0
    }

    private fun queryRows(database: Any, columns: Columns, where: Where, limit: Int): List<SavedMoment> {
        val projection = listOf(
            columns.snsId?.let { "${quote(it)} AS snsId" } ?: "NULL AS snsId",
            columns.userName?.let { "${quote(it)} AS userName" } ?: "NULL AS userName",
            columns.content?.let { "${quote(it)} AS content" } ?: "NULL AS content",
            columns.createTime?.let { "${quote(it)} AS createTime" } ?: "NULL AS createTime",
            columns.sourceType?.let { "${quote(it)} AS sourceType" } ?: "NULL AS sourceType",
            columns.type?.let { "${quote(it)} AS type" } ?: "NULL AS type",
            columns.attrBuf?.let { "${quote(it)} AS attrBuf" } ?: "NULL AS attrBuf",
            columns.postBuf?.let { "${quote(it)} AS postBuf" } ?: "NULL AS postBuf",
        ).joinToString(", ")
        val order = columns.createTime?.let { " ORDER BY ${quote(it)} DESC" }.orEmpty()
        val sql = "SELECT $projection FROM $TABLE WHERE ${where.sql}$order LIMIT ?"
        val args = where.args.toMutableList().apply { add(limit.toString()) }.toTypedArray()
        return query(database, sql, args).use { cursor ->
            val rows = ArrayList<SavedMoment>()
            while (cursor.moveToNext() && rows.size < limit) {
                val snsId = readString(cursor, "snsId").orEmpty()
                val userName = readString(cursor, "userName").orEmpty()
                val contentValue = readValue(cursor, "content")
                val attrBuf = readValue(cursor, "attrBuf") as? ByteArray
                val postBuf = readValue(cursor, "postBuf") as? ByteArray
                val sourceType = readInt(cursor, "sourceType")
                val type = readInt(cursor, "type")
                val intercepted = MomentsContentDecoder.isIntercepted(contentValue) || sourceType == 0
                val body = MomentsContentDecoder.decode(contentValue)
                val contactName = ReplyDatabaseHistory.contactName(userName)?.trim()?.takeIf(String::isNotBlank)
                val authorName = contactName ?: userName
                if (rows.size < 5) {
                    MoodLog.i("WEKIT_MOMENTS_ROW_SAMPLE index=${rows.size} userName=${diagnosticValue(userName)} " +
                        "authorName=${diagnosticValue(authorName)} contactFound=${contactName != null} " +
                        "contentDecoded=${body != MomentsContentDecoder.FALLBACK}")
                }
                val createdAt = normalizeTime(readLong(cursor, "createTime"))
                rows += SavedMoment(
                    snsId = snsId,
                    author = MomentsAuthor(userName, authorName),
                    createdAt = createdAt,
                    body = body,
                    intercepted = intercepted,
                    sourceType = sourceType,
                    type = type,
                    attrBuf = attrBuf,
                    postBuf = postBuf,
                    mediaUrls = listOf(contentValue, attrBuf, postBuf).flatMap { value ->
                        when (value) {
                            is ByteArray -> MomentsLinkExtractor.mediaUrls(value).map { it.url }
                            is String -> MomentsExportNaming.extractUrls(value)
                            else -> emptyList()
                        }
                    }.distinct(),
                )
            }
            rows
        }
    }

    private fun query(database: Any, sql: String, args: Array<String>): Cursor {
        check(database.javaClass.getMethod("isOpen").invoke(database) == true)
        val method = database.javaClass.methods.firstOrNull {
            it.name == "rawQuery" && it.parameterCount == 2 &&
                it.parameterTypes[0] == String::class.java &&
                it.parameterTypes[1].isAssignableFrom(Array<String>::class.java)
        } ?: error("WCDB rawQuery(String, String[]) not found")
        val previous = moduleQuery.get()
        moduleQuery.set(true)
        return try {
            method.invoke(database, sql, args) as? Cursor ?: error("Unsupported SnsInfo cursor")
        } finally {
            moduleQuery.set(previous)
        }
    }

    private fun readValue(cursor: Cursor, alias: String): Any? = cursor.getColumnIndex(alias).takeIf { it >= 0 }?.let { index ->
        runCatching {
            when (cursor.getType(index)) {
                Cursor.FIELD_TYPE_BLOB -> cursor.getBlob(index)
                Cursor.FIELD_TYPE_NULL -> null
                else -> cursor.getString(index)
            }
        }.getOrNull()
    }

    private fun Cursor.stringOrNull(index: Int): String? = index.takeIf { it >= 0 }?.let {
        runCatching { getString(it) }.getOrNull()
    }

    private fun Cursor.longOrNull(index: Int): Long? = index.takeIf { it >= 0 }?.let {
        runCatching { getLong(it) }.getOrNull()
    }

    private fun Cursor.intOrNull(index: Int): Int? = longOrNull(index)?.coerceIn(
        Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong(),
    )?.toInt()

    private fun Cursor.valueOrNull(index: Int): Any? = index.takeIf { it >= 0 }?.let {
        runCatching {
            when (getType(it)) {
                Cursor.FIELD_TYPE_BLOB -> getBlob(it)
                Cursor.FIELD_TYPE_NULL -> null
                else -> getString(it)
            }
        }.getOrNull()
    }

    private fun readString(cursor: Cursor, alias: String): String? = when (val value = readValue(cursor, alias)) {
        is ByteArray -> value.toString(Charsets.UTF_8)
        else -> value?.toString()
    }

    private fun readLong(cursor: Cursor, alias: String): Long? = readValue(cursor, alias)?.let {
        (it as? Number)?.toLong() ?: it.toString().toLongOrNull()
    }

    private fun readInt(cursor: Cursor, alias: String): Int? = readLong(cursor, alias)?.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong())?.toInt()

    private fun normalizeTime(value: Long?): Long = value?.let { if (it < 10_000_000_000L) it * 1_000L else it } ?: 0L

    private fun diagnosticValue(value: String): String = value.replace(Regex("[\\r\\n\\t]"), " ").take(80)

    private fun quote(identifier: String): String = "\"${identifier.replace("\"", "\"\"")}\""
}
