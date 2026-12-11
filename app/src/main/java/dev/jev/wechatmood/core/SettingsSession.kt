package dev.jev.wechatmood.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

// Transport values stay in memory; only adopted raw snapshots may enter the encrypted cache.
class RuntimeSettings(val revision: Long,
    val exploreMode: Boolean, val api: ApiSettings, val generation: String,
    val reply: dev.jev.wechatmood.reply.ReplySettings = dev.jev.wechatmood.reply.ReplySettings.empty(),
    val replyConsent: Boolean = false, // Legacy wire field; manual generation no longer depends on it.
    val intent: IntentSettings = IntentSettings(),
    val cardDisplay: CardDisplaySettings = CardDisplaySettings(),
    val emotion: EmotionSettings = EmotionSettings(), val rolesRevision: Long = 0,
    cardOpacity: Int = CardOpacity.DEFAULT,
    val cardPalette: CardPalette = CardPalette.DEFAULT,
    /** 「口吻与档案」总开关（MemoryStorage.enabled）；关闭时宿主不采集、不读取口吻。 */
    val conversationLearning: Boolean = false,
    val analysisMediaEnabled: Boolean = AnalysisMedia.DEFAULT_ENABLED) {

    val cardOpacity = CardOpacity.normalize(cardOpacity)
    val emotionLlm get() = if (emotion.reuseReply) reply else intent.llm
    val canGenerateReply get() = reply.isConfigured
    /**
     * 面板里的「条数」直接写在微信进程的本地 prefs 上，不经过 Provider 快照，
     * 所以由 ModulePrefs 在读快照后叠加，这里只负责换掉 reply 里的 variants。
     */
    fun withReplyVariants(variants: Int): RuntimeSettings {
        val normalized = dev.jev.wechatmood.reply.ReplySettings.variantsOf(variants)
        if (normalized == reply.variants) return this
        return RuntimeSettings(revision, exploreMode, api, generation, reply.withVariants(normalized), replyConsent,
            intent, cardDisplay, emotion, rolesRevision, cardOpacity, cardPalette, conversationLearning, analysisMediaEnabled)
    }
    val canAnalyze get() = if (emotion.source == EmotionSource.LLM) emotionLlm.isConfigured else api.isConfigured
    // Media permission affects new requests, never invalidates or re-analyzes completed results.
    private val fingerprint: String by lazy { if (emotion.source == EmotionSource.LLM)
        AnalysisCacheKey.digest("llm-emotion-v1", generation, emotionLlm.endpoint, emotionLlm.apiKey, emotionLlm.model, emotionLlm.effort.name)
        else AnalysisCacheKey.digest("jev-intent-v2", generation, api.endpoint, api.apiKey, api.model, intent.route.id,
            intent.llm.endpoint, intent.llm.apiKey, intent.llm.model, intent.llm.effort.name) }
    private val scopedFingerprint by lazy { AnalysisCacheKey.digest(fingerprint, rolesRevision.toString()) }
    fun analysisFingerprint(): String = scopedFingerprint
    /** Before thinking controls existed, the default fingerprint did not contain an effort. */
    internal fun legacyAnalysisFingerprint(): String? {
        val effort = if (emotion.source == EmotionSource.LLM) emotionLlm.effort else intent.llm.effort
        if (effort != dev.jev.wechatmood.reply.ThinkingEffort.MINIMAL) return null
        val old = if (emotion.source == EmotionSource.LLM)
            AnalysisCacheKey.digest("llm-emotion-v1", generation, emotionLlm.endpoint, emotionLlm.apiKey, emotionLlm.model)
        else AnalysisCacheKey.digest("jev-intent-v2", generation, api.endpoint, api.apiKey, api.model, intent.route.id,
            intent.llm.endpoint, intent.llm.apiKey, intent.llm.model)
        return AnalysisCacheKey.digest(old, rolesRevision.toString())
    }
    fun sameAnalysis(other: RuntimeSettings) = analysisFingerprint() == other.analysisFingerprint() &&
        emotion.reuseContext == other.emotion.reuseContext
}

enum class SettingsAcceptance { ADOPTED, IGNORED, NEEDS_VERIFICATION }

class SettingsSession(private val onAnalysisChanged: () -> Unit = {}) {
    var onCardOpacityChanged: () -> Unit = {}
    private val state = MutableStateFlow<RuntimeSettings?>(null)
    val snapshots = state.asStateFlow()
    var current: RuntimeSettings?
        get() = state.value
        private set(value) { state.value = value }
    private var generation: String? = null
    private var pendingVerification = false
    private val retiredGenerations = mutableSetOf<String>()

    /** Only ADOPTED authorizes persistence; transport failure never revokes a valid snapshot. */
    @Synchronized fun accept(snapshot: RuntimeSettings?, fromProvider: Boolean = true): SettingsAcceptance {
        // Transport failure is not a settings change. An explicit empty key is.
        if (snapshot == null) return SettingsAcceptance.IGNORED
        if (snapshot.generation in retiredGenerations) return SettingsAcceptance.IGNORED
        if (!fromProvider && pendingVerification) return SettingsAcceptance.NEEDS_VERIFICATION
        // Once a signed reset invalidated this installation, even a later old read cannot revive it.
        if (pendingVerification && snapshot.generation == generation) return SettingsAcceptance.NEEDS_VERIFICATION
        if (generation != null && generation != snapshot.generation) {
            if (!fromProvider) {
                current = null // Do not use old credentials while a data reset is unverified.
                onAnalysisChanged()
                MoodStore.clear()
                pendingVerification = true
                return SettingsAcceptance.NEEDS_VERIFICATION
            }
            retiredGenerations.add(requireNotNull(generation))
            current = null
        }
        generation = snapshot.generation
        pendingVerification = false
        if (snapshot.rolesRevision < (current?.rolesRevision ?: 0L)) return SettingsAcceptance.IGNORED
        if (snapshot.revision >= (current?.revision ?: -1L)) {
            val appearanceChanged = current?.cardOpacity != snapshot.cardOpacity ||
                current?.cardPalette != snapshot.cardPalette
            if (current?.sameAnalysis(snapshot) != true) {
                // Block new submissions while revoking old jobs and their ownership.
                current = null
                onAnalysisChanged()
                MoodStore.clear()
            }
            current = snapshot
            if (appearanceChanged) onCardOpacityChanged()
            return SettingsAcceptance.ADOPTED
        }
        return SettingsAcceptance.IGNORED
    }
}
