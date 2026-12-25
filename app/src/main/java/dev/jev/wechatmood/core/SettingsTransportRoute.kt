package dev.jev.wechatmood.core

import java.util.concurrent.CompletionException
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeoutException

internal object SettingsTransportRoute {
    val EDITOR_WRITES = setOf("memory_style_save", "memory_facts_save", "memory_profile_review", "memory_profile_review_all",
        "memory_fact_keep", "memory_fact_add", "memory_fact_restore", "reply_context_usage_put",
        "analysis_setting_put", "moments_setting_put", "memory_learning_put", "analysis_cache_clear",
        "diag_export", "weather_refresh_put", "chat_anti_recall_put",
        "panel_style_put", "analysis_history_settings_put", "analysis_cache_settings_put", "analysis_cache_clear_conversation",
        "analysis_cache_clear_older", "analysis_cache_clear_keep_newest", "analysis_cache_clear_newest")

    /** Tidy preview confirmation is a write even though its method also serves read-only previews. */
    val BOUND_WRITES = EDITOR_WRITES + "memory_flush"

    fun <C : AutoCloseable, T> call(provider: () -> C?, bound: () -> C,
        preferBound: Boolean = false, request: (C) -> T): T {
        if (!preferBound) return (provider() ?: bound()).use(request)

        // A failed bind has not dispatched the request, so the independent Provider path is
        // safe. Keep this catch around bound() only: an exception or null result from request()
        // may follow a completed write and must never be replayed over another transport.
        val connection = try {
            bound()
        } catch (failure: Exception) {
            if (!isConnectionSetupFailure(failure)) throw failure
            return provider()?.use(request) ?: throw failure
        }
        return connection.use(request)
    }

    private fun isConnectionSetupFailure(error: Throwable): Boolean {
        var current: Throwable? = error
        while (current != null) {
            if (current is SettingsConnectionUnavailableException ||
                current is ConnectionNotReadyException || current is TimeoutException) return true
            current = when (current) {
                is ExecutionException, is CompletionException -> current.cause
                else -> null
            }
        }
        return false
    }
}
