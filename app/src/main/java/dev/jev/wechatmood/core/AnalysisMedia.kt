package dev.jev.wechatmood.core

/** Controls new analysis requests only; reply attachments and completed caches are independent. */
object AnalysisMedia {
    const val KEY = "analysis_media_enabled"
    const val DEFAULT_ENABLED = true
    const val DISABLED_MESSAGE = "已关闭图片分析"

    fun enabled(read: (String) -> Any?): Boolean = read(KEY) as? Boolean ?: DEFAULT_ENABLED

    fun blocked(input: AnalysisInput, enabled: Boolean): Boolean =
        !enabled && input.imageKey != null && !input.imageHasText && !input.imageAccompaniesText

    /** Guard both pixel access and the encoded result against a live settings change. */
    suspend fun capture(enabled: () -> Boolean, read: suspend () -> String?): String? {
        if (!enabled()) return null
        val image = read()
        return if (enabled()) image else null
    }

    fun requestInput(input: AnalysisInput, enabled: Boolean): AnalysisInput {
        check(!blocked(input, enabled)) { DISABLED_MESSAGE }
        return if (enabled) input else input.copy(imageKey = null, imageDataUri = null, imageDataUris = emptyList(), imageExpectedCount = 0,
            imageAccompaniesText = false, imageUnavailable = false)
    }
}
