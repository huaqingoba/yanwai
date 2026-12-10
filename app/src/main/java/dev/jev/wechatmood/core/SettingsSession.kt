package dev.jev.wechatmood.core

// Memory only: credentials are not copied into WeChat's files or backups.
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
    /** 「按当前对话裁剪知识库」开关；默认关闭，注入内容与旧版逐字节相同。 */
    val knowledgeSelection: Boolean = false) {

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
            intent, cardDisplay, emotion, rolesRevision, cardOpacity, cardPalette, conversationLearning,
            knowledgeSelection)
    }
    val canAnalyze get() = if (emotion.source == EmotionSource.LLM) emotionLlm.isConfigured else api.isConfigured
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

class SettingsSession(private val onAnalysisChanged: () -> Unit = {}) {
    var onCardOpacityChanged: () -> Unit = {}
    @Volatile var current: RuntimeSettings? = null
        private set
    private var generation: String? = null
    private var pendingVerification = false
    private val retiredGenerations = mutableSetOf<String>()

    /** False asks the caller to verify a changed installation through the Provider. */
    @Synchronized fun accept(snapshot: RuntimeSettings?, fromProvider: Boolean = true): Boolean {
        // Transport failure is not a settings change. An explicit empty key is.
        if (snapshot == null) return true
        if (!fromProvider && snapshot.generation in retiredGenerations) return true
        if (!fromProvider && pendingVerification) return false
        if (generation != null && generation != snapshot.generation) {
            if (!fromProvider) {
                current = null // Do not use old credentials while a data reset is unverified.
                onAnalysisChanged()
                MoodStore.clear()
                pendingVerification = true
                return false
            }
            retiredGenerations.add(requireNotNull(generation))
            current = null
        }
        generation = snapshot.generation
        pendingVerification = false
        retiredGenerations.remove(snapshot.generation)
        if (snapshot.rolesRevision < (current?.rolesRevision ?: 0L)) return true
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
        }
        return true
    }
}
