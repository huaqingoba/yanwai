package dev.jev.wechatmood.core

/** Controls new analysis requests only; reply attachments and completed caches are independent. */
object AnalysisMedia {
    const val KEY = "analysis_media_enabled"
    const val DEFAULT_ENABLED = true
    const val DISABLED_MESSAGE = "已关闭图片分析"

    fun enabled(read: (String) -> Any?): Boolean = read(KEY) as? Boolean ?: DEFAULT_ENABLED

    fun blocked(input: AnalysisInput, enabled: Boolean): Boolean =
        blocked(input, enabled, enabled)

    fun blocked(input: AnalysisInput, imageEnabled: Boolean, emojiEnabled: Boolean): Boolean =
        !visualEnabled(input, imageEnabled, emojiEnabled) && input.imageKey != null &&
            !input.imageHasText && !input.imageAccompaniesText

    fun visualEnabled(input: AnalysisInput, imageEnabled: Boolean, emojiEnabled: Boolean): Boolean =
        if (input.imageIsEmoji) emojiEnabled else imageEnabled

    fun disabledMessage(input: AnalysisInput): String = if (input.imageIsEmoji) "已关闭表情分析" else DISABLED_MESSAGE

    /** Guard both pixel access and the encoded result against a live settings change. */
    suspend fun capture(enabled: () -> Boolean, read: suspend () -> String?): String? {
        if (!enabled()) return null
        val image = read()
        return if (enabled()) image else null
    }

    /** Guard both pixel access and the encoded result against a live per-kind setting change. */
    suspend fun capture(input: AnalysisInput, imageEnabled: () -> Boolean, emojiEnabled: () -> Boolean,
        read: suspend () -> String?): String? {
        if (!visualEnabled(input, imageEnabled(), emojiEnabled())) return null
        val image = read()
        return if (visualEnabled(input, imageEnabled(), emojiEnabled())) image else null
    }

    fun requestInput(input: AnalysisInput, enabled: Boolean): AnalysisInput {
        return requestInput(input, enabled, enabled)
    }

    fun requestInput(input: AnalysisInput, imageEnabled: Boolean, emojiEnabled: Boolean): AnalysisInput {
        check(!blocked(input, imageEnabled, emojiEnabled)) { disabledMessage(input) }
        return if (visualEnabled(input, imageEnabled, emojiEnabled)) input else input.copy(imageKey = null,
            imageDataUri = null, imageDataUris = emptyList(), imageExpectedCount = 0,
            imageAccompaniesText = false, imageUnavailable = false)
    }
}
