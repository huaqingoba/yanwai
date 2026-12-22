package dev.jev.wechatmood.core

/** One wire format for the settings page, published snapshots and host rendering. */
internal object ChatAntiRecallSettings {
    fun badge(value: Any?): String = if (value == "text") "text" else "icon"
}
