package dev.jev.wechatmood.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import dev.jev.wechatmood.mcp.McpServer

// Transport values stay in memory; only adopted raw snapshots may enter the encrypted cache.
class RuntimeSettings(val revision: Long,
    val exploreMode: Boolean, val generation: String,
    val reply: dev.jev.wechatmood.reply.ReplySettings = dev.jev.wechatmood.reply.ReplySettings.empty(),
    val replyConsent: Boolean = false, // Legacy wire field; manual generation no longer depends on it.
    val polish: dev.jev.wechatmood.reply.PolishConfig = dev.jev.wechatmood.reply.PolishConfig(),
    val intent: IntentSettings = IntentSettings(),
    val cardDisplay: CardDisplaySettings = CardDisplaySettings(),
    val emotion: EmotionSettings = EmotionSettings(), val rolesRevision: Long = 0,
    val cardPalette: CardPalette = CardPalette.DEFAULT,
    /** 「口吻与档案」总开关（MemoryStorage.enabled）；关闭时宿主不采集、不读取口吻。 */
    val conversationLearning: Boolean = false,
    val analysisMediaEnabled: Boolean = AnalysisMedia.DEFAULT_ENABLED,
    val analysisImageEnabled: Boolean = analysisMediaEnabled,
    val analysisEmojiEnabled: Boolean = analysisMediaEnabled,
    val analysisContextEnabled: Boolean = AnalysisSettings.DEFAULT_CONTEXT_ENABLED,
    val analysisContextBefore: Int = AnalysisSettings.DEFAULT_CONTEXT_BEFORE,
    val analysisContextAfter: Int = AnalysisSettings.DEFAULT_CONTEXT_AFTER,
    val analysisLocationEnabled: Boolean = AnalysisSettings.DEFAULT_LOCATION_ENABLED,
    val momentsLocationEnabled: Boolean = AnalysisSettings.DEFAULT_MOMENTS_LOCATION_ENABLED,
    val momentsAntiDelete: Boolean = false,
    val chatAntiRecall: Boolean = false,
    val chatAntiRecallOutgoing: Boolean = false,
    chatAntiRecallBadge: String = "icon",
    val wechatTabBarGlassEnabled: Boolean = false,
    val localFtsEnabled: Boolean = false,
    val memoryEffort: dev.jev.wechatmood.reply.ThinkingEffort = dev.jev.wechatmood.reply.ThinkingEffort.MINIMAL,
    /** Learned voice-style destinations; legacy snapshots migrate to chat/Moments reply switches. */
    val styleUsage: ReplyContextSwitches = ReplyContextSwitches.DEFAULT_STYLE,
    /** Learned contact-profile destinations; legacy snapshots migrate to all four switches. */
    val profileUsage: ReplyContextSwitches = ReplyContextSwitches.DEFAULT_PROFILE,
    weatherRefreshMinutes: Int = WeatherRefresh.DEFAULT,
    glassMaterial: GlassMaterialSettings = GlassMaterialSettings.DEFAULT,
    val mcpServers: List<McpServer> = emptyList()) {

    val weatherRefreshMinutes: Int = WeatherRefresh.normalize(weatherRefreshMinutes)

    val glassMaterial = glassMaterial.normalized
    val chatAntiRecallBadge = ChatAntiRecallSettings.badge(chatAntiRecallBadge)
    val emotionLlm get() = intent.llm
    val canGenerateReply get() = reply.isConfigured
    /**
     * 面板里的「条数」直接写在微信进程的本地 prefs 上，不经过 Provider 快照，
     * 所以由 ModulePrefs 在读快照后叠加，这里只负责换掉 reply 里的 variants。
     */
    fun withReplyVariants(variants: Int): RuntimeSettings {
        val normalized = dev.jev.wechatmood.reply.ReplySettings.variantsOf(variants)
        if (normalized == reply.variants) return this
        return RuntimeSettings(revision = revision, exploreMode = exploreMode, generation = generation,
            reply = reply.withVariants(normalized), replyConsent = replyConsent, polish = polish, intent = intent,
            cardDisplay = cardDisplay, emotion = emotion, rolesRevision = rolesRevision,
            cardPalette = cardPalette, conversationLearning = conversationLearning,
            analysisMediaEnabled = analysisMediaEnabled, analysisImageEnabled = analysisImageEnabled,
            analysisEmojiEnabled = analysisEmojiEnabled, analysisContextEnabled = analysisContextEnabled,
            analysisContextBefore = analysisContextBefore, analysisContextAfter = analysisContextAfter,
            analysisLocationEnabled = analysisLocationEnabled,
            momentsLocationEnabled = momentsLocationEnabled,
            momentsAntiDelete = momentsAntiDelete,
            chatAntiRecall = chatAntiRecall, chatAntiRecallOutgoing = chatAntiRecallOutgoing,
            chatAntiRecallBadge = chatAntiRecallBadge,
            wechatTabBarGlassEnabled = wechatTabBarGlassEnabled,
            localFtsEnabled = localFtsEnabled,
            memoryEffort = memoryEffort, styleUsage = styleUsage, profileUsage = profileUsage,
            weatherRefreshMinutes = weatherRefreshMinutes,
            glassMaterial = glassMaterial, mcpServers = mcpServers)
    }
    val canAnalyze get() = intent.llm.isConfigured
    // Media permission affects new requests, never invalidates or re-analyzes completed results.
    private val fingerprint: String by lazy {
        val base = AnalysisCacheKey.digest("analysis-llm-v3", generation, intent.llm.endpoint, intent.llm.apiKey,
            intent.llm.model, intent.llm.effort.name)
        val learned = if (styleUsage == ReplyContextSwitches.DEFAULT_STYLE && profileUsage == ReplyContextSwitches.DEFAULT_PROFILE) base
        else AnalysisCacheKey.digest(base, "learned-context-usage-v1", styleUsage.wire, profileUsage.wire)
        val analysisOptions = if (analysisImageEnabled == AnalysisSettings.DEFAULT_IMAGE_ENABLED &&
            analysisEmojiEnabled == AnalysisSettings.DEFAULT_EMOJI_ENABLED &&
            analysisContextEnabled == AnalysisSettings.DEFAULT_CONTEXT_ENABLED &&
            analysisContextBefore == AnalysisSettings.DEFAULT_CONTEXT_BEFORE &&
            analysisContextAfter == AnalysisSettings.DEFAULT_CONTEXT_AFTER &&
            analysisLocationEnabled == AnalysisSettings.DEFAULT_LOCATION_ENABLED) learned
        else AnalysisCacheKey.digest(learned, "analysis-options-v1", analysisImageEnabled.toString(),
            analysisEmojiEnabled.toString(), analysisContextEnabled.toString(),
            analysisContextBefore.coerceIn(0, AnalysisSettings.MAX_CONTEXT_COUNT).toString(),
            analysisContextAfter.coerceIn(0, AnalysisSettings.MAX_CONTEXT_COUNT).toString(),
            analysisLocationEnabled.toString())
        if (momentsLocationEnabled == AnalysisSettings.DEFAULT_MOMENTS_LOCATION_ENABLED) analysisOptions
        else AnalysisCacheKey.digest(analysisOptions, "moments-location-v1", momentsLocationEnabled.toString())
    }
    private val scopedFingerprint by lazy { AnalysisCacheKey.digest(fingerprint, rolesRevision.toString()) }
    fun analysisFingerprint(): String = scopedFingerprint
    /** Before thinking controls existed, the default fingerprint did not contain an effort. */
    internal fun legacyAnalysisFingerprint(): String? {
        if (styleUsage != ReplyContextSwitches.DEFAULT_STYLE || profileUsage != ReplyContextSwitches.DEFAULT_PROFILE) return null
        val effort = intent.llm.effort
        if (effort != dev.jev.wechatmood.reply.ThinkingEffort.MINIMAL) return null
        val old = AnalysisCacheKey.digest("analysis-llm-v2", generation,
            intent.llm.endpoint, intent.llm.apiKey, intent.llm.model)
        return AnalysisCacheKey.digest(old, rolesRevision.toString())
    }
    fun sameAnalysis(other: RuntimeSettings) = analysisFingerprint() == other.analysisFingerprint() &&
        emotion.reuseContext == other.emotion.reuseContext
}

enum class SettingsAcceptance { ADOPTED, IGNORED, NEEDS_VERIFICATION }

class SettingsSession(private val onAnalysisChanged: () -> Unit = {}) {
    var onCardPaletteChanged: () -> Unit = {}
    var onGlassMaterialChanged: () -> Unit = {}
    var onWeChatTabBarGlassChanged: () -> Unit = {}
    var onChatAntiRecallChanged: () -> Unit = {}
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
        val previousWeChatTabBarGlass = current?.wechatTabBarGlassEnabled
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
            val paletteChanged = current?.cardPalette != snapshot.cardPalette
            val glassMaterialChanged = current?.glassMaterial != snapshot.glassMaterial
            val wechatTabBarGlassChanged = previousWeChatTabBarGlass?.let {
                it != snapshot.wechatTabBarGlassEnabled
            } ?: snapshot.wechatTabBarGlassEnabled
            val recallChanged = current?.chatAntiRecall != snapshot.chatAntiRecall ||
                current?.chatAntiRecallOutgoing != snapshot.chatAntiRecallOutgoing ||
                current?.chatAntiRecallBadge != snapshot.chatAntiRecallBadge
            if (current?.sameAnalysis(snapshot) != true) {
                // Block new submissions while revoking old jobs and their ownership.
                current = null
                onAnalysisChanged()
                MoodStore.clear()
            }
            current = snapshot
            if (paletteChanged) onCardPaletteChanged()
            if (glassMaterialChanged) onGlassMaterialChanged()
            if (wechatTabBarGlassChanged) onWeChatTabBarGlassChanged()
            if (recallChanged) onChatAntiRecallChanged()
            return SettingsAcceptance.ADOPTED
        }
        return SettingsAcceptance.IGNORED
    }
}
