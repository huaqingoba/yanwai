package dev.jev.wechatmood.hook

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject

internal data class MomentsExportHistoryEntry(val lastExportedAt: Long, val directory: String, val mediaCount: Int)

internal class MomentsExportHistory(
    private val store: Store,
    private val now: () -> Long = System::currentTimeMillis,
) {
    internal interface Store {
        fun get(key: String): String?
        fun put(key: String, value: String)
    }

    fun get(snsId: String): MomentsExportHistoryEntry? {
        val key = MomentsSnsId.canonical(snsId)
        if (key.isBlank()) return null
        // Both caller forms must still find entries written before canonical IDs were introduced.
        return listOf(key, snsId.trim(), "sns_table_$key").distinct().firstNotNullOfOrNull { candidate ->
            runCatching {
                val value = store.get(candidate) ?: return@runCatching null
                val json = JSONObject(value)
                MomentsExportHistoryEntry(json.getLong("lastExportedAt"), json.getString("directory"), json.getInt("mediaCount").coerceAtLeast(0))
            }.getOrNull()
        }
    }

    fun isExported(snsId: String): Boolean = get(snsId) != null
    fun isExported(moment: SavedMoment): Boolean = isExported(moment.snsId)
    fun unexported(moments: Collection<SavedMoment>): List<SavedMoment> = moments.filterNot { isExported(it) }

    fun record(snsId: String, directory: String, mediaCount: Int, exportedAt: Long = now()): Boolean {
        val key = MomentsSnsId.canonical(snsId)
        if (key.isBlank() || directory.isBlank()) return false
        val value = JSONObject().put("lastExportedAt", exportedAt).put("directory", directory)
            .put("mediaCount", mediaCount.coerceAtLeast(0)).toString()
        store.put(key, value)
        return true
    }

    companion object {
        const val PREFERENCES_NAME = "yanwai_export_history"

        fun from(context: Context): MomentsExportHistory {
            val preferences = context.applicationContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
            return MomentsExportHistory(PreferencesStore(preferences))
        }

        private class PreferencesStore(private val preferences: SharedPreferences) : Store {
            override fun get(key: String): String? = preferences.getString(key, null)
            override fun put(key: String, value: String) { preferences.edit().putString(key, value).apply() }
        }
    }
}
