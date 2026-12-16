package dev.jev.wechatmood.memory

import android.content.Context
import dev.jev.wechatmood.core.ModulePrefs
import dev.jev.wechatmood.core.ApiCredentials
import dev.jev.wechatmood.reply.ReplySettings
import dev.jev.wechatmood.reply.ThinkingEffort

/** Module-only model selection for style/profile learning, fact reviews and relationship reports. */
internal object MemorySettings {
    const val KEY_REUSE_REPLY = "memory_reuse_reply"
    const val KEY_ENDPOINT = "memory_endpoint"
    const val KEY_API_KEY = "memory_api_key"
    const val KEY_MODEL = "memory_model"
    const val KEY_THINKING_EFFORT = "memory_thinking_effort"
    const val DEFAULT_REUSE_REPLY = true
    private const val SCOPE = "memory"

    fun model(ctx: Context): String = settings(ctx).model

    fun settings(ctx: Context): ReplySettings {
        val prefs = ctx.getSharedPreferences(ModulePrefs.FILE_NAME, Context.MODE_PRIVATE)
        return settings(prefs.getBoolean(KEY_REUSE_REPLY, DEFAULT_REUSE_REPLY)) {
            ApiCredentials.getString(prefs, it)
        }
    }

    /** No field-by-field mixing: an incomplete independent profile falls back as a whole. */
    internal fun settings(reuseReply: Boolean = DEFAULT_REUSE_REPLY, read: (String) -> String?): ReplySettings {
        val effort = effort(reuseReply, read)
        if (!reuseReply) {
            val endpoint = read(KEY_ENDPOINT).orEmpty()
            val key = read(KEY_API_KEY).orEmpty()
            val model = read(KEY_MODEL).orEmpty()
            if (endpoint.isNotBlank() && key.isNotBlank() && model.isNotBlank()) {
                return ReplySettings.fromInput(endpoint, key, model, effort)
                    .withConfigurationScope(SCOPE)
            }
        }
        // Keep the legacy normalization and effort default exactly as before.
        return ReplySettings.fromInput(read(ReplySettings.KEY_ENDPOINT).orEmpty(),
            read(ReplySettings.KEY_API_KEY).orEmpty(), read(ReplySettings.KEY_MODEL).orEmpty(),
            effort)
    }

    /**
     * Explicit memory effort is always independent of the reply model. When it was never set,
     * preserve the old behavior: an independent profile defaulted to MINIMAL, while reusing or
     * falling back to the reply profile inherited the reply effort.
     */
    internal fun effort(reuseReply: Boolean, read: (String) -> String?): ThinkingEffort =
        read(KEY_THINKING_EFFORT)?.let(ThinkingEffort::resolve)
            ?: if (!reuseReply && independentConfigured(read)) ThinkingEffort.MINIMAL else ReplySettings.readEffort(read)

    internal fun independentConfigured(read: (String) -> String?): Boolean =
        listOf(KEY_ENDPOINT, KEY_API_KEY, KEY_MODEL).all { !read(it).isNullOrBlank() }
}
