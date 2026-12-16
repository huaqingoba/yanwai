package dev.jev.wechatmood.core

import dev.jev.wechatmood.reply.ReplySettings
import dev.jev.wechatmood.reply.ThinkingEffort

/** The single analysis model and its independent effort setting. */
class IntentSettings(val llm: ReplySettings = ReplySettings.empty()) {
    fun sameAs(other: IntentSettings) = llm.endpoint == other.llm.endpoint && llm.apiKey == other.llm.apiKey &&
        llm.model == other.llm.model && llm.effort == other.llm.effort

    companion object {
        const val KEY_ENDPOINT = "intent_endpoint"
        const val KEY_API_KEY = "intent_api_key"
        const val KEY_MODEL = "intent_model"
        const val KEY_THINKING_EFFORT = "intent_thinking_effort"

        /** Missing intent effort inherits the former shared reply effort for existing installations. */
        fun load(read: (String) -> String?): IntentSettings {
            val effort = read(KEY_THINKING_EFFORT)?.let(ThinkingEffort::resolve)
                ?: ReplySettings.readEffort(read)
            val llm = runCatching {
                ReplySettings.fromStoredInput(read(KEY_ENDPOINT).orEmpty(), read(KEY_API_KEY).orEmpty(),
                    read(KEY_MODEL).orEmpty(), effort)
            }.getOrDefault(ReplySettings.empty(effort))
            return IntentSettings(llm)
        }
    }
}
