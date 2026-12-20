package dev.jev.wechatmood.hook

import android.content.Context
import dev.jev.wechatmood.core.ModulePrefs

internal object MomentsFilterState {
    private const val KEY_LIVE_AUTHORS = "moments_filter_authors"
    private const val KEY_ARCHIVE_AUTHORS = "moments_archive_filter_authors"
    private const val KEY_LIVE_INTERCEPTED_ONLY = "moments_filter_intercepted_only"
    private const val KEY_ARCHIVE_INTERCEPTED_ONLY = "moments_archive_filter_intercepted_only"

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
}
