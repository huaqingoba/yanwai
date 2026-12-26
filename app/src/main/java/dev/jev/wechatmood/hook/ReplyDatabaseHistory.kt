package dev.jev.wechatmood.hook

import android.content.Context
import android.database.Cursor
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.memory.LearningTrack
import dev.jev.wechatmood.memory.MemoryStorage
import dev.jev.wechatmood.memory.TidyHistoryReader
import dev.jev.wechatmood.memory.normalizeWxid
import dev.jev.wechatmood.reply.FilledReplyEvidence
import dev.jev.wechatmood.reply.ReplyContext
import dev.jev.wechatmood.reply.ReplyHistoryQuery
import dev.jev.wechatmood.reply.ReplyHistoryReader
import dev.jev.wechatmood.reply.ChatHistoryUnavailable
import dev.jev.wechatmood.reply.ReplyAccountIdentity
import dev.jev.wechatmood.report.ReportHistory
import dev.jev.wechatmood.report.WrappedContact
import dev.jev.wechatmood.report.WrappedContactList
import dev.jev.wechatmood.report.WrappedHistory
import dev.jev.wechatmood.report.WrappedHistoryBounds
import dev.jev.wechatmood.report.WrappedTimeRange
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.lang.ref.WeakReference
import java.util.Locale
import java.util.WeakHashMap
import dev.jev.wechatmood.voice.VoiceSource
import dev.jev.wechatmood.core.AnalysisCacheKey
import dev.jev.wechatmood.core.AnalysisInput
import dev.jev.wechatmood.core.AnalysisAccountIdentity
import dev.jev.wechatmood.core.AnalysisAccountScopes
import dev.jev.wechatmood.search.SearchScope
import dev.jev.wechatmood.search.ConversationSearchReader
import dev.jev.wechatmood.datatools.DataRow
import dev.jev.wechatmood.datatools.DataSourceUnavailable
import dev.jev.wechatmood.datatools.WeChatReadSource
import dev.jev.wechatmood.datatools.WeChatDataReader
import dev.jev.wechatmood.datatools.contactLabels
import dev.jev.wechatmood.datatools.members

/** Reuses WeChat's open WCDB handle. Never opens files, obtains keys, writes, or closes its database. */
object ReplyDatabaseHistory {
    private val known = WeakHashMap<Any, Boolean>()
    private val handles = ArrayList<WeakReference<Any>>()
    private val moduleQuery = ThreadLocal<Boolean>()
    private var lastContactIdentityFailureAt = 0L
    private val accountWorker = java.util.concurrent.Executors.newSingleThreadExecutor { Thread(it, "yanwai-account") }
    private val momentsContactSearchWorker = java.util.concurrent.Executors.newSingleThreadExecutor {
        Thread(it, "yanwai-moments-contact-search").apply { isDaemon = true }
    }
    private val momentsContactSearchLock = Any()
    private val momentsContactSearchCache = LinkedHashMap<String, Set<String>>()
    private val momentsContactSearchPending = HashSet<String>()
    private var momentsContactSearchGeneration = 0L
    private val accountScopes = AnalysisAccountScopes({ accountWorker.execute(it) }, ::findAnalysisAccount)
    fun accountScope(input: AnalysisInput): String = accountScopes.scope(input)
    fun pendingAccountScope(): String = accountScopes.pendingScope()
    fun analysisAccountRevision(): Long = accountScopes.revision
    fun resetAccountScope() = accountScopes.reset()
    private fun scope(db: Any): String? = (db.javaClass.getMethod("getPath").invoke(db) as? String)
        ?.replace('\\', '/')?.takeIf { it.endsWith("/EnMicroMsg.db") }?.let { AnalysisCacheKey.digest(it) }

    fun install(loader: ClassLoader) {
        var hooks = 0
        for (name in listOf("com.tencent.wcdb.compat.SQLiteDatabase", "com.tencent.wcdb.database.SQLiteDatabase")) {
            runCatching {
                val clazz = Class.forName(name, false, loader)
                for (method in clazz.declaredMethods.filter { it.name == "rawQuery" || it.name == "rawQueryWithFactory" }) {
                    XposedBridge.hookMethod(method, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            param.thisObject?.let { db -> runCatching { observe(db) } }
                        }
                    })
                    hooks++
                }
            }.onFailure { MoodLog.w("REPLY_HISTORY_HOOK_UNAVAILABLE ${it.javaClass.simpleName}") }
        }
        MoodLog.i("REPLY_HISTORY_HOOKS count=$hooks")
    }

    @Synchronized private fun observe(db: Any) {
        if (moduleQuery.get() == true) return
        val main = known.getOrPut(db) {
            val path = db.javaClass.getMethod("getPath").invoke(db) as? String
            path?.replace('\\', '/')?.substringAfterLast('/') == "EnMicroMsg.db"
        }
        if (!main) return
        val firstObservation = handles.none { it.get() === db }
        handles.removeAll { it.get() == null || it.get() === db }
        handles.add(0, WeakReference(db))
        while (handles.size > 4) handles.removeAt(handles.lastIndex)
        if (firstObservation) {
            synchronized(momentsContactSearchLock) {
                momentsContactSearchGeneration++
                momentsContactSearchCache.clear()
                momentsContactSearchPending.clear()
            }
            accountScopes.retryUnverified()
        }
    }

    private fun query(db: Any, sql: String, args: Array<String>): Cursor {
        check(db.javaClass.getMethod("isOpen").invoke(db) == true)
        val method = db.javaClass.methods.first { it.name == "rawQuery" && it.parameterCount == 2 &&
            it.parameterTypes[0] == String::class.java && it.parameterTypes[1].isAssignableFrom(Array<String>::class.java) }
        val previous = moduleQuery.get()
        moduleQuery.set(true)
        return try { method.invoke(db, sql, args) as? Cursor ?: error("Unsupported history cursor") }
        finally { moduleQuery.set(previous) }
    }

    /** Data tools share the existing observation and moduleQuery guard. Worker-thread only. */
    internal fun dataToolsSource(expectedAccount: String? = null): WeChatReadSource {
        check(android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) { "数据查询必须在后台运行" }
        fun currentSources(): List<Pair<String, Any>> = synchronized(this) {
            handles.mapNotNull { ref -> ref.get()?.let { db -> runCatching {
                if (db.javaClass.getMethod("isOpen").invoke(db) != true) null else scope(db)?.let { it to db }
            }.getOrNull() } }
        }
        val sources = currentSources()
        val account = expectedAccount?.takeIf { wanted -> sources.any { it.first == wanted } }
            ?: sources.map { it.first }.distinct().singleOrNull()
            ?: throw DataSourceUnavailable(if (sources.isEmpty())
                "尚未捕获微信数据源，请在微信中打开聊天或联系人页后再试"
                else if (expectedAccount != null) "当前聊天账号的数据源已变化，请关闭数据工具并从当前聊天重新进入"
                else "观察到多个微信账号的数据源，无法确认当前账号；请返回当前聊天后再试")
        val db = sources.first { it.first == account }.second
        return object : WeChatReadSource {
            override val accountScope = account
            override fun ensureCurrent() {
                if (currentSources().none { it.first == account } ||
                    db.javaClass.getMethod("isOpen").invoke(db) != true)
                    throw DataSourceUnavailable("微信数据源或账号已变化，请从当前聊天重新进入数据工具")
            }
            override fun query(sql: String, selectionArgs: Array<String>, visit: (DataRow) -> Unit) {
                ensureCurrent()
                check(sql.startsWith("SELECT ") || sql.startsWith("PRAGMA table_info(")) { "仅支持只读查询" }
                this@ReplyDatabaseHistory.query(db, sql, selectionArgs).use { cursor ->
                    val columns = cursor.columnNames.withIndex().associate { it.value.lowercase(Locale.ROOT) to it.index }
                    val row = DataRow { name -> columns[name.lowercase(Locale.ROOT)]?.let { index ->
                        if (cursor.isNull(index)) null else cursor.getString(index)
                    } }
                    while (cursor.moveToNext()) visit(row)
                }
                ensureCurrent()
            }
            override fun transcript(voice: VoiceSource): String? {
                ensureCurrent()
                return storedTranscript(db, voice)
            }
        }
    }

    /** Read only the identity needed to decide whether a revoke sysmsg can be retained. */
    internal fun chatMessageSenderBySvrId(serverId: String): Pair<String, Int>? {
        val databases = synchronized(this) { handles.mapNotNull { it.get() }.distinct() }
        for (db in databases) {
            val found = runCatching {
                query(db, "SELECT talker, isSend, msgSvrId FROM message WHERE msgSvrId = ? LIMIT 1",
                    arrayOf(serverId)).use { cursor ->
                    if (!cursor.moveToFirst()) null else cursor.getString(0).orEmpty() to cursor.getInt(1)
                }
            }.getOrNull()
            if (found != null) return found
        }
        return null
    }

    /** Verify the visible target against its account before reusing or saving a durable result. */
    private fun findAnalysisAccount(input: AnalysisInput): String? {
        val databases = synchronized(this) { handles.mapNotNull { it.get() } }
        return databases.mapNotNull { db -> runCatching {
            val account = scope(db) ?: return@runCatching null
            query(db, "SELECT * FROM message WHERE talker = ? AND msgId = ? LIMIT 1",
                arrayOf(input.talker, input.messageId.toString())).use {
                account.takeIf { _ -> it.moveToFirst() && AnalysisAccountIdentity.matches(input, metadata(it)) }
            }
        }.getOrNull() }.distinct().singleOrNull()
    }
    fun matchesAnalysisAccount(input: AnalysisInput): Boolean =
        input.accountScope.matches(Regex("[0-9a-f]{64}")) && findAnalysisAccount(input) == input.accountScope

    /** Worker-thread only. A visible anchor must match exactly one account, including outgoing messages. */
    private fun verifiedDatabase(page: ReplyContext, onFailure: (Throwable) -> Unit = {}): Pair<String, Any>? {
        val databases = synchronized(this) { handles.mapNotNull { it.get() } }
        val sources = databases.mapNotNull { db -> runCatching { scope(db)?.let { it to db } }.onFailure(onFailure).getOrNull() }
        return ReplyAccountIdentity.verified(page, sources, { db -> source(db, 1) {} }, onFailure)
    }

    fun replyAccount(page: ReplyContext): String? = verifiedDatabase(page)?.first

    /** Current logged-in database scope for external (Moments) context. No chat rows are read. */
    fun latestKnownAccount(): String? = synchronized(this) {
        handles.mapNotNull { reference -> reference.get()?.let { db -> runCatching { scope(db) }.getOrNull() } }
    }.distinct().singleOrNull()

    /** Best-effort contact label lookup for read-only Moments archive rows. */
    internal fun contactName(username: String): String? {
        val normalized = username.trim().takeIf(String::isNotBlank) ?: return null
        val databases = synchronized(this) { handles.mapNotNull { it.get() }.distinct() }
        for (database in databases) {
            val label = runCatching {
                query(database,
                    "SELECT COALESCE(NULLIF(conRemark, ''), NULLIF(nickname, ''), username) " +
                        "FROM rcontact WHERE username = ? LIMIT 1", arrayOf(normalized)).use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0)?.trim()?.takeIf(String::isNotBlank) else null
                }
            }.getOrNull()
            if (!label.isNullOrBlank()) return label
        }
        return null
    }

    /** Read-only display identity, preferring the requested account before best-effort old-history fallback. */
    internal fun contactIdentity(talker: String, account: String = ""): ContactIdentity? {
        val username = talker.trim().takeIf(String::isNotBlank) ?: return null
        val databases = synchronized(this) { handles.mapNotNull { it.get() }.distinct() }
        val ordered = if (account.isBlank()) databases else databases.partition { database ->
            runCatching { scope(database) == account }.onFailure(::contactIdentityFailed).getOrDefault(false)
        }.let { (preferred, others) -> preferred + others }
        for (database in ordered) {
            val identity = runCatching {
                query(database, "SELECT nickname, conRemark, alias FROM rcontact WHERE username = ? LIMIT 1",
                    arrayOf(username)).use { cursor ->
                    if (!cursor.moveToFirst()) null else ContactIdentity.fromColumns(
                        cursor.getString(0), cursor.getString(1), cursor.getString(2))
                }
            }.onFailure(::contactIdentityFailed).getOrNull()
            if (identity != null) return identity
        }
        return null
    }

    /** Room names prefer the local remark; the light lookup is also safe in lazy history snapshots. */
    internal fun groupDisplayName(talker: String, account: String = ""): String? {
        val room = talker.trim().takeIf { it.endsWith("@chatroom") } ?: return null
        val databases = synchronized(this) { handles.mapNotNull { it.get() }.distinct() }
        val ordered = if (account.isBlank()) databases else databases.partition { database ->
            runCatching { scope(database) == account }.onFailure(::contactIdentityFailed).getOrDefault(false)
        }.let { (preferred, others) -> preferred + others }
        for (database in ordered) {
            val name = runCatching {
                query(database, "SELECT conRemark, nickname FROM rcontact WHERE username = ? LIMIT 1",
                    arrayOf(room)).use { cursor ->
                    if (!cursor.moveToFirst()) null else ContactIdentity.fromColumns(
                        cursor.getString(1), cursor.getString(0), null)?.groupDisplayName?.takeIf(String::isNotBlank)
                }
            }.onFailure(::contactIdentityFailed).getOrNull()
            if (name != null) return name
        }
        return null
    }

    /** Batch display identities for actual group speakers, using only observed read-only handles. */
    internal fun contactIdentities(usernames: Set<String>, account: String = ""): Map<String, ContactIdentity> {
        val requested = usernames.mapNotNull(::normalizeWxid).toSet()
        if (requested.isEmpty()) return emptyMap()
        val databases = synchronized(this) { handles.mapNotNull { it.get() }.distinct() }
        val ordered = if (account.isBlank()) databases else databases.partition { database ->
            runCatching { scope(database) == account }.onFailure(::contactIdentityFailed).getOrDefault(false)
        }.let { (preferred, others) -> preferred + others }
        val identities = LinkedHashMap<String, ContactIdentity>()
        for (database in ordered) {
            for (chunk in requested.chunked(400)) {
                val placeholders = chunk.joinToString(",") { "?" }
                runCatching {
                    query(database, "SELECT username, nickname, conRemark, alias FROM rcontact WHERE username IN ($placeholders)",
                        chunk.toTypedArray()).use { cursor ->
                        while (cursor.moveToNext()) {
                            val username = cursor.getString(0)?.trim().orEmpty()
                            if (username !in requested) continue
                            val identity = ContactIdentity.fromColumns(cursor.getString(1), cursor.getString(2),
                                cursor.getString(3)) ?: continue
                            identities[username] = identities[username]?.fillMissing(identity) ?: identity
                        }
                    }
                }.onFailure(::contactIdentityFailed)
            }
        }
        return identities
    }

    private fun contactIdentityFailed(error: Throwable) {
        val now = System.currentTimeMillis()
        val shouldLog = synchronized(this) {
            if (lastContactIdentityFailureAt != 0L && now - lastContactIdentityFailureAt in 0 until 60_000L) false
            else { lastContactIdentityFailureAt = now; true }
        }
        if (shouldLog) runCatching { MoodLog.w("REPLY_CONTACT_IDENTITY_FAILED ${error.javaClass.simpleName}") }
    }

    internal fun contactNames(usernames: Set<String>): Map<String, String> {
        val requested = usernames.map(String::trim).filter(String::isNotBlank).toSet()
        if (requested.isEmpty()) return emptyMap()
        val databases = synchronized(this) { handles.mapNotNull { it.get() }.distinct() }
        val names = LinkedHashMap<String, String>()
        for (database in databases) {
            for (chunk in requested.chunked(400)) {
                val placeholders = chunk.joinToString(",") { "?" }
                runCatching {
                    query(database,
                        "SELECT username, COALESCE(NULLIF(conRemark, ''), NULLIF(nickname, ''), username) " +
                            "FROM rcontact WHERE username IN ($placeholders)", chunk.toTypedArray()).use { cursor ->
                        while (cursor.moveToNext()) {
                            val username = cursor.getString(0)?.trim().orEmpty()
                            val name = cursor.getString(1)?.trim().orEmpty()
                            if (username.isNotBlank() && name.isNotBlank()) names[username] = name
                        }
                    }
                }.onFailure { MoodLog.w("REPLY_CONTACT_NAMES_FAILED ${it.javaClass.simpleName}") }
            }
            if (names.keys.containsAll(requested)) break
        }
        return names
    }

    /** Account-scoped group display name, then local contact remark/nickname, then wxid. */
    internal fun groupMemberLabels(account: String, talker: String, usernames: Set<String>): Map<String, String> {
        if (usernames.isEmpty() || !talker.endsWith("@chatroom")) return emptyMap()
        return runCatching {
            val reader = WeChatDataReader(dataToolsSource(account))
            val labels = linkedMapOf<String, String>()
            var offset = 0
            do {
                val page = reader.members(talker, offset, WeChatDataReader.MAX_PAGE)
                page.items.filter { it.username in usernames }.forEach { member ->
                    member.displayName?.takeIf(String::isNotBlank)?.let { labels[member.username] = it }
                }
                offset = page.nextCursor ?: break
            } while (page.hasMore && !labels.keys.containsAll(usernames))
            for ((id, label) in reader.contactLabels(usernames)) labels.putIfAbsent(id, label)
            labels
        }.getOrDefault(emptyMap())
    }

    /** Export worker only: group nicknames with the existing contact-label fallback, never empty labels. */
    internal fun groupMemberNames(account: String, talker: String, usernames: Set<String>): Map<String, String> {
        if (usernames.isEmpty() || !talker.endsWith("@chatroom")) return emptyMap()
        return runCatching {
            groupMemberLabels(account, talker, usernames).mapNotNull { (id, label) ->
                label.trim().takeIf { id in usernames && it.isNotEmpty() }?.let { id to it }
            }.toMap()
        }.onFailure(::contactIdentityFailed).getOrDefault(emptyMap())
    }

    /** Returns cached wxids immediately; the first lookup runs on a worker and refreshes active filters. */
    internal fun momentsContactWxidsMatching(queryText: String): Set<String>? {
        val keyword = queryText.trim().takeIf(String::isNotBlank) ?: return emptySet()
        val key = keyword.lowercase(Locale.ROOT)
        val generation: Long
        synchronized(momentsContactSearchLock) {
            momentsContactSearchCache[key]?.let { return it }
            generation = momentsContactSearchGeneration
            if (momentsContactSearchPending.add(key)) {
                momentsContactSearchWorker.execute {
                    val wxids = findMomentsContactWxids(keyword)
                    val shouldRefresh = synchronized(momentsContactSearchLock) {
                        momentsContactSearchPending.remove(key)
                        if (generation != momentsContactSearchGeneration || wxids == null) false else {
                            momentsContactSearchCache[key] = wxids
                            while (momentsContactSearchCache.size > 64) {
                                momentsContactSearchCache.remove(momentsContactSearchCache.keys.first())
                            }
                            true
                        }
                    }
                    if (shouldRefresh) {
                        MoodLog.i("MOMENTS_SEARCH_CONTACTS_LOADED queryLength=${keyword.length} wxids=${wxids?.size ?: 0}")
                        runCatching { MomentsFilterHook.refreshActiveCriteriaQueries() }
                    } else if (wxids == null && generation == synchronized(momentsContactSearchLock) {
                            momentsContactSearchGeneration
                        }) {
                        MoodLog.w("MOMENTS_SEARCH_CONTACTS_FAILED queryLength=${keyword.length}")
                    }
                }
            }
        }
        return null
    }

    /** Worker-thread lookup used by the export panel's full-database keyword search. */
    internal fun loadMomentsContactWxidsMatching(queryText: String): Set<String> =
        findMomentsContactWxids(queryText.trim()).orEmpty()

    private fun findMomentsContactWxids(keyword: String): Set<String>? {
        val databases = synchronized(this) { handles.mapNotNull { it.get() }.distinct() }
        if (databases.isEmpty()) return null
        val wxids = LinkedHashSet<String>()
        var readableHandles = 0
        for (database in databases) {
            val found = runCatching {
                query(database,
                    "SELECT username FROM rcontact WHERE username IS NOT NULL AND username != '' AND (" +
                        "instr(lower(COALESCE(conRemark, '')), lower(?)) > 0 OR " +
                        "instr(lower(COALESCE(nickname, '')), lower(?)) > 0) LIMIT 5000",
                    arrayOf(keyword, keyword)).use { cursor ->
                    readableHandles++
                    while (cursor.moveToNext() && wxids.size < 5_000) {
                        cursor.getString(0)?.trim()?.takeIf(String::isNotBlank)?.let(wxids::add)
                    }
                }
            }
            if (found.isFailure) MoodLog.w("MOMENTS_SEARCH_CONTACTS_HANDLE_FAILED ${found.exceptionOrNull()?.javaClass?.simpleName}")
            if (wxids.size >= 5_000) break
        }
        return wxids.takeIf { readableHandles > 0 }
    }

    /** Keep the verified account handle and ID upper bound together for one in-chat search session. */
    internal fun conversationSearchReader(page: ReplyContext): ConversationSearchReader? {
        val anchor = page.historyAnchor?.takeIf { it.id > 0 && it.time > 0 } ?: return null
        val (account, db) = verifiedDatabase(page) ?: return null
        val through = try { chatBounds(db, page.talker).second } catch (error: Exception) {
            throw ChatHistoryUnavailable.readFailure(error)
        }
        if (through < anchor.id) return null
        return ConversationSearchReader(SearchScope(account, page.talker), through, anchor, source(db, 51) {})
    }

    private fun chatBounds(db: Any, talker: String) =
        query(db, TidyHistoryReader.CHAT_COUNT_SQL, arrayOf(talker)).use {
            check(it.moveToFirst())
            it.getLong(0) to it.getLong(1)
        }

    /** Worker thread. Retain only this verified handle for the duration of the user's report. */
    internal fun reportHistory(page: ReplyContext): ReportHistory {
        var denied = false
        val (account, db) = verifiedDatabase(page) { if (ChatHistoryUnavailable.denied(it)) denied = true }
            ?: throw ChatHistoryUnavailable(if (denied) ChatHistoryUnavailable.PERMISSION else "未能用当前聊天核对微信已解锁的数据库，请稍后重试")
        val (total, through) = try { chatBounds(db, page.talker) }
            catch (e: Exception) { throw ChatHistoryUnavailable.readFailure(e) }
        return ReportHistory(account, page.talker, Math.toIntExact(total), through, { sql, args, visit ->
            query(db, sql, args).use { cursor -> while (cursor.moveToNext()) visit(metadata(cursor)) }
        }, { voice -> storedTranscript(db, voice) })
    }

    /** Contacts are listed only from the account verified by a visible message in the current chat. */
    internal fun wrappedContacts(page: ReplyContext): WrappedContactList {
        val (account, db) = verifiedDatabase(page)
            ?: throw ChatHistoryUnavailable("未能核对当前微信账号，请稍后重试")
        check(scope(db) == account)
        val contacts = query(db, "SELECT username, conRemark, nickname FROM rcontact WHERE username IS NOT NULL " +
            "AND username != '' ORDER BY COALESCE(NULLIF(conRemark, ''), NULLIF(nickname, ''), username) COLLATE NOCASE", emptyArray())
            .use { cursor -> buildList {
                while (cursor.moveToNext()) {
                    val talker = cursor.getString(0)?.takeIf(String::isNotBlank) ?: continue
                    val label = cursor.getString(1)?.takeIf(String::isNotBlank)
                        ?: cursor.getString(2)?.takeIf(String::isNotBlank) ?: talker
                    add(WrappedContact(talker, label.take(64)))
                }
            } }.distinctBy { it.talker }
        return WrappedContactList(account, contacts)
    }

    internal fun wrappedBounds(page: ReplyContext, account: String, talker: String): WrappedHistoryBounds {
        require(talker.matches(Regex("[A-Za-z0-9_@.\\-]{1,256}")))
        val (verifiedAccount, db) = verifiedDatabase(page)
            ?: throw ChatHistoryUnavailable("未能核对当前微信账号，请稍后重试")
        if (verifiedAccount != account || scope(db) != account)
            throw ChatHistoryUnavailable("微信账号已变化，请重新选择联系人")
        val (total, through) = chatBounds(db, talker)
        val bounds = query(db, "SELECT MIN(createTime), MAX(createTime) FROM message WHERE talker = ? AND msgId <= ? AND createTime > 0",
            arrayOf(talker, through.toString())).use { cursor ->
            check(cursor.moveToFirst())
            val min = if (cursor.isNull(0)) null else cursor.getLong(0)
            val max = if (cursor.isNull(1)) null else cursor.getLong(1)
            min to max
        }
        val yearCounts = if (bounds.first == null || bounds.second == null) emptyMap() else {
            val zone = java.time.ZoneId.systemDefault()
            val firstTime = requireNotNull(bounds.first)
            val lastTime = requireNotNull(bounds.second)
            val firstYear = java.time.Instant.ofEpochMilli(firstTime).atZone(zone).year
            val lastYear = java.time.Instant.ofEpochMilli(lastTime).atZone(zone).year
            (firstYear..lastYear).associateWith { year ->
                val range = WrappedTimeRange(year, zone)
                query(db, "SELECT COUNT(*) FROM message WHERE talker = ? AND msgId <= ? AND createTime >= ? AND createTime < ?",
                    arrayOf(talker, through.toString(), requireNotNull(range.startAt).toString(), requireNotNull(range.endAt).toString()))
                    .use { cursor -> check(cursor.moveToFirst()); Math.toIntExact(cursor.getLong(0)) }
            }
        }
        return WrappedHistoryBounds(Math.toIntExact(total), through, bounds.first, bounds.second, yearCounts)
    }

    /** Read-only, full-row scan for the chosen contact and date range; no message bodies are retained by default. */
    internal fun wrappedHistory(page: ReplyContext, account: String, talker: String): WrappedHistory {
        require(talker.matches(Regex("[A-Za-z0-9_@.\\-]{1,256}")))
        val (verifiedAccount, db) = verifiedDatabase(page)
            ?: throw ChatHistoryUnavailable("未能核对当前微信账号，请稍后重试")
        if (verifiedAccount != account || scope(db) != account)
            throw ChatHistoryUnavailable("微信账号已变化，请重新选择联系人")
        val (total, through) = chatBounds(db, talker)
        fun where(range: WrappedTimeRange) = when {
            range.startAt != null && range.endAt != null -> " AND createTime >= ${range.startAt} AND createTime < ${range.endAt}"
            else -> ""
        }
        fun count(range: WrappedTimeRange): Int = query(db,
            "SELECT COUNT(*) FROM message WHERE talker = ? AND msgId <= ?${where(range)}",
            arrayOf(talker, through.toString())).use { cursor -> check(cursor.moveToFirst()); Math.toIntExact(cursor.getLong(0)) }
        return WrappedHistory(talker, Math.toIntExact(total), through, ::count) { range, visit ->
            val sql = "SELECT msgId, type, isSend, talker, createTime, msgSvrId, " +
                "CASE WHEN type IN (1, 34, 49, 822083633, 10000, 10002, 268445456, 268445458, 285222674, 889192497, 922746929) THEN content END AS content, " +
                "CASE WHEN type = 34 THEN imgPath END AS imgPath FROM message " +
                "WHERE talker = ? AND msgId <= ?${where(range)} ORDER BY createTime DESC, msgId DESC"
            query(db, sql, arrayOf(talker, through.toString())).use { cursor ->
                while (cursor.moveToNext()) visit(metadata(cursor))
            }
        }
    }

    /**
     * 联系人显示名（备注优先，其次昵称）。只读 rcontact，用于「口吻与档案」列表的可读标签；
     * 找不到就返回 null，调用方回落到 talker 原值。
     */
    internal fun contactLabel(account: String, talker: String): String? {
        val databases = synchronized(this) { handles.mapNotNull { it.get() } }
        for (db in databases) {
            val label = runCatching {
                if (scope(db) != account) return@runCatching null
                query(db, "SELECT conRemark, nickname FROM rcontact WHERE username = ? LIMIT 1", arrayOf(talker)).use { cursor ->
                    if (!cursor.moveToFirst()) null else cursor.getString(0)?.takeIf { it.isNotBlank() }
                        ?: cursor.getString(1)?.takeIf { it.isNotBlank() }
                }
            }.getOrNull()
            if (label != null) return label.take(64)
        }
        return null
    }

    /** Worker-thread only; reuses the current observed EnMicroMsg.db handle and never opens or writes it. */
    internal fun momentsContactLabels(): MomentsContactLabelSnapshot? {
        val databases = synchronized(this) { handles.mapNotNull { it.get() }.distinct() }
        val scoped = databases.mapNotNull { database -> runCatching { scope(database)?.let { it to database } }.getOrNull() }
        val activeScope = scoped.map { it.first }.distinct().singleOrNull()
        val database = scoped.firstOrNull { it.first == activeScope }?.second
        if (database == null) {
            MoodLog.i("MOMENTS_LABEL_FILTER_LABELS tables=[] count=0 wxids=0 sample=[] status=no_handle")
            return null
        }
        return runCatching {
            val tableCandidates = listOf("labelinfo", "contact_label", "label", "contactlabel")
            val candidatePlaceholders = tableCandidates.joinToString(",") { "?" }
            val tables = query(database,
                "SELECT name FROM sqlite_master WHERE type = 'table' AND (lower(name) IN ($candidatePlaceholders) OR " +
                    "lower(name) LIKE '%label%' OR lower(COALESCE(sql, '')) LIKE '%label%') ORDER BY name",
                tableCandidates.toTypedArray()).use { cursor -> buildList {
                while (cursor.moveToNext()) cursor.getString(0)?.takeIf(String::isNotBlank)?.let(::add)
            } }
            val namesById = LinkedHashMap<String, String>()
            tables.forEach { table ->
                val columns = query(database, "PRAGMA table_info(${quoteIdentifier(table)})", emptyArray()).use { cursor ->
                    buildList { while (cursor.moveToNext()) cursor.getString(1)?.let(::add) }
                }
                val (idColumn, nameColumn) = MomentsContactLabelResolver.idAndNameColumns(columns) ?: return@forEach
                runCatching {
                    query(database,
                        "SELECT ${quoteIdentifier(idColumn)}, ${quoteIdentifier(nameColumn)} FROM ${quoteIdentifier(table)}",
                        emptyArray()).use { cursor ->
                        while (cursor.moveToNext()) {
                            val (id, name) = MomentsContactLabelResolver.parseLabel(
                                cursor.getString(0), cursor.getString(1),
                            ) ?: continue
                            namesById.putIfAbsent(id, name)
                        }
                    }
                }
            }
            val contacts = query(database,
                "SELECT username, contactLabelIds FROM rcontact WHERE username IS NOT NULL AND username != ''",
                emptyArray()).use { cursor -> LinkedHashMap<String, String?>().apply {
                while (cursor.moveToNext()) {
                    val username = cursor.getString(0)?.trim()?.takeIf(String::isNotBlank) ?: continue
                    put(username, cursor.getString(1))
                }
            } }
            val snapshot = MomentsContactLabelResolver.resolve(contacts, namesById)
            val safeTables = tables.map { it.replace('\n', ' ').replace('\r', ' ').take(64) }
            val sample = snapshot.labels.take(3).joinToString(",") {
                it.name.replace('\n', ' ').replace('\r', ' ').take(32)
            }
            MoodLog.i("MOMENTS_LABEL_FILTER_LABELS tables=$safeTables count=${snapshot.labels.size} " +
                "wxids=${snapshot.labelIdsByAuthor.size} sample=[$sample] fallback=${snapshot.usedIdFallback}")
            snapshot
        }.onFailure {
            MoodLog.e("MOMENTS_LABEL_FILTER_LABELS_FAILED", it)
            MoodLog.i("MOMENTS_LABEL_FILTER_LABELS tables=[] count=0 wxids=0 sample=[] status=read_failed")
        }.getOrNull()
    }

    private fun quoteIdentifier(value: String): String {
        val quote = 34.toChar().toString()
        return quote + value.replace(quote, quote + quote) + quote
    }

    private fun metadata(cursor: Cursor): MessageMetadata {
        fun string(name: String) = cursor.getString(cursor.getColumnIndexOrThrow(name)).orEmpty()
        fun number(name: String) = cursor.getLong(cursor.getColumnIndexOrThrow(name))
        return MessageMetadata(number("type").toInt(), number("isSend").toInt(), string("content"),
            string("talker"), number("msgId"), number("createTime"), string("imgPath"), number("msgSvrId"))
    }

    /** A voice is tied to the exact open account database before reading text or invoking the host. */
    internal class VerifiedVoice(val db: Any, val source: VoiceSource, val message: Any?)

    internal fun voiceRecord(source: VoiceSource, messageClass: Class<*>?, account: String? = null): VerifiedVoice? {
        if (source.id <= 0 || source.time <= 0 || source.fileToken.isBlank()) return null
        val databases = synchronized(this) { handles.mapNotNull { it.get() } }
        for (db in databases) {
            val verified = runCatching {
                if (account != null && scope(db) != account) return@runCatching null
                query(db, "SELECT * FROM message WHERE talker = ? AND msgId = ? AND type = 34 LIMIT 1",
                    arrayOf(source.talker, source.id.toString())).use { cursor ->
                    if (!cursor.moveToFirst() || metadata(cursor).voiceSource() != source) return@use null
                    val instance = messageClass?.getDeclaredConstructor()?.apply { isAccessible = true }?.newInstance()
                    instance?.let { messageClass.getMethod("convertFrom", Cursor::class.java).invoke(it, cursor) }
                    VerifiedVoice(db, source, instance)
                }
            }.getOrNull()
            if (verified != null) return verified
        }
        return null
    }

    internal fun voiceStillMatches(record: VerifiedVoice): Boolean = runCatching {
        query(record.db, "SELECT * FROM message WHERE talker = ? AND msgId = ? AND type = 34 LIMIT 1",
            arrayOf(record.source.talker, record.source.id.toString())).use {
            it.moveToFirst() && metadata(it).voiceSource() == record.source
        }
    }.getOrDefault(false)

    internal fun voiceText(record: VerifiedVoice): String? =
        if (voiceStillMatches(record)) storedTranscript(record.db, record.source) else null

    private fun storedTranscript(db: Any, source: VoiceSource): String? = runCatching {
        if (source.fileToken.isBlank()) return@runCatching null
        query(db, "SELECT content FROM VoiceTransText WHERE msgId = ? AND cmsgId = ? LIMIT 1",
            arrayOf(source.id.toString(), source.fileToken)).use {
            if (it.moveToFirst()) it.getString(0)?.trim()?.takeIf(String::isNotBlank) else null
        }
    }.getOrNull()

    private fun source(db: Any, maxRows: Int, checkActive: () -> Unit) = ReplyHistoryQuery { sql, args ->
        checkActive()
        query(db, sql, args).use {
            buildList {
                while (size < maxRows && it.moveToNext()) {
                    checkActive()
                    add(metadata(it))
                }
            }
        }
    }

    internal suspend fun loadForTidy(ctx: Context, page: MessageSniffer.ReplyPage, account: String, track: LearningTrack,
        limit: Int, reserved: Set<Long>, through: Long = Long.MAX_VALUE, sizesOnly: Boolean = false): TidyHistoryReader.Result = withContext(Dispatchers.IO) {
        var failure: String? = null
        val verified = verifiedDatabase(page.context) { if (ChatHistoryUnavailable.denied(it)) failure = ChatHistoryUnavailable.PERMISSION }
        if (verified?.first != account) return@withContext TidyHistoryReader.Result(emptyList(), false, failure = failure)
        readTidy(ctx, account, page.context.talker, track, limit, reserved, page.records, 0, through, sizesOnly)
    }

    /** A settings-page contact carries the full UID/account/talker document key, including on older installs. */
    internal suspend fun loadForContact(ctx: Context, key: String, talker: String, track: LearningTrack,
        limit: Int, reserved: Set<Long>, after: Long, through: Long, sizesOnly: Boolean = false): TidyHistoryReader.Result = withContext(Dispatchers.IO) {
        val databases = synchronized(this@ReplyDatabaseHistory) { handles.mapNotNull { it.get() } }
        val account = databases.mapNotNull { runCatching { scope(it) }.getOrNull() }.distinct().singleOrNull {
            MemoryStorage.key(android.os.Process.myUid(), it, talker) == key
        } ?: return@withContext TidyHistoryReader.Result(emptyList(), false)
        readTidy(ctx, account, talker, track, limit, reserved, emptyList(), after, through, sizesOnly)
    }

    private suspend fun readTidy(ctx: Context, account: String, talker: String, track: LearningTrack,
        limit: Int, reserved: Set<Long>, visibleRecords: List<MessageMetadata>, after: Long, through: Long, sizesOnly: Boolean): TidyHistoryReader.Result {
        val active = kotlinx.coroutines.currentCoroutineContext()
        var failure: String? = null
        val databases = synchronized(this@ReplyDatabaseHistory) { handles.mapNotNull { it.get() } }
            .filter { runCatching { scope(it) }.getOrNull() == account }
        for (db in databases) {
            // Count every message type in this chat and freeze the upper ID for the first size page.
            val snapshot = if (sizesOnly && through == Long.MAX_VALUE) runCatching { chatBounds(db, talker) }
                .onFailure { failure = ChatHistoryUnavailable.readFailure(it).message }.getOrNull() ?: continue else null
            val result = TidyHistoryReader.read(talker, track, limit, reserved,
                source(db, limit) { active.ensureActive() }, FilledReplyEvidence.snapshot(ctx, account),
                { voice -> storedTranscript(db, voice) }, after, snapshot?.second ?: through, sizesOnly,
                memberLabels = { usernames -> groupMemberLabels(account, talker, usernames) }) { active.ensureActive() }
            if (result.available) return result.copy(chatCount = snapshot?.first)
            result.failure?.let { failure = it }
        }
        val selectedVisible = visibleRecords.filter { it.messageId > after && it.messageId <= through }
        val visible = TidyHistoryReader.samples(talker, track, selectedVisible, reserved,
            FilledReplyEvidence.snapshot(ctx, account),
            { voice -> databases.firstNotNullOfOrNull { storedTranscript(it, voice) } },
            groupMemberLabels(account, talker, selectedVisible.mapNotNull { normalizeWxid(it.speaker()) }.toSet()))
        return TidyHistoryReader.Result(visible.sortedByDescending { it.sent.id }.take(limit), false, failure = failure)
    }

    suspend fun load(loaded: ReplyContext, limit: Int = ReplyContext.MAX_MESSAGES,
        focusWindow: dev.jev.wechatmood.reply.ReplyFocusWindow? = null,
        includeLocation: Boolean = true): ReplyContext = withContext(Dispatchers.IO) {
        require(limit in 1..ReplyContext.MAX_MESSAGES)
        require(focusWindow == null || focusWindow.valid())
        val active = coroutineContext
        val databases = synchronized(this@ReplyDatabaseHistory) { handles.mapNotNull { it.get() } }
        val sourceLimit = focusWindow?.requestedMessages?.plus(1) ?: limit + 1
        val sources = databases.map { db -> source(db, sourceLimit) { active.ensureActive() } }
        ReplyHistoryReader.read(loaded, sources, limit, focusWindow, includeLocation) { active.ensureActive() }.also {
            MoodLog.i("REPLY_HISTORY_RESULT requested=${focusWindow?.requestedMessages ?: limit} focus=${focusWindow?.focusMessageId ?: 0} " +
                "handles=${databases.size} source=${it.source} count=${it.messages.size} trimmed=${it.trimmed}")
        }
    }
}
