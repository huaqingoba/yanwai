package dev.jev.wechatmood.hook

import android.content.Context
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import dev.jev.wechatmood.core.MoodLog

internal object MomentsFilterSqlHook {
    private val seenSql = LinkedHashSet<String>()
    @Volatile private var applicationContext: Context? = null
    @Volatile private var installed = false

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
        val logSql = sql.replace(Regex("[\\r\\n\\t]+"), " ").take(500)
        val firstSeen = synchronized(seenSql) {
            if (sql in seenSql) false else {
                seenSql += sql
                true
            }
        }
        if (firstSeen) MoodLog.i("MOMENTS_FILTER_SQL_SEEN sql=$logSql args=${originalArgs.size}")
        if (!MomentsFilterSql.isSnsInfoSelect(sql)) return
        val context = applicationContext ?: return
        val criteria = runCatching { MomentsFilterState.criteria(context) }.getOrNull() ?: return
        if (!criteria.isActive) return
        val index = MomentsDbIndexCache.current().takeIf { MomentsDbIndexCache.isFresh() }
        val hasPostConstraints = criteria.interceptedOnly || criteria.types.isNotEmpty() ||
            criteria.tags.isNotEmpty() || criteria.query.isNotBlank()
        if (hasPostConstraints && (!MomentsDbIndexCache.isFresh() || index == null)) {
            MomentsDbIndexCache.loadAsync { loaded ->
                if (loaded != null) MomentsFilterHook.refreshActiveCriteriaQueries()
            }
        }
        val labels = MomentsContactLabelCache.snapshot()
        val contactWxids = criteria.query.takeIf(String::isNotBlank)
            ?.let(ReplyDatabaseHistory::momentsContactWxidsMatching).orEmpty()
        val result = MomentsFilterSql.rewrite(
            sql = sql,
            criteria = criteria,
            contactLabels = labels,
            index = index,
            contactLabelsReady = labels.loaded,
            args = originalArgs,
            contactWxids = contactWxids,
        )
        if (!result.matched) return
        param.args[sqlIndex] = result.sql
        bindIndex?.let { param.args[it] = result.args }
        MoodLog.i(
            "MOMENTS_FILTER_SQL_REWRITE matched=true conditions=${result.conditions.joinToString(",")} " +
                "indexFallback=${result.indexFallback} contactWxids=${contactWxids.size}",
        )
    }
}
