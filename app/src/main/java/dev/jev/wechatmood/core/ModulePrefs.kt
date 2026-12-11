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
    const val KEY_API_KEY = "api_key"
    const val KEY_API_BASE = "api_base"
    const val KEY_API_PROVIDER = "api_provider"
    const val KEY_API_MODEL = "api_model"
    const val KEY_WEATHER_ENABLED = "reply_weather_enabled"
    @Volatile private var context: Context? = null
    @Volatile private var conversations: ConversationSwitches? = null
    private val manualAnalysis = ManualAnalysis()
    private val analysisSnapshots = AnalysisSnapshots()
    private val session: SettingsSession = SettingsSession {
        dev.jev.wechatmood.analysis.SignalAnalyzer.resetSettings()
        analysisSnapshots.clear()
    }.apply {
        onCardOpacityChanged = {
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                val settings = analysisSettings()
                dev.jev.wechatmood.hook.BubbleDecorator.updateOpacity(
                    settings?.cardOpacity ?: CardOpacity.DEFAULT,
                    settings?.cardPalette ?: CardPalette.DEFAULT)
            }
        }
    }
    private val bridgeWorker = Executors.newSingleThreadExecutor { task -> Thread(task, "yanwai-settings") }
    private val bridge = SettingsBridge(session, { bridgeWorker.execute(it) },
        SystemClock::elapsedRealtime, ::readSettings, ::reportNow)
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
            // 主进程可能被厂商后台策略挡住：先用上次成功的加密快照让功能立刻可用，
            // 再异步刷新真实配置（广播或 Provider 成功后会覆盖）。
            cachedSnapshot()?.let { snapshot ->
                session.accept(snapshot, fromProvider = false)
                MoodLog.i("SNAPSHOT_RESTORED revision=${snapshot.revision}")
            }
            requestReload(force = true)
        } else reload(force = true)
    }

    private fun cachedSnapshot(): RuntimeSettings? = runCatching {
        SettingsSnapshotCache.load(requireNotNull(context))?.let(SettingsSync::decode)?.let(::withLocalVariants)
    }.getOrNull()

    private fun receiveSettings(bundle: Bundle) {
        val snapshot = SettingsSync.decode(bundle)?.let(::withLocalVariants)
        if (snapshot == null) { MoodLog.w("SYNC_INVALID 广播配置不完整"); return }
        // Invalidate a changed installation immediately, without waiting for Provider I/O.
        bridge.receive(snapshot)
        // 被拒绝的广播（未验证的重置、已退休的 generation、较旧的 revision）不能覆盖磁盘回落，
        // 否则下次冷启动会拿会话从未采纳过的凭据恢复。
        if (analysisSettings()?.revision == snapshot.revision) context?.let { SettingsSnapshotCache.save(it, bundle) }
        MoodLog.protect(snapshot.api.apiKey)
        MoodLog.protect(snapshot.reply.apiKey)
        MoodLog.protect(snapshot.intent.llm.apiKey)
        MoodLog.i("SYNC_RECEIVED revision=${snapshot.revision}；广播送达不代表设置服务可访问")
    }
    fun applyLocalSettings(bundle: Bundle) {
        if (context?.packageName != "dev.jev.wechatmood") return
        SettingsSync.decode(bundle)?.let(bridge::receive)
    }
    fun requestReload(force: Boolean = false) = bridge.requestReload(force)
    fun reload(force: Boolean = false) = bridge.reload(force)

    private fun readSettings(): RuntimeSettings? = runCatching {
        val result = SettingsTransport.call(requireNotNull(context), "config", null, null)
            ?: error("设置服务无响应或不可见；检查隐藏应用列表规则及微信分身所在空间")
        val decoded = requireNotNull(SettingsSync.decode(result)?.let(::withLocalVariants)) { "设置服务返回的配置不完整" }
        // 拿到一次就落一份加密快照，供下次微信冷启动时立刻可用。
        context?.let { SettingsSnapshotCache.save(it, result) }
        decoded.also { MoodLog.protect(it.api.apiKey); MoodLog.protect(it.reply.apiKey); MoodLog.protect(it.intent.llm.apiKey); connected() }
    }.onFailure { failure("BRIDGE_READ_FAILED", it) }.getOrNull()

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
    fun replySettings(): dev.jev.wechatmood.reply.ReplySettings {
        val current = session.current?.reply ?: return dev.jev.wechatmood.reply.ReplySettings.empty()
        // 生成前再叠加一次本地条数，避免面板刚写完就点生成、快照还没刷新的竞态。
        return localVariants()?.let(current::withVariants) ?: current
    }
    val canGenerateReply get() = session.current?.canGenerateReply == true
    internal fun localWeatherEnabled(ctx: Context) =
        ctx.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE).getBoolean(KEY_WEATHER_ENABLED, false)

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

    /** 口吻/档案总开关：没连上设置服务时按关闭处理，宿主因此不采集、不注入。 */
    val conversationLearning get() = session.current?.conversationLearning == true
    val exploreMode get() = session.current?.exploreMode == true
    val apiKey get() = session.current?.api?.apiKey.orEmpty()
    fun apiSettings(): ApiSettings = session.current?.api ?: ApiSettings.fromInput(ApiSettings.DEFAULT_ENDPOINT, "")
    fun isChatEnabled(talker: String?) = conversations?.isEnabled(
        dev.jev.wechatmood.hook.MessageSniffer.analysisAccount(talker), talker) == true
    fun chatNeedsMigration(talker: String?) = conversations?.needsMigration(
        dev.jev.wechatmood.hook.MessageSniffer.analysisAccount(talker), talker) == true
    private fun isChatEnabled(input: AnalysisInput) = conversations?.isEnabled(input.accountScope, input.talker) == true
    fun canAnalyze(talker: String?) = isChatEnabled(talker) && session.current?.canAnalyze == true
    private fun scoped(input: AnalysisInput): AnalysisInput {
        val account = dev.jev.wechatmood.hook.ReplyDatabaseHistory.accountScope(input)
        val key = dev.jev.wechatmood.reply.ReplyContactKey.of(account, input.talker)
        val background = if (key == null) dev.jev.wechatmood.reply.ContactBackground()
            else context?.let { ReplyIdentityBridge.background(it, key) }
        return input.copy(accountScope = account, background = background ?: dev.jev.wechatmood.reply.ContactBackground(),
            backgroundReady = background != null, settingsFingerprint = session.current?.analysisFingerprint().orEmpty())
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
        val current = scoped(input)
        if (!current.accountScope.startsWith("pending:")) {
            manualAnalysis.resolveAccount(current, dev.jev.wechatmood.hook.ReplyDatabaseHistory.pendingAccountScope())
            if (!current.accountScope.startsWith("memory:"))
                manualAnalysis.resolveAccount(current, dev.jev.wechatmood.hook.ReplyDatabaseHistory.pendingAccountScope().replace("pending:", "memory:"))
        }
        val selected = manualAnalysis.selectedInput(current)?.copy(background = current.background, backgroundReady = current.backgroundReady,
            settingsFingerprint = current.settingsFingerprint)
        return selected ?: if (isChatEnabled(current)) analysisSnapshots.resolve(current) else current
    }
    fun shouldDisplay(input: AnalysisInput): Boolean =
        input.accountScope == dev.jev.wechatmood.hook.ReplyDatabaseHistory.accountScope(input) &&
            manualAnalysis.allows(input, isChatEnabled(input))
    fun canAnalyze(input: AnalysisInput): Boolean = input.backgroundReady && backgroundCurrent(input) && !input.accountScope.startsWith("pending:") &&
        shouldDisplay(input) && session.current?.canAnalyze == true
    fun selectMessage(input: AnalysisInput): Boolean = manualAnalysis.select(scoped(input))
    fun hideMessage(input: AnalysisInput): Boolean = manualAnalysis.hide(input)
    fun setChatEnabled(talker: String?, value: Boolean): Boolean = runCatching {
        val account = dev.jev.wechatmood.hook.MessageSniffer.analysisAccount(talker)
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
