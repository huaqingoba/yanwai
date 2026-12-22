package dev.jev.wechatmood.core

/** Shared analysis switches and their legacy migration rules. */
object AnalysisSettings {
    const val IMAGE_KEY = "analysis_image_enabled"
    const val EMOJI_KEY = "analysis_emoji_enabled"
    const val CONTEXT_KEY = "analysis_context_enabled"
    const val CONTEXT_BEFORE_KEY = "analysis_context_before"
    const val CONTEXT_AFTER_KEY = "analysis_context_after"
    const val LOCATION_KEY = "analysis_location_enabled"
    const val MOMENTS_LOCATION_KEY = "moments_location_enabled"

    const val DEFAULT_IMAGE_ENABLED = true
    const val DEFAULT_EMOJI_ENABLED = true
    const val DEFAULT_CONTEXT_ENABLED = true
    const val DEFAULT_CONTEXT_BEFORE = 24
    const val DEFAULT_CONTEXT_AFTER = 0
    const val DEFAULT_LOCATION_ENABLED = true
    const val DEFAULT_MOMENTS_LOCATION_ENABLED = true
    const val MAX_CONTEXT_COUNT = 50

    data class Values(
        val imageEnabled: Boolean = DEFAULT_IMAGE_ENABLED,
        val emojiEnabled: Boolean = DEFAULT_EMOJI_ENABLED,
        val contextEnabled: Boolean = DEFAULT_CONTEXT_ENABLED,
        val contextBefore: Int = DEFAULT_CONTEXT_BEFORE,
        val contextAfter: Int = DEFAULT_CONTEXT_AFTER,
        val locationEnabled: Boolean = DEFAULT_LOCATION_ENABLED,
        val momentsLocationEnabled: Boolean = DEFAULT_MOMENTS_LOCATION_ENABLED,
    ) {
        val mediaEnabled: Boolean get() = imageEnabled || emojiEnabled
        val isDefault: Boolean get() = imageEnabled == DEFAULT_IMAGE_ENABLED &&
            emojiEnabled == DEFAULT_EMOJI_ENABLED && contextEnabled == DEFAULT_CONTEXT_ENABLED &&
            contextBefore == DEFAULT_CONTEXT_BEFORE && contextAfter == DEFAULT_CONTEXT_AFTER &&
            locationEnabled == DEFAULT_LOCATION_ENABLED &&
            momentsLocationEnabled == DEFAULT_MOMENTS_LOCATION_ENABLED
    }

    /**
     * The old all-media key is consulted only until either new media key has been written.
     * This keeps an old explicit false working while making a first new-key save opt into the
     * new defaults for the other media kind.
     */
    fun read(read: (String) -> Any?): Values {
        val legacy = read(AnalysisMedia.KEY) as? Boolean ?: AnalysisMedia.DEFAULT_ENABLED
        val imageRaw = read(IMAGE_KEY) as? Boolean
        val emojiRaw = read(EMOJI_KEY) as? Boolean
        val anyNewMedia = imageRaw != null || emojiRaw != null
        val image = imageRaw ?: if (anyNewMedia || legacy) DEFAULT_IMAGE_ENABLED else false
        val emoji = emojiRaw ?: if (anyNewMedia || legacy) DEFAULT_EMOJI_ENABLED else false
        val context = read(CONTEXT_KEY) as? Boolean ?: DEFAULT_CONTEXT_ENABLED
        val before = (read(CONTEXT_BEFORE_KEY) as? Number)?.toInt()
            ?.coerceIn(0, MAX_CONTEXT_COUNT) ?: DEFAULT_CONTEXT_BEFORE
        val after = (read(CONTEXT_AFTER_KEY) as? Number)?.toInt()
            ?.coerceIn(0, MAX_CONTEXT_COUNT) ?: DEFAULT_CONTEXT_AFTER
        val location = read(LOCATION_KEY) as? Boolean ?: DEFAULT_LOCATION_ENABLED
        val momentsLocation = read(MOMENTS_LOCATION_KEY) as? Boolean ?: DEFAULT_MOMENTS_LOCATION_ENABLED
        return Values(image, emoji, context, before, after, location, momentsLocation)
    }

    fun keyAllowed(key: String): Boolean = key in setOf(
        IMAGE_KEY, EMOJI_KEY, CONTEXT_KEY, CONTEXT_BEFORE_KEY, CONTEXT_AFTER_KEY, LOCATION_KEY,
        MOMENTS_LOCATION_KEY)
}
