package dev.jev.wechatmood.core

/** Strict scalar wire codec for the optional chat input glass setting. */
internal object ChatInputGlassSettingCodec {
    val key: String get() = ModulePrefs.KEY_CHAT_INPUT_GLASS_ENABLED

    /** Missing or malformed values stay opt-in safe. */
    fun decode(value: Any?): Boolean = value as? Boolean ?: false

    fun encode(enabled: Boolean): Boolean = enabled
}
