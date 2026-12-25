package dev.jev.wechatmood.core

internal object SettingsTransportRoute {
    val EDITOR_WRITES = setOf("memory_style_save", "memory_facts_save", "memory_profile_review", "memory_profile_review_all",
        "memory_fact_keep", "memory_fact_add", "memory_fact_restore", "reply_context_usage_put",
        "analysis_setting_put", "moments_setting_put", "memory_learning_put", "analysis_cache_clear",
        "diag_export", "weather_refresh_put", "chat_anti_recall_put",
        "panel_style_put", "analysis_cache_settings_put", "analysis_cache_clear_conversation",
        "analysis_cache_clear_older", "analysis_cache_clear_keep_newest", "analysis_cache_clear_newest")

    fun <C : AutoCloseable, T> call(provider: () -> C?, bound: () -> C,
        preferBound: Boolean = false, request: (C) -> T): T =
        (if (preferBound) bound() else provider() ?: bound()).use(request)
}
