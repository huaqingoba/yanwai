package dev.jev.wechatmood.core

/** Emotion analysis always uses IntentSettings.llm; only context reuse remains configurable. */
data class EmotionSettings(val reuseContext: Boolean = false) {
    companion object {
        const val KEY_REUSE_CONTEXT = "analysis_reuse_context"
        fun load(read: (String) -> String?) = EmotionSettings(read(KEY_REUSE_CONTEXT) == "true")
    }
}
