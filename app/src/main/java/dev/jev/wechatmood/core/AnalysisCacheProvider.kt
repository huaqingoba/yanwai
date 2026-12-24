package dev.jev.wechatmood.core

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.os.Bundle
import dev.jev.wechatmood.BuildConfig
import java.io.File

/** Called only after SettingsProvider has checked the Binder caller's UID. */
object AnalysisCacheProvider {
    private var store: SqliteAnalysisCache? = null
    private var storeLimits: AnalysisCacheLimits? = null
    private fun storage(context: Context): SqliteAnalysisCache {
        check(context.packageName == BuildConfig.APPLICATION_ID) { "Cache storage must belong to the module" }
        val prefs = context.getSharedPreferences(ModulePrefs.FILE_NAME, Context.MODE_PRIVATE)
        val limits = AnalysisCacheLimits.read { prefs.all[it] }
        store?.takeIf { storeLimits == limits }?.let { return it }
        store?.close()
        store = null
        storeLimits = null
        val db = SQLiteDatabase.openOrCreateDatabase(File(context.noBackupFilesDir, "analysis_cache_v1.db"), null)
        return try {
            SqliteAnalysisCache(object : AnalysisCacheDatabase {
                override fun execute(sql: String, args: List<String>) {
                    if (args.isEmpty()) db.execSQL(sql) else db.execSQL(sql, args.toTypedArray())
                }
                override fun query(sql: String, args: List<String>): String? = db.rawQuery(sql, args.toTypedArray()).use {
                    if (it.moveToFirst()) it.getString(0) else null
                }
                override fun close() = db.close()
            }, capacity = limits.capacity, maxBytes = limits.maxBytes).also {
                it.trim()
                store = it
                storeLimits = limits
            }
        } catch (error: Exception) { db.close(); throw error }
    }
    @Synchronized fun call(context: Context, caller: Int, method: String, arg: String?, extras: Bundle?): Bundle {
        return when (method) {
            "cache_get" -> Bundle().apply {
                val key = AnalysisCacheKey(AnalysisCacheKey.forCaller(caller, requireNotNull(arg)))
                storage(context).find(key)?.let { putString("payload", it.encode()) }
            }
            "cache_put" -> {
                val key = AnalysisCacheKey(AnalysisCacheKey.forCaller(caller, requireNotNull(arg)))
                val result = CachedAnalysisResult.decode(requireNotNull(extras?.getString("payload")))
                // Already-running older hosts have no conversation marker; retain their compatibility.
                val conversation = extras?.getString("conversation")?.let { AnalysisCacheKey.forCaller(caller, it) }.orEmpty()
                storage(context).save(key, result, conversation)
                Bundle().apply { putBoolean("saved", true) }
            }
            "analysis_cache_stats" -> statistics(context)
            "analysis_cache_epoch" -> Bundle().apply { putLong("epoch", epoch(context)) }
            "analysis_cache_settings_put" -> {
                val values = requireNotNull(extras)
                val limits = AnalysisCacheLimits(values.getInt("capacity", -1), values.getInt("max_mb", -1))
                require(limits in AnalysisCacheLimits.PRESETS) { "Unknown analysis cache limits" }
                val prefs = context.getSharedPreferences(ModulePrefs.FILE_NAME, Context.MODE_PRIVATE)
                // A lower limit can evict disk entries, so invalidate host memory for settings saves too.
                check(prefs.edit().putInt(ModulePrefs.KEY_ANALYSIS_CACHE_CAPACITY, limits.capacity)
                    .putInt(ModulePrefs.KEY_ANALYSIS_CACHE_MAX_MB, limits.maxMb)
                    .putLong(ModulePrefs.KEY_ANALYSIS_CACHE_EPOCH, nextEpoch(context)).commit()) { "Cache settings save failed" }
                statistics(context).apply { putBoolean("saved", true) }
            }
            "analysis_cache_clear_conversation" -> {
                val conversation = AnalysisCacheKey.forCaller(caller, requireNotNull(extras?.getString("conversation")))
                purged(context) { storage(context).clearConversation(conversation) }
            }
            "analysis_cache_clear_older" -> {
                val values = requireNotNull(extras)
                require(values.containsKey("days")) { "Missing cache age" }
                val days = values.getInt("days")
                val cutoff = System.currentTimeMillis() - days.toLong().coerceAtLeast(0) * 24L * 60 * 60 * 1000
                purged(context) {
                    if (days <= 0) storage(context).clear() else storage(context).clearOlderThan(cutoff)
                }
            }
            "analysis_cache_clear_keep_newest" -> {
                val keep = requireNotNull(extras).getInt("keep", -1)
                require(keep >= 0) { "Invalid keep count" }
                purged(context) { storage(context).keepNewest(keep) }
            }
            "analysis_cache_clear_newest" -> {
                val count = requireNotNull(extras).getInt("count", -1)
                require(count >= 0) { "Invalid clear count" }
                purged(context) { storage(context).clearNewest(count) }
            }
            else -> throw IllegalArgumentException("Unknown cache method")
        }
    }

    @Synchronized fun clear(context: Context): Int {
        advanceEpoch(context)
        return storage(context).clear()
    }

    private fun purged(context: Context, delete: () -> Int): Bundle {
        // Persist first. A failed epoch write must never leave deletions invisible to a running host.
        advanceEpoch(context)
        val deleted = delete()
        AnalysisResultCache.clearMemory()
        MoodStore.clear()
        return statistics(context).apply { putInt("deleted", deleted); putBoolean("cleared", true) }
    }

    private fun statistics(context: Context): Bundle {
        val stats = storage(context).stats()
        val limits = requireNotNull(storeLimits)
        return Bundle().apply {
            putInt("count", stats.count)
            putLong("bytes", stats.bytes)
            putInt("capacity", limits.capacity)
            putInt("max_mb", limits.maxMb)
            putLong("epoch", epoch(context))
        }
    }

    private fun epoch(context: Context): Long = context.getSharedPreferences(ModulePrefs.FILE_NAME, Context.MODE_PRIVATE)
        .getLong(ModulePrefs.KEY_ANALYSIS_CACHE_EPOCH, 0L)

    private fun nextEpoch(context: Context): Long = epoch(context).let { if (it == Long.MAX_VALUE) 0L else it + 1L }

    private fun advanceEpoch(context: Context) {
        check(context.getSharedPreferences(ModulePrefs.FILE_NAME, Context.MODE_PRIVATE).edit()
            .putLong(ModulePrefs.KEY_ANALYSIS_CACHE_EPOCH, nextEpoch(context)).commit()) { "Cache epoch save failed" }
    }
}
