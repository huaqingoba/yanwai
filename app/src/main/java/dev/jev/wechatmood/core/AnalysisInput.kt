package dev.jev.wechatmood.core

import dev.jev.wechatmood.voice.VoiceSource
import dev.jev.wechatmood.voice.VoiceState
import dev.jev.wechatmood.reply.ReplyAmbient

data class ContextMessage(val speaker: String, val text: String, val createdAt: Long = 0, val messageId: Long = 0,
    val voice: VoiceSource? = null, val voiceState: VoiceState = if (voice == null) VoiceState.NONE else VoiceState.WAITING,
    val quoted: QuotedMessage? = null,
    /** True when this context row was sent after the target message. */
    val isAfterTarget: Boolean = false)

data class ContextCoverage(
    val source: String = "provided",
    val scanned: Int = 0,
    val omittedMedia: Int = 0,
    val unavailable: Int = 0,
    val omittedText: Int = 0,
    val invalidTime: Int = 0,
    val truncated: Boolean = false,
    val unavailableVoice: Int = 0,
)

data class AnalysisInput(
    val text: String,
    val talker: String,
    val context: List<ContextMessage> = emptyList(),
    val messageId: Long = 0,
    val speaker: String = "对方",
    val createdAt: Long = 0,
    val coverage: ContextCoverage = ContextCoverage(),
    val zoneId: String = java.util.TimeZone.getDefault().id,
    val voice: VoiceSource? = null,
    val voiceState: VoiceState = if (voice == null) VoiceState.NONE else VoiceState.WAITING,
    val quoted: QuotedMessage? = null,
    val accountScope: String = "",
    val background: dev.jev.wechatmood.reply.ContactBackground = dev.jev.wechatmood.reply.ContactBackground(),
    val backgroundReady: Boolean = true,
    val settingsFingerprint: String = "",
    val imageKey: String? = null,
    /** Present only while making a visual request. Row bindings and result caches retain the key. */
    val imageDataUri: String? = null,
    /** Multiple images are kept in stable visual order; imageDataUri remains the first-image compatibility field. */
    val imageDataUris: List<String> = imageDataUri?.let(::listOf).orEmpty(),
    val imageExpectedCount: Int = imageDataUris.size,
    /** Type 1 emoji retain their original text when visual analysis is disabled. */
    val imageHasText: Boolean = false,
    /** Type 47 and pure type 1 emoji/sticker media use the emoji switch. */
    val imageIsEmoji: Boolean = false,
    /** Some sources (for example a Moments post) have meaningful text and an attached image. */
    val imageAccompaniesText: Boolean = false,
    /** A source exposed an image, but it was unavailable locally; continue with text and disclose it. */
    val imageUnavailable: Boolean = false,
    /** Human-readable scope is part of the cache identity so range changes never reuse a stale result. */
    val analysisScope: String = "",
    /** Small privacy-filtered archive summary, populated only for verified contact-bound analysis. */
    val contactProfile: String = "",
    /** Learned contact voice style, routed independently from the archive summary. */
    val contactVoiceStyle: String = "",
    /** False only while learned context is being loaded off the UI thread. */
    val learnedContextReady: Boolean = true,
    val contextBeforeLimit: Int = AnalysisSettings.DEFAULT_CONTEXT_BEFORE,
    val contextAfterLimit: Int = AnalysisSettings.DEFAULT_CONTEXT_AFTER,
    val ambient: ReplyAmbient = ReplyAmbient(),
    /** Per-request user background or intent guidance, kept separate from message evidence. */
    val supplement: String = "",
) {
    val selectedImageDataUris: List<String> get() = imageDataUris.ifEmpty { imageDataUri?.let(::listOf).orEmpty() }
    internal fun ambientFingerprint(now: Long = System.currentTimeMillis()): String? {
        val valid = ambient.fresh(now)
        val weather = valid.weather
        if (valid.city.isBlank() && weather == null) return null
        return AnalysisCacheKey.digest("analysis-ambient-v1", valid.city, valid.locatedAt.toString(),
            weather?.time?.toString().orEmpty(), weather?.temperatureC?.toString().orEmpty(),
            weather?.code?.toString().orEmpty())
    }
    internal fun hasFreshAmbient(now: Long = System.currentTimeMillis()): Boolean = ambientFingerprint(now) != null
    val key: String get() = MoodStore.keyOf(text, talker, context, messageId, speaker, createdAt, coverage,
        zoneId + (voice?.let { "|voice:${it.key}:$voiceState" } ?: "") + imageKey?.let {
            "|image:$it:${imageAccompaniesText}:$imageUnavailable" + if (analysisScope.isBlank()) "" else ":$analysisScope:$imageExpectedCount"
        }.orEmpty() + (analysisScope.takeIf(String::isNotBlank)?.let { "|scope:$it" }.orEmpty()) +
            (contactProfile.takeIf(String::isNotBlank)?.let { "|profile:${dev.jev.wechatmood.core.AnalysisCacheKey.digest(it)}" }.orEmpty()) +
            (contactVoiceStyle.takeIf(String::isNotBlank)?.let { "|voice-style:${dev.jev.wechatmood.core.AnalysisCacheKey.digest(it)}" }.orEmpty()) +
            "|background:${background.revision}:$backgroundReady|settings:$settingsFingerprint" +
            ambientFingerprint()?.let { "|ambient:$it" }.orEmpty() +
            (supplement.takeIf(String::isNotBlank)?.let { "|supplement:${AnalysisCacheKey.digest(it)}" }.orEmpty()),
        quoted, accountScope)
}

object MessagePolicy {
    const val MAX_CHARACTERS = 1000
    const val MAX_CONTEXT_MESSAGES = 80
    const val MAX_CONTEXT_SCAN = 80
    const val MAX_CONTEXT_CHARACTERS = 12000

    fun textOrNull(text: String): String? {
        if (text.codePointCount(0, text.length) > MAX_CHARACTERS) return null
        return text.trim().takeIf { it.isNotEmpty() }
    }
}
