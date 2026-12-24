package dev.jev.wechatmood.core

import android.content.Context
import android.os.Bundle
import android.os.SystemClock
import dev.jev.wechatmood.reply.ReplyAmbient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors

object ModulePrefs {
    const val FILE_NAME = "wechatmood_config"
    const val KEY_EXPLORE = "explore_mode"
    const val KEY_MOMENTS_ANTI_DELETE = "moments_anti_delete"
    const val KEY_CHAT_ANTI_RECALL = "chat_anti_recall"
    const val KEY_CHAT_ANTI_RECALL_OUTGOING = "chat_anti_recall_outgoing"
    const val KEY_CHAT_ANTI_RECALL_BADGE = "chat_anti_recall_badge"
    const val KEY_WECHAT_TAB_BAR_GLASS_ENABLED = "wechat_tab_bar_glass_enabled"
    const val KEY_LOCAL_FTS_ENABLED = "local_fts_enabled"
    const val KEY_WEATHER_ENABLED = "reply_weather_enabled"
    const val KEY_WEATHER_REFRESH_MINUTES = WeatherRefresh.KEY
    @Volatile private var context: Context? = null
    @Volatile private var analysisAmbient = ReplyAmbient()
    @Volatile private var conversations: ConversationSwitches? = null
    @Volatile private var accounts: AnalysisAccountAccess? = null
    @Volatile private var onAnalysisInputsReady: () -> Unit = {}
    internal fun bindAccounts(access: AnalysisAccountAccess) { accounts = access }
    internal fun bindAnalysisRefresh(refresh: () -> Unit) { onAnalysisInputsReady = refresh }
    private fun pendingAccountScope() = accounts?.pendingAccountScope() ?: "pending:unbound"
    private val manualAnalysis = ManualAnalysis()
    private val analysisSnapshots = AnalysisSnapshots()
    private val learnedContextWorker = Executors.newSingleThreadExecutor { task -> Thread(task, "yanwai-analysis-context") }
    private val learnedContexts = AnalysisLearnedContextCache({ learnedContextWorker.execute(it) }, {
        analysisSnapshots.clear()
        runCatching { onAnalysisInputsReady() }
    })
    private val session: SettingsSession = SettingsSession {
        dev.jev.wechatmood.analysis.SignalAnalyzer.resetSettings()
        analysisSnapshots.clear()
        learnedContexts.clear()
    }.apply {
        onChatAntiRecallChanged = {
            if (context?.packageName == "com.tencent.mm") {
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    dev.jev.wechatmood.hook.ChatAntiRecall.refreshBoundRows()
                }
            }
        }
        onCardPaletteChanged = {
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                val settings = analysisSettings()
                dev.jev.wechatmood.hook.BubbleDecorator.updatePalette(settings?.cardPalette ?: CardPalette.DEFAULT)
                dev.jev.wechatmood.hook.MomentsInlineAnalysisCard.refreshVisiblePalette(
                    settings?.cardPalette ?: CardPalette.DEFAULT)
            }
        }
        onGlassMaterialChanged = {
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                dev.jev.wechatmood.glass.LiquidGlass.refreshAll()
                dev.jev.wechatmood.hook.FrostedAnalysisView.refreshAttachedMaterials()
            }
        }
        onWeChatTabBarGlassChanged = {
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                dev.jev.wechatmood.hook.WeChatTabBarGlassHooks.refreshAll()
            }
        }
    }
    private val bridgeWorker = Executors.newSingleThreadExecutor { task -> Thread(task, "yanwai-settings") }
    private val cacheWorker = Executors.newSingleThreadExecutor { task -> Thread(task, "yanwai-settings-cache") }
    private val snapshotWriter = SettingsSnapshotWriter<Bundle>({ cacheWorker.execute(it) }, SettingsSync::sameSnapshot,
        { raw -> context?.takeIf { it.packageName == "com.tencent.mm" }?.let { SettingsSnapshotCache.save(it, raw) } ?: true },
        { context?.takeIf { it.packageName == "com.tencent.mm" }?.let(SettingsSnapshotCache::clear) ?: true },
        { result ->
            if (result.status == SettingsSnapshotWriteStatus.FAILED) MoodLog.e(
                "SNAPSHOT_WRITE_FAILED generation=${result.order.generation} revision=${result.order.revision} roles=${result.order.rolesRevision} order=${result.order.sequence}",
                result.error)
        })
    val lastSnapshotWrite get() = snapshotWriter.lastResult
    private val bridge = SettingsBridge(session, { bridgeWorker.execute(it) },
        SystemClock::elapsedRealtime, ::readSettings, ::reportNow, snapshotWriter, ::adopted)
    val settingsSnapshots get() = session.snapshots
    @Volatile var lastBridgeError: String? = null
        private set
    private var lastFailureSignature = ""
    private var lastFailureAt = -60_000L
    private var lastReportAt = -15_000L

    @Synchronized private fun failure(operation: String, error: Throwable) {
        val detail = "$operation：${error.javaClass.simpleName} ${error.message.orEmpty()}"
        lastBridgeError = MoodLog.sanitize(detail).take(600)
        val now = SystemClock.elapsedRealtime()
        if (detail != lastFailureSignature || now - lastFailureAt >= 60_000L) {
            MoodLog.e(operation, error)
            lastFailureSignature = detail
            lastFailureAt = now
        }
    }

    @Synchronized private fun connected() {
        if (lastBridgeError != null) MoodLog.i("BRIDGE_RECOVERED 设置服务连接恢复")
        lastBridgeError = null
        lastFailureSignature = ""
        warmReplySnapshot()
    }

    @Volatile private var warmScheduled = false

    /**
     * 连上一次成功就把角色列表留在微信进程里。
     * 否则「帮我回」要等用户主动打开抽屉才写缓存，冷启动时就没得回退。
     */
    private fun warmReplySnapshot() {
        val ctx = context ?: return
        if (ctx.packageName != "com.tencent.mm") return
        if (warmScheduled) return
        val current = session.current ?: return
        val generation = current.generation
        val version = "${current.generation}:${current.rolesRevision}"
        warmScheduled = true
        bridgeWorker.execute {
            runCatching {
                val response = SettingsTransport.call(ctx, "reply_role_list", null,
                    Bundle().apply { putString(SettingsProvider.KEY_GENERATION, generation) })
                val roles = response?.getStringArrayList("roles") ?: return@runCatching
                ReplySnapshotCache.saveRoles(ctx, roles, version)
                MoodLog.i("REPLY_ROLES_WARMED count=${roles.size}")
            }.onFailure {
                warmScheduled = false
                MoodLog.w("REPLY_ROLES_WARM_FAILED ${it.javaClass.simpleName}")
            }
        }
    }
    fun init(context: Context) {
        val app = context.applicationContext ?: context
        this.context = app
        dev.jev.wechatmood.usage.TokenUsageMonitor.init(app)
        AnalysisResultCache.init(app)
        // 记忆子系统只在被显式开启后才会读写；这里仅缓存 applicationContext，不触发任何整理。
        dev.jev.wechatmood.memory.HostMemory.init(app)
        if (app.packageName == "com.tencent.mm" && conversations == null) {
            val local = app.getSharedPreferences("yanwai_conversations", Context.MODE_PRIVATE)
            conversations = ConversationSwitches(local.getStringSet("enabled_chats", emptySet()).orEmpty()) {
                local.edit().putStringSet("enabled_chats", it).commit()
            }
        }
        // Register before reading so a save racing with initial loading cannot be missed.
        runCatching { SettingsSync.register(app, ::receiveSettings) }
            .onFailure { MoodLog.e("SYNC_REGISTER_FAILED", it) }
        if (app.packageName == "com.tencent.mm") {
            // 旧抽屉键从未进入模型请求；只清理它，不能把它迁成全局值覆盖模块设置。
            bridgeWorker.execute {
                val local = app.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)
                runCatching {
                    if (local.contains(dev.jev.wechatmood.reply.ReplySettings.KEY_THINKING_EFFORT)) {
                        check(local.edit().remove(dev.jev.wechatmood.reply.ReplySettings.KEY_THINKING_EFFORT).commit())
                    }
                }.onFailure { MoodLog.e("LEGACY_EFFORT_CLEANUP_FAILED", it) }
            }
            // 主进程可能被厂商后台策略挡住：先用上次成功的加密快照让功能立刻可用，
            // 再异步刷新真实配置（广播或 Provider 成功后会覆盖）。
            cachedSnapshot()?.let { snapshot ->
                val decision = bridge.restore(snapshot)
                MoodLog.i("SNAPSHOT_RESTORED revision=${snapshot.settings.revision} decision=$decision")
            }
            requestReload(force = true)
        } else reload(force = true)
    }

    private fun cachedSnapshot(): SettingsCandidate<Bundle>? = runCatching {
        SettingsSnapshotCache.load(requireNotNull(context))?.let { SettingsSync.candidate(it, ::withLocalVariants) }
    }.onFailure { MoodLog.e("SNAPSHOT_RESTORE_FAILED", it) }.getOrNull()

    private fun receiveSettings(bundle: Bundle) {
        val candidate = SettingsSync.candidate(bundle, ::withLocalVariants)
        if (candidate == null) { MoodLog.w("SYNC_INVALID 广播配置不完整"); return }
        // Invalidate a changed installation immediately, without waiting for Provider I/O.
        val decision = bridge.receive(candidate)
        MoodLog.i("SYNC_RECEIVED revision=${candidate.settings.revision} decision=$decision；广播送达不代表设置服务可访问")
    }
    /** Adopt an acknowledged settings write before the next chat scan or broadcast delivery. */
    internal fun acceptSettingsUpdate(bundle: Bundle) = receiveSettings(bundle)
    fun applyLocalSettings(bundle: Bundle) {
        if (context?.packageName != "dev.jev.wechatmood") return
        SettingsSync.candidate(bundle)?.let(bridge::receive)
    }
    fun requestReload(force: Boolean = false) = bridge.requestReload(force)
    fun reload(force: Boolean = false) = bridge.reload(force)

    /** Transport only: an overlapping read has no cache or session side effects. */
    private fun readSettings(): SettingsCandidate<Bundle>? = runCatching {
        val result = SettingsTransport.call(requireNotNull(context), "config", null, null)
            ?: error("设置服务无响应或不可见；检查隐藏应用列表规则及微信分身所在空间")
        requireNotNull(SettingsSync.candidate(result, ::withLocalVariants)) { "设置服务返回的配置不完整" }
    }.onFailure { failure("BRIDGE_READ_FAILED", it) }.getOrNull()

    private fun adopted(snapshot: RuntimeSettings, fromProvider: Boolean) {
        MoodLog.protect(snapshot.reply.apiKey)
        MoodLog.protect(snapshot.intent.llm.apiKey)
        if (fromProvider) connected()
    }

    enum class EffortScope(val key: String, val providerMethod: String) {
        REPLY(dev.jev.wechatmood.reply.ReplySettings.KEY_THINKING_EFFORT, SettingsProvider.REPLY_EFFORT_PUT),
        ANALYSIS(IntentSettings.KEY_THINKING_EFFORT, SettingsProvider.INTENT_EFFORT_PUT),
        MEMORY(dev.jev.wechatmood.memory.MemorySettings.KEY_THINKING_EFFORT, SettingsProvider.MEMORY_EFFORT_PUT),
    }

    /** Always dispatch before transport; callers display only session.current after completion. */
    suspend fun saveEffort(scope: EffortScope, effort: dev.jev.wechatmood.reply.ThinkingEffort): Boolean = withContext(Dispatchers.IO) {
        var saved = false
        var acknowledged: RuntimeSettings? = null
        runCatching {
            bridge.update {
                val current = requireNotNull(session.current) { "设置尚未连接" }
                val response = requireNotNull(SettingsTransport.call(requireNotNull(context), scope.providerMethod,
                    effort.name, Bundle().apply { putString(SettingsProvider.KEY_GENERATION, current.generation) })) {
                    "思考强度保存服务无响应"
                }
                saved = response.getBoolean("saved")
                requireNotNull(response.getBundle("config")?.let { SettingsSync.candidate(it, ::withLocalVariants) }) {
                    "思考强度保存回执不完整"
                }.also { acknowledged = it.settings }
            }
        }.onFailure { failure("EFFORT_SAVE_FAILED scope=${scope.name}", it) }.isSuccess && saved &&
            acknowledged?.let { ack -> session.current?.let {
                it.generation == ack.generation && it.revision >= ack.revision && it.rolesRevision >= ack.rolesRevision
            } } == true
    }

    suspend fun saveThinkingEffort(effort: dev.jev.wechatmood.reply.ThinkingEffort): Boolean =
        saveEffort(EffortScope.REPLY, effort)

    /**
     * 面板的「生成条数」直接写微信进程本地 prefs（不经过 Provider 快照）。
     * 有本地值就以它为准，没写过才沿用 Provider 快照里的条数。
     */
    private fun localVariants(): Int? {
        val ctx = context ?: return null
        val prefs = ctx.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)
        if (!prefs.contains(dev.jev.wechatmood.reply.ReplySettings.KEY_VARIANT_COUNT)) return null
        return runCatching {
            prefs.getInt(dev.jev.wechatmood.reply.ReplySettings.KEY_VARIANT_COUNT,
                dev.jev.wechatmood.reply.ReplySettings.DEFAULT_VARIANTS)
        }.getOrNull()
    }

    private fun withLocalVariants(snapshot: RuntimeSettings): RuntimeSettings =
        localVariants()?.let(snapshot::withReplyVariants) ?: snapshot
    // No verified snapshot means disabled; a lost connection preserves the last explicit choice.
    val bridgeAvailable get() = session.current != null
    fun analysisSettings() = session.current
    val analysisImageEnabled get() = session.current?.analysisImageEnabled ?: AnalysisSettings.DEFAULT_IMAGE_ENABLED
    val analysisEmojiEnabled get() = session.current?.analysisEmojiEnabled ?: AnalysisSettings.DEFAULT_EMOJI_ENABLED
    val analysisMediaEnabled get() = analysisImageEnabled || analysisEmojiEnabled
    val analysisContextEnabled get() = session.current?.analysisContextEnabled ?: AnalysisSettings.DEFAULT_CONTEXT_ENABLED
    val analysisLocationEnabled get() = session.current?.analysisLocationEnabled ?: AnalysisSettings.DEFAULT_LOCATION_ENABLED
    val weatherRefreshMinutes get() = WeatherRefresh.normalize(session.current?.weatherRefreshMinutes ?: WeatherRefresh.DEFAULT)
    val glassMaterial get() = session.current?.glassMaterial ?: GlassMaterialSettings.DEFAULT
    val wechatTabBarGlassEnabled get() = session.current?.wechatTabBarGlassEnabled == true
    val localFtsEnabled: Boolean get() {
        val snapshot = session.current
        if (snapshot != null) return snapshot.localFtsEnabled
        val ctx = context ?: return false
        return ctx.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_LOCAL_FTS_ENABLED, false)
    }
    val momentsLocationEnabled get() = session.current?.momentsLocationEnabled ?: AnalysisSettings.DEFAULT_MOMENTS_LOCATION_ENABLED
    val analysisContextBefore get() = (session.current?.analysisContextBefore ?: AnalysisSettings.DEFAULT_CONTEXT_BEFORE)
        .coerceIn(0, AnalysisSettings.MAX_CONTEXT_COUNT)
    val analysisContextAfter get() = (session.current?.analysisContextAfter ?: AnalysisSettings.DEFAULT_CONTEXT_AFTER)
        .coerceIn(0, AnalysisSettings.MAX_CONTEXT_COUNT)
    fun replySettings(): dev.jev.wechatmood.reply.ReplySettings {
        val current = session.current?.reply ?: return dev.jev.wechatmood.reply.ReplySettings.empty()
        // 生成前再叠加一次本地条数，避免面板刚写完就点生成、快照还没刷新的竞态。
        return localVariants()?.let(current::withVariants) ?: current
    }
    fun polishConfig(): dev.jev.wechatmood.reply.PolishConfig =
        session.current?.polish ?: dev.jev.wechatmood.reply.PolishConfig()
    fun mcpServers() = session.current?.mcpServers.orEmpty()
    suspend fun saveMcpServers(servers: List<dev.jev.wechatmood.mcp.McpServer>): Boolean = withContext(Dispatchers.IO) {
        val ctx = context ?: return@withContext false
        val extras = Bundle().apply {
            putString(dev.jev.wechatmood.mcp.McpConfig.CONFIG_EXTRA, dev.jev.wechatmood.mcp.McpConfig.encode(servers))
        }
        val snapshot = SettingsTransport.call(ctx, dev.jev.wechatmood.mcp.McpConfig.METHOD_PUT, null, extras)
            ?.let(SettingsSync::decode) ?: return@withContext false
        session.accept(snapshot) != SettingsAcceptance.NEEDS_VERIFICATION
    }
    suspend fun agentHistory(): String = withContext(Dispatchers.IO) {
        val ctx = context ?: return@withContext "[]"
        SettingsTransport.call(ctx, SettingsProvider.AGENT_HISTORY_GET, null, null)
            ?.getString(SettingsProvider.KEY_AGENT_HISTORY) ?: "[]"
    }
    suspend fun saveAgentHistory(history: String): Boolean = withContext(Dispatchers.IO) {
        val ctx = context ?: return@withContext false
        val extras = Bundle().apply { putString(SettingsProvider.KEY_AGENT_HISTORY, history) }
        SettingsTransport.call(ctx, SettingsProvider.AGENT_HISTORY_PUT, null, extras)?.getBoolean("saved") == true
    }
    val canGenerateReply get() = session.current?.canGenerateReply == true
    internal fun localWeatherEnabled(ctx: Context) =
        ctx.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE).getBoolean(KEY_WEATHER_ENABLED, false)

    internal fun localWeatherRefreshMinutes(ctx: Context) = WeatherRefresh.normalize(runCatching {
        ctx.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE).getInt(WeatherRefresh.KEY, WeatherRefresh.DEFAULT)
    }.getOrDefault(WeatherRefresh.DEFAULT))

    /** The setting and location grant belong to the module UID. Host reads use the settings bridge. */
    val weatherEnabled: Boolean get() {
        val ctx = context ?: return false
        return if (ctx.packageName == "com.tencent.mm") readWeather(ctx, KEY_WEATHER_ENABLED)?.getBoolean(KEY_WEATHER_ENABLED) == true
        else localWeatherEnabled(ctx)
    }

    private fun readWeather(ctx: Context, field: String? = null): Bundle? = try {
        SettingsTransport.call(ctx, SettingsProvider.REPLY_WEATHER, field, null)
    } catch (_: Exception) {
        null
    }

    internal suspend fun replyAmbient(): ReplyAmbient {
        val ctx = context ?: return ReplyAmbient()
        if (ctx.packageName != "com.tencent.mm") return ReplyAmbient()
        return withContext(Dispatchers.IO) { ReplyEnvironment.fromBundle(readWeather(ctx)) }
    }

    internal fun cacheAnalysisAmbient(value: ReplyAmbient) { analysisAmbient = value.fresh(System.currentTimeMillis()) }
    private fun currentAnalysisAmbient() = analysisAmbient.fresh(System.currentTimeMillis())
    internal fun analysisAmbient() = currentAnalysisAmbient()

    /** 口吻/档案总开关：没连上设置服务时按关闭处理，宿主因此不采集、不注入。 */
    val conversationLearning get() = session.current?.conversationLearning == true
    /** Per-context routing switches; missing snapshots retain the current defaults. */
    val styleUsage get() = session.current?.styleUsage ?: ReplyContextSwitches.DEFAULT_STYLE
    val profileUsage get() = session.current?.profileUsage ?: ReplyContextSwitches.DEFAULT_PROFILE
    val exploreMode get() = session.current?.exploreMode == true
    val momentsAntiDelete get() = session.current?.momentsAntiDelete == true
    val chatAntiRecall get() = session.current?.chatAntiRecall == true
    val chatAntiRecallOutgoing get() = session.current?.chatAntiRecallOutgoing == true
    val chatAntiRecallBadge get() = ChatAntiRecallSettings.badge(session.current?.chatAntiRecallBadge)
    fun isChatEnabled(talker: String?) = conversations?.isEnabled(
        accounts?.analysisAccount(talker), talker) == true
    fun chatNeedsMigration(talker: String?) = conversations?.needsMigration(
        accounts?.analysisAccount(talker), talker) == true
    private fun isChatEnabled(input: AnalysisInput) = conversations?.isEnabled(input.accountScope, input.talker) == true
    fun canAnalyze(talker: String?) = isChatEnabled(talker) && session.current?.canAnalyze == true
    private fun scoped(input: AnalysisInput): AnalysisInput {
        val account = accounts?.accountScope(input) ?: pendingAccountScope()
        val key = dev.jev.wechatmood.reply.ReplyContactKey.of(account, input.talker)
        val background = if (key == null) dev.jev.wechatmood.reply.ContactBackground()
            else context?.let { ReplyIdentityBridge.background(it, key) }
        return input.copy(accountScope = account, background = background ?: dev.jev.wechatmood.reply.ContactBackground(),
            backgroundReady = background != null, settingsFingerprint = session.current?.analysisFingerprint().orEmpty(),
            ambient = currentAnalysisAmbient())
    }
    fun backgroundChanged(talker: String) {
        dev.jev.wechatmood.analysis.SignalAnalyzer.cancelConversation(talker)
        analysisSnapshots.clearConversation(talker)
    }
    fun backgroundCurrent(input: AnalysisInput): Boolean {
        val latest = scoped(input)
        return latest.accountScope == input.accountScope && latest.backgroundReady && latest.background == input.background &&
            latest.settingsFingerprint == input.settingsFingerprint
    }
    fun analysisInput(input: AnalysisInput): AnalysisInput {
        val base = configuredAnalysisContext(scoped(input))
        val needsAnalysis = isChatEnabled(base) || manualAnalysis.selectedInput(base) != null
        val current = if (needsAnalysis) enrichAnalysis(base)
            else base.copy(contactProfile = "", contactVoiceStyle = "", learnedContextReady = true)
        if (!current.accountScope.startsWith("pending:")) {
            manualAnalysis.resolveAccount(current, pendingAccountScope())
            if (!current.accountScope.startsWith("memory:"))
                manualAnalysis.resolveAccount(current, pendingAccountScope().replace("pending:", "memory:"))
        }
        val selected = manualAnalysis.selectedInput(current)?.copy(background = current.background, backgroundReady = current.backgroundReady,
            settingsFingerprint = current.settingsFingerprint, contactProfile = current.contactProfile,
            contactVoiceStyle = current.contactVoiceStyle, learnedContextReady = current.learnedContextReady,
            ambient = current.ambient)
            ?.let(::configuredAnalysisContext)
        return selected ?: if (isChatEnabled(current)) analysisSnapshots.resolve(current) else current
    }

    /** Re-apply live range settings to adapter-bound inputs before caching or submitting them. */
    private fun configuredAnalysisContext(input: AnalysisInput): AnalysisInput {
        val settings = session.current ?: return input
        val locationFiltered = if (settings.analysisLocationEnabled) input else input.copy(
            text = withoutLocation(input.text),
            context = input.context.filterNot { it.text.trimStart().startsWith("[位置]") })
        val beforeLimit = settings.analysisContextBefore.coerceIn(0, AnalysisSettings.MAX_CONTEXT_COUNT)
        val afterLimit = settings.analysisContextAfter.coerceIn(0, AnalysisSettings.MAX_CONTEXT_COUNT)
        if (!settings.analysisContextEnabled) return locationFiltered.copy(context = emptyList(),
            contextBeforeLimit = beforeLimit, contextAfterLimit = afterLimit)
        val before = locationFiltered.context.filterNot { it.isAfterTarget }.takeLast(beforeLimit)
        val after = locationFiltered.context.filter { it.isAfterTarget }.take(afterLimit)
        val selected = before + after
        return if (selected.size == locationFiltered.context.size && locationFiltered.contextBeforeLimit == beforeLimit &&
            locationFiltered.contextAfterLimit == afterLimit) locationFiltered
        else locationFiltered.copy(context = selected, contextBeforeLimit = beforeLimit, contextAfterLimit = afterLimit,
            coverage = locationFiltered.coverage.copy(truncated = locationFiltered.coverage.truncated ||
                selected.size != locationFiltered.context.size))
    }

    private fun withoutLocation(text: String): String = text.lineSequence()
        .filterNot { it.trimStart().startsWith("[位置]") }
        .joinToString("\n").trim()

    /** Attach only the learned material routed to analysis. Role/background identity remains separate. */
    private fun enrichAnalysis(input: AnalysisInput): AnalysisInput {
        val settings = session.current ?: return input.copy(contactProfile = "", contactVoiceStyle = "", learnedContextReady = true)
        val useProfile = settings.profileUsage.includes(ReplyContextScope.CHAT_ANALYSIS)
        val useStyle = settings.styleUsage.includes(ReplyContextScope.CHAT_ANALYSIS)
        if (!useProfile && !useStyle) return input.copy(contactProfile = "", contactVoiceStyle = "", learnedContextReady = true)
        val ctx = context ?: return input.copy(contactProfile = "", contactVoiceStyle = "", learnedContextReady = false)
        val cacheKey = input.copy(contactProfile = "", contactVoiceStyle = "", learnedContextReady = true).key
        val loaded = learnedContexts.getOrLoad(cacheKey) {
            val memory = if (useProfile) runCatching {
                dev.jev.wechatmood.memory.HostMemory.analysis(input, includeStyle = false)
                    ?.turn?.forReply()?.analysisContactProfile().orEmpty()
            }.getOrDefault("") else ""
            val style = if (useStyle && input.accountScope.matches(Regex("[0-9a-f]{64}"))) runCatching {
                dev.jev.wechatmood.memory.HostVoiceStyle.read(ctx, input.accountScope, input.talker)
                    .ifBlank { dev.jev.wechatmood.memory.HostVoiceStyle.readGeneral(ctx) }
            }.getOrDefault("") else if (useStyle) runCatching {
                dev.jev.wechatmood.memory.HostVoiceStyle.readGeneral(ctx)
            }.getOrDefault("") else ""
            AnalysisLearnedContextCache.Value(memory, style)
        }
        return if (loaded == null) input.copy(contactProfile = "", contactVoiceStyle = "", learnedContextReady = false)
        else input.copy(contactProfile = loaded.profile, contactVoiceStyle = loaded.voiceStyle, learnedContextReady = true)
    }
    fun shouldDisplay(input: AnalysisInput): Boolean =
        input.accountScope == accounts?.accountScope(input) &&
            manualAnalysis.allows(input, isChatEnabled(input))
    /** Keep descriptive card rows available to a user selection without treating them as scan targets. */
    fun isManuallySelected(input: AnalysisInput): Boolean = manualAnalysis.selectedInput(scoped(input)) != null
    fun canAnalyze(input: AnalysisInput): Boolean = input.backgroundReady && input.learnedContextReady && backgroundCurrent(input) && !input.accountScope.startsWith("pending:") &&
        shouldDisplay(input) && session.current?.canAnalyze == true
    fun selectMessage(input: AnalysisInput): Boolean = manualAnalysis.select(scoped(input))
    fun hideMessage(input: AnalysisInput): Boolean = manualAnalysis.hide(input)
    fun setChatEnabled(talker: String?, value: Boolean): Boolean = runCatching {
        val account = accounts?.analysisAccount(talker)
        val saved = conversations?.setEnabled(account, talker, value) == true
        // Only an explicit, successfully saved switch-off resets this chat's manual choices.
        if (saved && !value && talker != null) {
            manualAnalysis.clearConversation(account, talker)
            // Keep completed evidence/results. Disabling is not an instruction to re-analyze.
        }
        saved
    }.onFailure { MoodLog.e("CHAT_SWITCH_SAVE_FAILED 本地会话开关保存失败", it) }.getOrDefault(false)
    fun report(status: String) = bridge.report(status)

    private fun reportNow(status: String) {
        val now = SystemClock.elapsedRealtime()
        val includeLog = now - lastReportAt >= 15_000L
        runCatching {
            val extras = if (includeLog) Bundle().apply { putString("host_log", MoodLog.read().takeLast(48 * 1024)) } else null
            requireNotNull(SettingsTransport.call(requireNotNull(context), "report", MoodLog.sanitize(status).take(200), extras)) {
                "运行状态上报服务不可见"
            }
            if (includeLog) lastReportAt = now
        }.onFailure {
            // Read failures already carry the full bridge error; do not flood the log per message.
            if (lastBridgeError == null) failure("BRIDGE_REPORT_FAILED", it)
        }
    }
}

/** Host-owned account verification; core neither scans views nor reaches into hook databases. */
internal interface AnalysisAccountAccess {
    fun analysisAccount(talker: String?): String?
    fun accountScope(input: AnalysisInput): String
    fun pendingAccountScope(): String
}
