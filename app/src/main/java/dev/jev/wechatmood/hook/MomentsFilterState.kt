package dev.jev.wechatmood.hook

import android.content.Context
import android.content.SharedPreferences
import dev.jev.wechatmood.core.ModulePrefs

internal object MomentsFilterState {
    internal const val KEY_LIVE_AUTHORS = "moments_filter_authors"
    private const val KEY_ARCHIVE_AUTHORS = "moments_archive_filter_authors"
    internal const val KEY_LIVE_INTERCEPTED_ONLY = "moments_filter_intercepted_only"
    private const val KEY_ARCHIVE_INTERCEPTED_ONLY = "moments_archive_filter_intercepted_only"
    internal const val KEY_DATE_FROM = "moments_filter_date_from"
    internal const val KEY_DATE_TO = "moments_filter_date_to"
    internal const val KEY_TYPES = "moments_filter_types"
    internal const val KEY_TAGS = "moments_filter_tags"
    internal const val KEY_CONTACT_LABELS = "moments_filter_contact_labels"
    private const val KEY_ARCHIVE_CONTACT_LABELS = "moments_archive_filter_contact_labels"
    internal const val KEY_QUERY = "moments_filter_query"
    internal const val KEY_SHOW_CACHED = "moments_filter_show_cached"

    fun showCached(context: Context): Boolean = showCached(
        context.applicationContext.getSharedPreferences(ModulePrefs.FILE_NAME, Context.MODE_PRIVATE),
    )

    internal fun showCached(preferences: SharedPreferences): Boolean =
        preferences.getBoolean(KEY_SHOW_CACHED, false)

    fun saveShowCached(context: Context, enabled: Boolean) {
        saveShowCached(
            context.applicationContext.getSharedPreferences(ModulePrefs.FILE_NAME, Context.MODE_PRIVATE), enabled,
        )
    }

    internal fun saveShowCached(preferences: SharedPreferences, enabled: Boolean) {
        preferences.edit().putBoolean(KEY_SHOW_CACHED, enabled).apply()
    }

    fun selectedAuthors(context: Context, archive: Boolean = false): Set<String> = context.applicationContext
        .getSharedPreferences(ModulePrefs.FILE_NAME, Context.MODE_PRIVATE)
        .getStringSet(if (archive) KEY_ARCHIVE_AUTHORS else KEY_LIVE_AUTHORS, emptySet())
        .orEmpty()
        .let(MomentsFilterLogic::normalizedSelection)

    fun saveSelectedAuthors(context: Context, authors: Set<String>, archive: Boolean = false) {
        context.applicationContext.getSharedPreferences(ModulePrefs.FILE_NAME, Context.MODE_PRIVATE)
            .edit().putStringSet(if (archive) KEY_ARCHIVE_AUTHORS else KEY_LIVE_AUTHORS,
                MomentsFilterLogic.normalizedSelection(authors)).apply()
    }

    fun interceptedOnly(context: Context, archive: Boolean = false): Boolean = context.applicationContext
        .getSharedPreferences(ModulePrefs.FILE_NAME, Context.MODE_PRIVATE)
        .getBoolean(if (archive) KEY_ARCHIVE_INTERCEPTED_ONLY else KEY_LIVE_INTERCEPTED_ONLY, false)

    fun saveInterceptedOnly(context: Context, enabled: Boolean, archive: Boolean = false) {
        context.applicationContext.getSharedPreferences(ModulePrefs.FILE_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(if (archive) KEY_ARCHIVE_INTERCEPTED_ONLY else KEY_LIVE_INTERCEPTED_ONLY, enabled).apply()
    }

    fun criteria(context: Context, archive: Boolean = false): MomentsFilterCriteria = criteria(
        context.applicationContext.getSharedPreferences(ModulePrefs.FILE_NAME, Context.MODE_PRIVATE), archive,
    )

    internal fun criteria(preferences: SharedPreferences, archive: Boolean = false): MomentsFilterCriteria {
        return MomentsFilterCriteriaCodec.decode(
            preferences.all,
            if (archive) KEY_ARCHIVE_AUTHORS else KEY_LIVE_AUTHORS,
            if (archive) KEY_ARCHIVE_INTERCEPTED_ONLY else KEY_LIVE_INTERCEPTED_ONLY,
            if (archive) KEY_ARCHIVE_CONTACT_LABELS else KEY_CONTACT_LABELS,
        )
    }

    fun saveCriteria(context: Context, criteria: MomentsFilterCriteria, archive: Boolean = false) {
        saveCriteria(context.applicationContext.getSharedPreferences(ModulePrefs.FILE_NAME, Context.MODE_PRIVATE), criteria, archive)
    }

    internal fun saveCriteria(preferences: SharedPreferences, criteria: MomentsFilterCriteria, archive: Boolean = false) {
        val encoded = MomentsFilterCriteriaCodec.encode(
            criteria,
            if (archive) KEY_ARCHIVE_AUTHORS else KEY_LIVE_AUTHORS,
            if (archive) KEY_ARCHIVE_INTERCEPTED_ONLY else KEY_LIVE_INTERCEPTED_ONLY,
            if (archive) KEY_ARCHIVE_CONTACT_LABELS else KEY_CONTACT_LABELS,
        )
        val editor = preferences.edit()
        encoded.forEach { (key, value) ->
            when (value) {
                is Boolean -> editor.putBoolean(key, value)
                is Long -> editor.putLong(key, value)
                is String -> editor.putString(key, value)
                is Set<*> -> editor.putStringSet(key, value.filterIsInstance<String>().toSet())
            }
        }
        if (KEY_DATE_FROM !in encoded) editor.remove(KEY_DATE_FROM)
        if (KEY_DATE_TO !in encoded) editor.remove(KEY_DATE_TO)
        editor.apply()
    }
}
