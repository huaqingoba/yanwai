package dev.jev.wechatmood.hook

import android.content.Context
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import dev.jev.wechatmood.core.MoodLog

internal object MomentsFilterSqlHook {
    private const val MAX_LOG_STATES = 256
    private val logWhitespacePattern = Regex("[\\r\\n\\t]+")
    private val seenSql = LinkedHashSet<String>()
    private val rewriteLogStates = LinkedHashMap<String, RewriteLogState>()
    private var lastCachedState: Boolean? = null
    @Volatile private var applicationContext: Context? = null
    @Volatile private var installed = false

    private data class RewriteLogState(
        val criteria: MomentsFilterCriteria,
        val conditions: List<String>,
        val indexFallback: Boolean,
        val contactWxids: Int,
    )

    @Synchronized
    fun install(context: Context) {
        applicationContext = context.applicationContext
        if (installed) return
        var hooks = 0
        for (className in listOf("com.tencent.wcdb.compat.SQLiteDatabase", "com.tencent.wcdb.database.SQLiteDatabase")) {
            val databaseClass = runCatching { Class.forName(className, false, context.classLoader) }.getOrNull() ?: continue
            for (methodName in listOf("rawQuery", "rawQueryWithFactory")) {
                hooks += runCatching {
                    XposedBridge.hookAllMethods(databaseClass, methodName, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            beforeQuery(param)
                        }
                    }).size
                }.getOrDefault(0)
            }
        }
        if (hooks == 0) {
            val databaseClass = runCatching {
                Class.forName("android.database.sqlite.SQLiteDatabase", false, context.classLoader)
            }.getOrNull()
            if (databaseClass != null) {
                for (methodName in listOf("rawQuery", "rawQueryWithFactory")) {
                    hooks += runCatching {
                        XposedBridge.hookAllMethods(databaseClass, methodName, object : XC_MethodHook() {
                            override fun beforeHookedMethod(param: MethodHookParam) {
                                beforeQuery(param)
                            }
                        }).size
                    }.getOrDefault(0)
                }
            }
        }
        installed = hooks > 0
        MoodLog.i("MOMENTS_FILTER_SQL_HOOK hooks=$hooks installed=$installed")
    }

    private fun beforeQuery(param: XC_MethodHook.MethodHookParam) {
        if (MomentsDatabaseHistory.isModuleQuery()) return
        val sqlIndex = param.args.indexOfFirst { it is String }
        val sql = param.args.getOrNull(sqlIndex) as? String ?: return
        if (!sql.contains("SnsInfo", ignoreCase = true)) return
        val bindIndex = (sqlIndex + 1 until param.args.size).firstOrNull { param.args[it] is Array<*> }
        val originalArgs = (param.args.getOrNull(bindIndex ?: -1) as? Array<*>)
            ?.map { it?.toString().orEmpty() }?.toTypedArray() ?: emptyArray()
        val firstSeen = synchronized(seenSql) {
            if (sql in seenSql) false else {
                seenSql += sql
                if (seenSql.size > MAX_LOG_STATES) seenSql.remove(seenSql.first())
                true
            }
        }
        if (firstSeen) {
            val logSql = sql.replace(logWhitespacePattern, " ").take(500)
            MoodLog.i("MOMENTS_FILTER_SQL_SEEN sql=$logSql args=${originalArgs.size}")
        }
        if (!MomentsFilterSql.isSnsInfoSelect(sql)) return
        val context = applicationContext ?: return
        val (criteria, showCached) = runCatching {
            MomentsFilterState.criteria(context) to MomentsFilterState.showCached(context)
        }.onFailure { MoodLog.e("MOMENTS_FILTER_SQL_STATE_FAILED", it) }.getOrNull() ?: return
        synchronized(rewriteLogStates) {
            if (lastCachedState != showCached) {
                lastCachedState = showCached
                rewriteLogStates.clear()
            }
        }
        if (!criteria.isActive && !showCached && !MomentsFilterSql.needsCachedSqlRestore(sql)) return
        val index = MomentsDbIndexCache.current()
        val hasPostConstraints = criteria.interceptedOnly || criteria.types.isNotEmpty() ||
            criteria.tags.isNotEmpty() || criteria.query.isNotBlank()
        val labels = MomentsContactLabelCache.snapshot()
        val contactWxids = criteria.query.takeIf(String::isNotBlank)
            ?.let(ReplyDatabaseHistory::momentsContactWxidsMatching).orEmpty()
        if (hasPostConstraints) MomentsDbIndexCache.prepareSqlAsync(MomentsDbIndexSqlRequest(
            sql, criteria.normalized(), labels, labels.loaded, originalArgs.toList(), contactWxids, showCached,
        ))
        if (hasPostConstraints && index == null) MomentsDbIndexCache.loadAsync()
        val result = MomentsFilterSql.rewrite(
            sql = sql,
            criteria = criteria,
            contactLabels = labels,
            index = index,
            contactLabelsReady = labels.loaded,
            args = originalArgs,
            contactWxids = contactWxids,
            showCached = showCached,
            allowIndexScan = false,
        )
        if (!result.matched) return
        param.args[sqlIndex] = result.sql
        bindIndex?.let { param.args[it] = result.args }
        val shouldLog = synchronized(rewriteLogStates) {
            val key = result.cachedUserName ?: sql
            val state = RewriteLogState(criteria, result.conditions, result.indexFallback, contactWxids.size)
            if (rewriteLogStates[key] == state) false else {
                rewriteLogStates[key] = state
                if (rewriteLogStates.size > MAX_LOG_STATES) rewriteLogStates.remove(rewriteLogStates.keys.first())
                true
            }
        }
        if (shouldLog) {
            MoodLog.i(
                "MOMENTS_FILTER_SQL_REWRITE matched=true conditions=${result.conditions.joinToString(",")} " +
                    "indexFallback=${result.indexFallback} contactWxids=${contactWxids.size}",
            )
            result.cachedUserName?.let { userName ->
                MoodLog.i("MOMENTS_CACHED_SQL_REWRITE user=$userName changed=true " +
                    "limit=${MomentsFilterSql.EXPANDED_LIMIT} truncation=possible")
            }
        }
    }
}
