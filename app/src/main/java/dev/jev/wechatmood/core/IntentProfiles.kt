package dev.jev.wechatmood.core

import dev.jev.wechatmood.reply.*

/** Reuse provider validation/catalog while keeping every intent credential separate. */
object IntentProfiles {
    const val KEY_PROVIDER = "intent_provider"
    const val KEY_PRESET_SELECTED = "intent_preset_selected"
    private fun intentKey(key: String) = if (key == ReplySettings.KEY_THINKING_EFFORT)
        IntentSettings.KEY_THINKING_EFFORT else key.replaceFirst("reply_", "intent_")
    fun load(provider: ReplyProvider, read: (String) -> String?) = ReplyProfiles.load(provider) { key ->
        val mapped = intentKey(key)
        read(mapped) ?: if (key == ReplySettings.KEY_THINKING_EFFORT) read(key) else null
    }
    fun valuesToSave(provider: ReplyProvider, settings: ReplySettings, read: (String) -> String?) =
        ReplyProfiles.valuesToSave(provider, settings) { read(intentKey(it)) }.mapKeys { intentKey(it.key) }
}
