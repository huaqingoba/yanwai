package dev.jev.wechatmood.core

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.SharedPreferences
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import dev.jev.wechatmood.reply.ReplyKnowledgeMode
import dev.jev.wechatmood.reply.PolishConfig
import dev.jev.wechatmood.report.ReportBridge
import dev.jev.wechatmood.report.ReportJobBridge
import dev.jev.wechatmood.report.ReportHistoryBridge
import java.util.UUID
import dev.jev.wechatmood.timeline.TimelineStore
import dev.jev.wechatmood.mcp.McpConfig
import java.io.File
import java.io.FileOutputStream

/** Settings bridge restricted to this app and WeChat, where the model requests run. */
class SettingsProvider : ContentProvider() {
    override fun onCreate(): Boolean { context?.let(MoodLog::init); return true }
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle =
        dispatch(requireNotNull(context), Binder.getCallingUid(), method, arg, extras)
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()
    companion object {
        fun dispatch(ctx: Context, caller: Int, method: String, arg: String?, extras: Bundle?): Bundle {
            val own = caller == Process.myUid()
            val wechat = ctx.packageManager.getPackagesForUid(caller)?.contains("com.tencent.mm") == true
            if (!own && !wechat) {
                MoodLog.w("PROVIDER_CALL_DENIED uid=$caller method=$method")
                throw SecurityException("Caller is not allowed: uid=$caller")
            }
            return when (method) {
                ReplyWeatherBridge.STATUS, ReplyWeatherBridge.REFRESH -> ReplyWeatherBridge.dispatch(ctx, method, arg, extras)
                "weather_refresh_put" -> saveAppearanceSetting(ctx, extras, WeatherRefresh.KEY,
                    WeatherRefresh::normalize)
                "glass_material_put" -> saveGlassMaterialSetting(ctx, requireNotNull(extras))
                "glass_preview_bg_put" -> saveGlassPreviewBackdrop(ctx, requireNotNull(extras))
                McpConfig.METHOD_PUT -> saveMcpConfig(ctx, requireNotNull(extras))
                AGENT_HISTORY_GET -> Bundle().apply {
                    putString(KEY_AGENT_HISTORY, ctx.getSharedPreferences(ModulePrefs.FILE_NAME, 0)
                        .getString(KEY_AGENT_HISTORY, "[]"))
                }
                AGENT_HISTORY_PUT -> saveAgentHistory(ctx, requireNotNull(extras))
                REPLY_WEATHER -> Bundle().apply {
                    val enabled = ModulePrefs.localWeatherEnabled(ctx)
                    putBoolean(ModulePrefs.KEY_WEATHER_ENABLED, enabled)
                    if (arg == null && enabled && ReplyEnvironment.permitted(ctx)) {
                        putAll(ReplyEnvironment.asBundle(ReplyEnvironment.snapshot(ctx)))
                    }
                }
                ReportJobBridge.REPORT_SUBMIT, ReportJobBridge.REPORT_PROGRESS, ReportJobBridge.REPORT_CANCEL,
                ReportJobBridge.RESUME, ReportJobBridge.OPEN,
                "relationship_report_start", "relationship_report_status", "relationship_report_cancel" ->
                    ReportJobBridge.dispatch(ctx, caller, requireNotNull(arg), method, requireNotNull(extras))
                ReportBridge.SAVE -> ReportBridge.receive(ctx, requireNotNull(arg), requireNotNull(extras))
                ReportBridge.HISTORY -> ReportBridge.history(ctx, requireNotNull(arg))
                ReportHistoryBridge.LIST, ReportHistoryBridge.PAGE, ReportHistoryBridge.ENTRY, ReportHistoryBridge.READ,
                ReportHistoryBridge.DELETE, ReportHistoryBridge.EXPORT, ReportHistoryBridge.OPEN,
                ReportHistoryBridge.SKIN_GET, ReportHistoryBridge.SKIN_PUT, ReportHistoryBridge.TEMPERATURES ->
                    ReportHistoryBridge.dispatch(ctx, requireNotNull(arg), method, requireNotNull(extras))
                "reply_limit_get", "reply_limit_put", "reply_focus_range_get", "reply_focus_range_put" -> {
                    val prefs = ctx.getSharedPreferences(ModulePrefs.FILE_NAME, 0)
                    val store = dev.jev.wechatmood.reply.ReplyLimitPreferences(caller,
                        { key -> runCatching { if (prefs.contains(key)) prefs.getInt(key, 100) else null }.getOrNull() },
                        { key, value -> check(prefs.edit().putInt(key, value).commit()) })
                    val account = requireNotNull(arg)
                    when (method) {
                        "reply_limit_get" -> Bundle().apply { putInt("limit", store.load(account)) }
                        "reply_limit_put" -> {
                            store.save(account, requireNotNull(extras).getInt("limit", 0))
                            Bundle().apply { putBoolean("saved", true) }
                        }
                        "reply_focus_range_get" -> store.loadFocusRange(account).let { range -> Bundle().apply {
                            putInt("before", range.beforeCount); putInt("after", range.afterCount)
                        } }
                        else -> {
                            val extras = requireNotNull(extras)
                            val range = dev.jev.wechatmood.reply.ReplyFocusRange(extras.getInt("before", -1), extras.getInt("after", -1))
                            require(range.valid())
                            val (beforeKey, afterKey) = store.focusKeys(account)
                            check(prefs.edit().putInt(beforeKey, range.beforeCount).putInt(afterKey, range.afterCount).commit())
                            Bundle().apply { putBoolean("saved", true) }
                        }
                    }
                }
                "reply_role_list", "reply_role_apply", "reply_role_put", "reply_identity_get", "reply_identity_put", "contact_background_get", "contact_background_put" -> {
                    val result = ReplyIdentityProvider.call(ctx, caller, method, arg, extras)
                    if (method == "reply_role_put") publish(ctx)
                    if (method.endsWith("_put") || method == "reply_role_apply") {
                        // A refresh notification failure must not turn a completed disk write into a save failure.
                        runCatching { ctx.contentResolver.notifyChange(ReplyIdentityProvider.CHANGES_URI, null) }
                    }
                    result
                }
                "memory_read" -> dev.jev.wechatmood.memory.MemoryStorage.dispatch(ctx, caller, method, arg, extras)
                "wrapped_facts" -> dev.jev.wechatmood.memory.MemoryStorage.dispatchWrappedFacts(ctx, caller, arg, extras)
                TimelineStore.FACTS -> dev.jev.wechatmood.memory.MemoryStorage.dispatchTimelineFacts(ctx, caller, arg, extras)
                TimelineStore.CHOICES_GET, TimelineStore.CHOICE_SET -> TimelineStore.dispatch(ctx, method, arg, extras)
                "memory_edit_get", "memory_style_save", "memory_facts_save", "memory_profile_review",
                "memory_profile_evidence", "memory_fact_keep", "memory_fact_add", "memory_fact_restore" ->
                    dev.jev.wechatmood.memory.MemoryStorage.dispatchEdit(ctx, caller, arg, method, requireNotNull(extras))
                // 面板「整理」：队列不足时先回传历史补读请求，再提交本次实际选中的消息。
                "memory_flush" -> dev.jev.wechatmood.memory.ContactLearning.dispatchFlush(ctx, caller, arg, extras)
                "memory_tidy_progress" -> dev.jev.wechatmood.memory.ContactLearning.dispatchProgress(ctx, caller, arg, extras)
                // 面板「清空」：落到模块进程后仍然由 MemoryStorage.clear 执行，只清这一条轨道。
                "memory_clear" -> dev.jev.wechatmood.memory.MemoryStorage.dispatchClear(ctx, caller, method, arg, extras)
                // 按轨道读写自动整理阈值。
                "memory_threshold_get", "memory_threshold_put" ->
                    dev.jev.wechatmood.memory.ContactLearning.dispatchThreshold(ctx, method, extras)
                // 面板「累计」按联系人和轨道读写。
                "capture_get", "capture_put" ->
                    dev.jev.wechatmood.memory.ContactLearning.dispatchCapture(ctx, caller, method, arg, extras)
                KnowledgeModeProvider.GET, KnowledgeModeProvider.PUT,
                KnowledgeModeProvider.GLOBAL_GET, KnowledgeModeProvider.GLOBAL_PUT ->
                    KnowledgeModeProvider.dispatch(ctx, method, requireNotNull(extras))
                // 口吻只读通道：宿主生成回复前拿这个联系人的口吻说明；开关关闭时返回空。
                "style_read" -> dev.jev.wechatmood.memory.MemoryStorage.styleRead(ctx, caller, arg,
                    extras?.getString("talker"))
                // 通用口吻：面板读写的专用键，存在模块 prefs；联系人没有专属口吻时宿主用它兜底。
                "style_general_get" -> dev.jev.wechatmood.memory.VoiceGeneralStyle.dispatchGet(ctx)
                "style_general_put" -> dev.jev.wechatmood.memory.VoiceGeneralStyle.dispatchPut(ctx, extras)
                "reply_context_usage_get" -> contextUsageSnapshot(ctx)
                "reply_context_usage_put" -> saveContextUsage(ctx, requireNotNull(extras))
                "analysis_setting_put" -> saveAnalysisSetting(ctx, requireNotNull(arg), requireNotNull(extras))
                "moments_setting_put" -> saveMomentsSetting(ctx, requireNotNull(arg), requireNotNull(extras))
                "chat_anti_recall_put" -> saveChatAntiRecallSetting(ctx, requireNotNull(arg), requireNotNull(extras))
                "memory_learning_put" -> saveMemoryLearning(ctx, requireNotNull(extras))
                "analysis_cache_clear" -> clearAnalysisCache(ctx)
                "diag_text_get" -> Bundle().apply { putString("text", Diagnostics.collect(ctx)) }
                "diag_export" -> Bundle().apply { putString("path", Diagnostics.exportForHost(ctx)) }
                "conversation_state", "conversation_collect" -> dev.jev.wechatmood.memory.ContactLearning.dispatch(ctx, caller, method, arg, extras)
                "cache_get", "cache_put" -> AnalysisCacheProvider.call(ctx, caller, method, arg, extras)
                // 用量投递：微信进程写完本地行后经这里落到本应用账本，回执 saved 才删本地行。
                "token_usage_record" -> dev.jev.wechatmood.usage.TokenUsageMonitor.receive(ctx, arg, requireNotNull(extras))
                HookHealth.SESSION_METHOD -> Bundle().apply {
                    putBoolean("saved", HookHealth.storeSession(ctx, requireNotNull(extras)))
                }
                HookHealth.RECORD_METHOD -> Bundle().apply {
                    putBoolean("saved", HookHealth.storeRecord(ctx, requireNotNull(extras)))
                }
                HookHealth.READ_METHOD -> Bundle().apply {
                    putString(HookHealth.PAYLOAD, HookHealth.storedPayload(ctx))
                }
                "config" -> snapshot(ctx)
                REPLY_EFFORT_PUT -> saveEffort(ctx, dev.jev.wechatmood.reply.ReplySettings.KEY_THINKING_EFFORT,
                    requireNotNull(arg), requireNotNull(extras?.getString(KEY_GENERATION)))
                INTENT_EFFORT_PUT -> saveEffort(ctx, IntentSettings.KEY_THINKING_EFFORT,
                    requireNotNull(arg), requireNotNull(extras?.getString(KEY_GENERATION)))
                MEMORY_EFFORT_PUT -> saveEffort(ctx, dev.jev.wechatmood.memory.MemorySettings.KEY_THINKING_EFFORT,
                    requireNotNull(arg), requireNotNull(extras?.getString(KEY_GENERATION)))
                "report" -> {
                    ctx.getSharedPreferences(RUNTIME_FILE, 0).edit()
                        .putString("status", arg.orEmpty().take(200))
                        .putLong("last_seen", System.currentTimeMillis()).apply {
                            extras?.getString("host_log")?.let {
                                putString("host_log", MoodLog.sanitize(it).takeLast(48 * 1024))
                                putLong("host_log_at", System.currentTimeMillis())
                            }
                        }.apply()
                    Bundle()
                }
                else -> throw IllegalArgumentException("Unknown method")
            }
        }

        val URI: Uri = Uri.parse("content://dev.jev.wechatmood.settings")
        const val RUNTIME_FILE = "wechat_runtime"
        const val KEY_REVISION = "settings_revision"
        const val KEY_GENERATION = "settings_generation"
        const val KEY_AGENT_HISTORY = "agent_history_json"
        const val AGENT_HISTORY_GET = "agent_history_get"
        const val AGENT_HISTORY_PUT = "agent_history_put"
        private const val AGENT_HISTORY_MAX_CHARS = 100_000
        internal const val REPLY_WEATHER = "reply_weather_get"
        internal const val REPLY_EFFORT_PUT = "reply_effort_put"
        internal const val INTENT_EFFORT_PUT = "intent_effort_put"
        internal const val MEMORY_EFFORT_PUT = "memory_effort_put"
        /** 对话记忆学习的总开关；默认关闭（只有 opt-in 后 since>0 才算开启）。 */
        const val CONVERSATION_LEARNING = "conversation_learning"
        private var lastGlassPreviewLogAt = -60_000L

        private fun readMcpServers(prefs: SharedPreferences) = runCatching {
            McpConfig.decode(prefs.getString(McpConfig.KEY_SERVERS, "[]")).map { server ->
                server.copy(bearerToken = ApiCredentials.getString(prefs, McpConfig.tokenKey(server.id), "").orEmpty())
            }
        }.getOrDefault(emptyList())

        private fun saveMcpConfig(context: Context, extras: Bundle): Bundle {
            val servers = McpConfig.decode(extras.getString(McpConfig.CONFIG_EXTRA))
            val prefs = context.getSharedPreferences(ModulePrefs.FILE_NAME, 0)
            val oldServers = runCatching { McpConfig.decode(prefs.getString(McpConfig.KEY_SERVERS, "[]")) }
                .getOrDefault(emptyList())
            check(save(context) {
                putString(McpConfig.KEY_SERVERS, McpConfig.encode(servers, includeTokens = false))
                oldServers.filterNot { old -> servers.any { it.id == old.id } }
                    .forEach { remove(McpConfig.tokenKey(it.id)) }
                servers.forEach { putString(McpConfig.tokenKey(it.id), it.bearerToken) }
            }) { "MCP 配置保存失败" }
            return snapshot(context)
        }

        private fun saveAgentHistory(context: Context, extras: Bundle): Bundle {
            val history = extras.getString(KEY_AGENT_HISTORY).orEmpty()
            if (history.length > AGENT_HISTORY_MAX_CHARS) return Bundle().apply { putBoolean("saved", false) }
            val saved = context.getSharedPreferences(ModulePrefs.FILE_NAME, 0).edit()
                .putString(KEY_AGENT_HISTORY, history).commit()
            return Bundle().apply { putBoolean("saved", saved) }
        }

        @Synchronized private fun logGlassPreviewFailure(stage: String, error: Throwable) {
            val now = SystemClock.elapsedRealtime()
            if (now - lastGlassPreviewLogAt < 60_000L) return
            lastGlassPreviewLogAt = now
            MoodLog.w("GLASS_PREVIEW_BG_${stage} reason=${error.javaClass.simpleName}")
        }

        /** This operation changes one shared field, never writes back a host's entire snapshot. */
        @Synchronized private fun saveEffort(context: Context, key: String, value: String, generation: String): Bundle {
            val effort = requireNotNull(dev.jev.wechatmood.reply.ThinkingEffort.entries.firstOrNull { it.name == value })
            val result = updateThinkingEffort(generation, effort, { snapshot(context) }, { it.getString(KEY_GENERATION) },
                { picked -> save(context) { putString(key, picked.name) } }, { before ->
                    // Commit failure can update SharedPreferences' memory map. Restore before replying.
                    val prefs = context.getSharedPreferences(ModulePrefs.FILE_NAME, 0)
                    val restored = prefs.edit().putLong(KEY_REVISION, before.getLong(KEY_REVISION))
                        .putString(dev.jev.wechatmood.reply.ReplySettings.KEY_THINKING_EFFORT,
                            before.getString(dev.jev.wechatmood.reply.ReplySettings.KEY_THINKING_EFFORT))
                        .putString(IntentSettings.KEY_THINKING_EFFORT, before.getString(IntentSettings.KEY_THINKING_EFFORT))
                        .putString(dev.jev.wechatmood.memory.MemorySettings.KEY_THINKING_EFFORT,
                            before.getString(dev.jev.wechatmood.memory.MemorySettings.KEY_THINKING_EFFORT))
                        .commit()
                    if (!restored) MoodLog.e("EFFORT_ROLLBACK_FAILED 思考强度保存失败后的回滚未落盘")
                })
            return Bundle().apply {
                putBoolean("saved", result.saved)
                putBundle("config", result.snapshot)
            }
        }

        @Synchronized fun snapshot(context: Context): Bundle {
            val prefs = context.getSharedPreferences(ModulePrefs.FILE_NAME, 0)
            ApiCredentials.migrate(prefs)
            val generation = prefs.getString(KEY_GENERATION, null) ?: UUID.randomUUID().toString().also {
                check(prefs.edit().putString(KEY_GENERATION, it).commit())
            }
            return Bundle().apply {
                putString(KEY_GENERATION, generation)
                putBoolean(CONVERSATION_LEARNING, dev.jev.wechatmood.memory.MemoryStorage.enabled(context))
                putLong(KEY_REVISION, prefs.getLong(KEY_REVISION, 0L))
                putString(McpConfig.KEY_SERVERS, McpConfig.encode(readMcpServers(prefs)))
                putLong(ReplyIdentityProvider.KEY_ROLE_REVISION, ReplyIdentityProvider.rolesRevision(context))
                putBoolean(ModulePrefs.KEY_EXPLORE, prefs.getBoolean(ModulePrefs.KEY_EXPLORE, false))
                putBoolean(ModulePrefs.KEY_MOMENTS_ANTI_DELETE,
                    prefs.getBoolean(ModulePrefs.KEY_MOMENTS_ANTI_DELETE, false))
                putBoolean(ModulePrefs.KEY_CHAT_ANTI_RECALL,
                    prefs.getBoolean(ModulePrefs.KEY_CHAT_ANTI_RECALL, false))
                putBoolean(ModulePrefs.KEY_CHAT_ANTI_RECALL_OUTGOING,
                    prefs.getBoolean(ModulePrefs.KEY_CHAT_ANTI_RECALL_OUTGOING, false))
                putBoolean(ModulePrefs.KEY_WECHAT_TAB_BAR_GLASS_ENABLED,
                    prefs.getBoolean(ModulePrefs.KEY_WECHAT_TAB_BAR_GLASS_ENABLED, false))
                putBoolean(ModulePrefs.KEY_LOCAL_FTS_ENABLED,
                    prefs.getBoolean(ModulePrefs.KEY_LOCAL_FTS_ENABLED, false))
                putString(ModulePrefs.KEY_CHAT_ANTI_RECALL_BADGE,
                    ChatAntiRecallSettings.badge(prefs.all[ModulePrefs.KEY_CHAT_ANTI_RECALL_BADGE]))
                putBoolean(AnalysisMedia.KEY, AnalysisMedia.enabled { prefs.all[it] })
                // Preserve key absence so the old all-media false migration remains observable.
                listOf(AnalysisSettings.IMAGE_KEY, AnalysisSettings.EMOJI_KEY, AnalysisSettings.CONTEXT_KEY).forEach { key ->
                    if (prefs.contains(key)) putBoolean(key, prefs.getBoolean(key, true))
                }
                listOf(AnalysisSettings.CONTEXT_BEFORE_KEY, AnalysisSettings.CONTEXT_AFTER_KEY).forEach { key ->
                    if (prefs.contains(key)) putInt(key, runCatching { prefs.getInt(key,
                        if (key == AnalysisSettings.CONTEXT_BEFORE_KEY) AnalysisSettings.DEFAULT_CONTEXT_BEFORE
                        else AnalysisSettings.DEFAULT_CONTEXT_AFTER) }.getOrDefault(
                            if (key == AnalysisSettings.CONTEXT_BEFORE_KEY) AnalysisSettings.DEFAULT_CONTEXT_BEFORE
                            else AnalysisSettings.DEFAULT_CONTEXT_AFTER).coerceIn(0, AnalysisSettings.MAX_CONTEXT_COUNT))
                }
                listOf(AnalysisSettings.LOCATION_KEY, AnalysisSettings.MOMENTS_LOCATION_KEY).forEach { key ->
                    if (prefs.contains(key)) putBoolean(key, prefs.getBoolean(key, true))
                }
                CardDisplaySettings.KEYS.forEach { putBoolean(it, prefs.getBoolean(it, true)) }
                putString(CardPalette.KEY, CardPalette.load { prefs.all[it] }.id)
                putInt(WeatherRefresh.KEY, WeatherRefresh.normalize(runCatching {
                    prefs.getInt(WeatherRefresh.KEY, WeatherRefresh.DEFAULT)
                }.getOrDefault(WeatherRefresh.DEFAULT)))
                GlassMaterialSettings.read { key -> prefs.all[key] }.put(this)
                val styleScopes = contextSwitches(prefs, ReplyContextSwitches.STYLE_KEY,
                    ReplyContextSwitches.LEGACY_STYLE_KEY, ReplyContextSwitches.DEFAULT_STYLE)
                val profileScopes = contextSwitches(prefs, ReplyContextSwitches.PROFILE_KEY,
                    ReplyContextSwitches.LEGACY_PROFILE_KEY, ReplyContextSwitches.DEFAULT_PROFILE)
                putString(ReplyContextSwitches.STYLE_KEY, styleScopes.wire)
                putString(ReplyContextSwitches.PROFILE_KEY, profileScopes.wire)
                styleScopes.legacyWireOrNull()?.let { putString(ReplyContextSwitches.LEGACY_STYLE_KEY, it) }
                profileScopes.legacyWireOrNull()?.let { putString(ReplyContextSwitches.LEGACY_PROFILE_KEY, it) }
                val replyEffort = dev.jev.wechatmood.reply.ReplySettings.readEffort { prefs.getString(it, null) }
                listOf(dev.jev.wechatmood.reply.ReplySettings.KEY_ENDPOINT,
                    dev.jev.wechatmood.reply.ReplySettings.KEY_API_KEY,
                    dev.jev.wechatmood.reply.ReplySettings.KEY_MODEL).forEach {
                    putString(it, ApiCredentials.getString(prefs, it, ""))
                }
                putString(dev.jev.wechatmood.reply.ReplySettings.KEY_THINKING_EFFORT, replyEffort.name)
                val polish = PolishConfig.load(
                    read = { key -> if (key == PolishConfig.KEY_JEV_KEY) ApiCredentials.getString(prefs, key, "")
                        else prefs.getString(key, null) },
                    readBoolean = { key, default -> runCatching { prefs.getBoolean(key, default) }.getOrDefault(default) },
                    readInt = { key, default -> runCatching { prefs.getInt(key, default) }.getOrDefault(default) })
                putBoolean(PolishConfig.KEY_ENABLED, polish.enabled)
                putBoolean(PolishConfig.KEY_DIRECT_SEND, polish.directSend)
                putInt(PolishConfig.KEY_VARIANT_COUNT, polish.variantCount)
                putString(PolishConfig.KEY_PROMPT, polish.prompt)
                putString(PolishConfig.KEY_PRESET, polish.preset)
                putBoolean(PolishConfig.KEY_JEV_ENABLED, polish.jevEnabled)
                putString(PolishConfig.KEY_JEV_ENDPOINT, polish.jevEndpoint)
                putString(PolishConfig.KEY_JEV_KEY, polish.jevKey)
                putString(PolishConfig.KEY_JEV_MODEL, polish.jevModel)
                putString(IntentSettings.KEY_ENDPOINT, prefs.getString(IntentSettings.KEY_ENDPOINT, ""))
                putString(IntentSettings.KEY_API_KEY, ApiCredentials.getString(prefs, IntentSettings.KEY_API_KEY, ""))
                putString(IntentSettings.KEY_MODEL, prefs.getString(IntentSettings.KEY_MODEL, ""))
                putString(IntentSettings.KEY_THINKING_EFFORT, IntentSettings.load { key ->
                    if (key == IntentSettings.KEY_API_KEY) ApiCredentials.getString(prefs, key, "")
                    else prefs.getString(key, null)
                }.llm.effort.name)
                putString(IntentProfiles.KEY_PROVIDER, prefs.getString(IntentProfiles.KEY_PROVIDER, null))
                putBoolean(IntentProfiles.KEY_PRESET_SELECTED, prefs.getBoolean(IntentProfiles.KEY_PRESET_SELECTED, false))
                val memoryReuseReply = prefs.getBoolean(dev.jev.wechatmood.memory.MemorySettings.KEY_REUSE_REPLY,
                    dev.jev.wechatmood.memory.MemorySettings.DEFAULT_REUSE_REPLY)
                putBoolean(dev.jev.wechatmood.memory.MemorySettings.KEY_REUSE_REPLY, memoryReuseReply)
                putString(dev.jev.wechatmood.memory.MemorySettings.KEY_ENDPOINT,
                    prefs.getString(dev.jev.wechatmood.memory.MemorySettings.KEY_ENDPOINT, ""))
                putString(dev.jev.wechatmood.memory.MemorySettings.KEY_API_KEY,
                    ApiCredentials.getString(prefs, dev.jev.wechatmood.memory.MemorySettings.KEY_API_KEY, ""))
                putString(dev.jev.wechatmood.memory.MemorySettings.KEY_MODEL,
                    prefs.getString(dev.jev.wechatmood.memory.MemorySettings.KEY_MODEL, ""))
                putString(dev.jev.wechatmood.memory.MemorySettings.KEY_THINKING_EFFORT,
                    dev.jev.wechatmood.memory.MemorySettings.effort(memoryReuseReply) { key ->
                        if (key == dev.jev.wechatmood.memory.MemorySettings.KEY_API_KEY ||
                            key == dev.jev.wechatmood.reply.ReplySettings.KEY_API_KEY) ApiCredentials.getString(prefs, key, "")
                        else prefs.getString(key, null)
                    }.name)
                putString(EmotionSettings.KEY_REUSE_CONTEXT, prefs.getString(EmotionSettings.KEY_REUSE_CONTEXT, "false"))
                putBoolean(dev.jev.wechatmood.reply.ReplySettings.KEY_CONSENT,
                    prefs.getBoolean(dev.jev.wechatmood.reply.ReplySettings.KEY_CONSENT, false))
                // Older running hosts only understand the all-or-nothing selection flag.
                putBoolean(ReplyKnowledgeMode.LEGACY_SELECT, ReplyKnowledgeMode.global(prefs.all).trimGoutou)
                // 面板用一个 Int 写「生成条数」；越界或类型不符一律回落到默认值。
                putInt(dev.jev.wechatmood.reply.ReplySettings.KEY_VARIANT_COUNT,
                    dev.jev.wechatmood.reply.ReplySettings.variantsOf(runCatching {
                        prefs.getInt(dev.jev.wechatmood.reply.ReplySettings.KEY_VARIANT_COUNT,
                            dev.jev.wechatmood.reply.ReplySettings.DEFAULT_VARIANTS)
                    }.getOrNull()))
            }
        }

        @Synchronized fun save(context: Context, edit: SharedPreferences.Editor.() -> Unit): Boolean {
            val prefs = context.getSharedPreferences(ModulePrefs.FILE_NAME, 0)
            val saved = runCatching {
                ApiCredentials.commit(prefs) {
                    // Pin any legacy effort that was only inherited before this edit. Changing one
                    // effort must never silently move the other two scopes.
                    pinMissingEfforts(prefs, this)
                    edit()
                    putLong(KEY_REVISION, prefs.getLong(KEY_REVISION, 0L) + 1L)
                }
            }.onFailure { MoodLog.w("SETTINGS_ENCRYPTED_SAVE_FAILED ${it.javaClass.simpleName}") }.getOrDefault(false)
            MoodLog.i("SETTINGS_DISK_SAVE saved=$saved revision=${prefs.getLong(KEY_REVISION, 0L)}")
            if (saved) {
                syncLegacyContextUsage(prefs)
                publish(context)
            }
            return saved
        }

        private fun contextUsageSnapshot(context: Context): Bundle {
            val prefs = context.getSharedPreferences(ModulePrefs.FILE_NAME, 0)
            val style = contextSwitches(prefs, ReplyContextSwitches.STYLE_KEY,
                ReplyContextSwitches.LEGACY_STYLE_KEY, ReplyContextSwitches.DEFAULT_STYLE)
            val profile = contextSwitches(prefs, ReplyContextSwitches.PROFILE_KEY,
                ReplyContextSwitches.LEGACY_PROFILE_KEY, ReplyContextSwitches.DEFAULT_PROFILE)
            return Bundle().apply {
                // Keep the GET response readable by an already-running older drawer where possible.
                putString("style", style.legacyWireOrNull() ?: style.wire)
                putString("profile", profile.legacyWireOrNull() ?: profile.wire)
            }
        }

        private fun contextSwitches(prefs: SharedPreferences, key: String, legacyKey: String,
            default: ReplyContextSwitches): ReplyContextSwitches = if (prefs.contains(key)) {
            ReplyContextSwitches.parse(prefs.getString(key, null), default)
        } else {
            ReplyContextSwitches.fromLegacy(prefs.getString(legacyKey, null), default)
        }

        /** Older live hosts still read the legacy keys from the complete settings snapshot. */
        private fun syncLegacyContextUsage(prefs: SharedPreferences) {
            runCatching {
                val editor = prefs.edit()
                listOf(
                    Triple(ReplyContextSwitches.STYLE_KEY, ReplyContextSwitches.LEGACY_STYLE_KEY,
                        ReplyContextSwitches.DEFAULT_STYLE),
                    Triple(ReplyContextSwitches.PROFILE_KEY, ReplyContextSwitches.LEGACY_PROFILE_KEY,
                        ReplyContextSwitches.DEFAULT_PROFILE),
                ).forEach { (key, legacyKey, default) ->
                    if (prefs.contains(key)) {
                        val value = ReplyContextSwitches.parse(prefs.getString(key, null), default)
                        value.legacyWireOrNull()?.let { editor.putString(legacyKey, it) }
                            ?: editor.remove(legacyKey)
                    }
                }
                check(editor.commit())
            }.onFailure { MoodLog.w("CONTEXT_USAGE_LEGACY_SYNC_FAILED ${it.javaClass.simpleName}") }
        }

        private fun saveAnalysisSetting(context: Context, key: String, extras: Bundle): Bundle {
            require(AnalysisSettings.keyAllowed(key)) { "Unknown analysis setting" }
            val value = when (key) {
                AnalysisSettings.IMAGE_KEY, AnalysisSettings.EMOJI_KEY, AnalysisSettings.CONTEXT_KEY,
                AnalysisSettings.LOCATION_KEY, AnalysisSettings.MOMENTS_LOCATION_KEY -> {
                    require(extras.containsKey("value"))
                    extras.getBoolean("value")
                }
                AnalysisSettings.CONTEXT_BEFORE_KEY, AnalysisSettings.CONTEXT_AFTER_KEY -> {
                    require(extras.containsKey("value"))
                    extras.getInt("value").coerceIn(0, AnalysisSettings.MAX_CONTEXT_COUNT)
                }
                else -> error("Unknown analysis setting")
            }
            val prefs = context.getSharedPreferences(ModulePrefs.FILE_NAME, 0)
            val saved = save(context) {
                if (key == AnalysisSettings.IMAGE_KEY || key == AnalysisSettings.EMOJI_KEY) {
                    val current = AnalysisSettings.read { prefs.all[it] }
                    // On the first split-media write, persist the legacy-derived sibling so
                    // changing one switch cannot silently turn the other one back on.
                    if (!prefs.contains(AnalysisSettings.IMAGE_KEY)) putBoolean(AnalysisSettings.IMAGE_KEY, current.imageEnabled)
                    if (!prefs.contains(AnalysisSettings.EMOJI_KEY)) putBoolean(AnalysisSettings.EMOJI_KEY, current.emojiEnabled)
                }
                when (value) {
                    is Boolean -> putBoolean(key, value)
                    is Int -> putInt(key, value)
                    else -> error("Unsupported analysis setting")
                }
            }
            return Bundle().apply {
                putBoolean("saved", saved)
                if (saved) putBundle("config", snapshot(context))
            }
        }

        private fun saveMomentsSetting(context: Context, key: String, extras: Bundle): Bundle {
            require(key == ModulePrefs.KEY_MOMENTS_ANTI_DELETE) { "Unknown Moments setting" }
            require(extras.containsKey("value"))
            val saved = save(context) { putBoolean(key, extras.getBoolean("value")) }
            return Bundle().apply {
                putBoolean("saved", saved)
                if (saved) putBundle("config", snapshot(context))
            }
        }

        private fun saveChatAntiRecallSetting(context: Context, key: String, extras: Bundle): Bundle {
            require(key in setOf(ModulePrefs.KEY_CHAT_ANTI_RECALL, ModulePrefs.KEY_CHAT_ANTI_RECALL_OUTGOING,
                ModulePrefs.KEY_CHAT_ANTI_RECALL_BADGE)) { "Unknown chat anti-recall setting" }
            require(extras.containsKey("value"))
            val saved = save(context) {
                if (key == ModulePrefs.KEY_CHAT_ANTI_RECALL_BADGE)
                    putString(key, ChatAntiRecallSettings.badge(extras.getString("value")))
                else putBoolean(key, extras.getBoolean("value"))
            }
            return Bundle().apply {
                putBoolean("saved", saved)
                if (saved) putBundle("config", snapshot(context))
            }
        }

        private fun saveAppearanceSetting(context: Context, extras: Bundle?, key: String,
            normalize: (Int) -> Int): Bundle {
            require(key == WeatherRefresh.KEY)
            val value = normalize(requireNotNull(extras).getInt("value", -1))
            val saved = save(context) { putInt(key, value) }
            return Bundle().apply {
                putBoolean("saved", saved)
                putBundle("config", snapshot(context))
            }
        }

        private fun saveGlassMaterialSetting(context: Context, extras: Bundle): Bundle {
            val prefs = context.getSharedPreferences(ModulePrefs.FILE_NAME, 0)
            val key = requireNotNull(extras.getString("key"))
            require(key in GlassMaterialSettings.KEYS) { "Unknown glass material key" }
            val value = extras.get("value")
            val after = GlassMaterialSettings.read { name -> if (name == key) value else prefs.all[name] }
            val saved = save(context) { after.write(this) }
            return Bundle().apply {
                putBoolean("saved", saved)
                putBundle("config", snapshot(context))
            }
        }

        private fun saveGlassPreviewBackdrop(context: Context, extras: Bundle): Bundle {
            var temp: File? = null
            return try {
                val payload = GlassPreviewBackdropPayload(
                    jpeg = requireNotNull(extras.getByteArray(GlassPreviewBackdrop.KEY_JPEG)),
                    at = extras.getLong(GlassPreviewBackdrop.KEY_AT, 0L),
                    width = extras.getInt(GlassPreviewBackdrop.KEY_WIDTH, 0),
                    height = extras.getInt(GlassPreviewBackdrop.KEY_HEIGHT, 0),
                )
                require(payload.isValid()) { "Invalid chat preview image" }
                val target = File(context.filesDir, GlassPreviewBackdrop.FILE_NAME)
                val writing = File(context.filesDir, GlassPreviewBackdrop.TEMP_FILE_NAME)
                temp = writing
                FileOutputStream(writing).use { stream ->
                    stream.write(payload.jpeg)
                    stream.fd.sync()
                }
                check(writing.renameTo(target)) { "Could not replace chat preview image" }
                val metadataSaved = context.getSharedPreferences(GlassPreviewBackdrop.METADATA_PREFS, 0).edit()
                    .putLong(GlassPreviewBackdrop.KEY_AT, payload.at)
                    .putInt(GlassPreviewBackdrop.KEY_WIDTH, payload.width)
                    .putInt(GlassPreviewBackdrop.KEY_HEIGHT, payload.height)
                    .commit()
                if (!metadataSaved) logGlassPreviewFailure("META_WRITE_FAILED", IllegalStateException())
                Bundle().apply {
                    putBoolean("saved", true)
                    putLong(GlassPreviewBackdrop.KEY_AT, payload.at)
                    putInt(GlassPreviewBackdrop.KEY_WIDTH, payload.width)
                    putInt(GlassPreviewBackdrop.KEY_HEIGHT, payload.height)
                }
            } catch (error: Throwable) {
                runCatching { temp?.delete() }
                logGlassPreviewFailure("SAVE_FAILED", error)
                Bundle().apply { putBoolean("saved", false) }
            }
        }

        private fun saveMemoryLearning(context: Context, extras: Bundle): Bundle {
            require(extras.containsKey("value"))
            dev.jev.wechatmood.memory.MemoryStorage.enable(context, extras.getBoolean("value"))
            publish(context)
            return Bundle().apply {
                putBoolean("saved", true)
                putBundle("config", snapshot(context))
            }
        }

        private fun clearAnalysisCache(context: Context): Bundle {
            AnalysisCacheProvider.clear(context)
            AnalysisResultCache.clearMemory()
            MoodStore.clear()
            return Bundle().apply { putBoolean("cleared", true) }
        }

        @Synchronized private fun saveContextUsage(context: Context, extras: Bundle): Bundle {
            val field = extras.getString("field").orEmpty()
            val key = when (field) {
                "style" -> ReplyContextSwitches.STYLE_KEY
                "profile" -> ReplyContextSwitches.PROFILE_KEY
                else -> throw IllegalArgumentException("Unknown reply context usage field")
            }
            val default = if (field == "style") ReplyContextSwitches.DEFAULT_STYLE else ReplyContextSwitches.DEFAULT_PROFILE
            val value = ReplyContextSwitches.parse(extras.getString("value"), default)
            val before = snapshot(context)
            val expectedGeneration = extras.getString(KEY_GENERATION)
            if (expectedGeneration.isNullOrBlank() || expectedGeneration != before.getString(KEY_GENERATION)) {
                return Bundle().apply {
                    putBoolean("saved", false)
                    putString("value", value.wire)
                    putBundle("config", before)
                }
            }
            val saved = save(context) { putString(key, value.wire) }
            return Bundle().apply {
                putBoolean("saved", saved)
                putString("value", value.wire)
                putBundle("config", snapshot(context))
            }
        }

        private fun pinMissingEfforts(prefs: SharedPreferences, editor: SharedPreferences.Editor) {
            val replyKey = dev.jev.wechatmood.reply.ReplySettings.KEY_THINKING_EFFORT
            val intentKey = IntentSettings.KEY_THINKING_EFFORT
            val memoryKey = dev.jev.wechatmood.memory.MemorySettings.KEY_THINKING_EFFORT
            if (prefs.contains(replyKey) && prefs.contains(intentKey) && prefs.contains(memoryKey)) return
            val read: (String) -> String? = { key ->
                prefs.getString(key, null) ?: if (prefs.contains(EncryptedCredentials.encryptedName(key))) "encrypted" else null
            }
            if (!prefs.contains(replyKey)) editor.putString(replyKey, dev.jev.wechatmood.reply.ReplySettings.readEffort(read).name)
            if (!prefs.contains(intentKey)) editor.putString(intentKey, IntentSettings.load(read).llm.effort.name)
            if (!prefs.contains(memoryKey)) {
                val reuse = prefs.getBoolean(dev.jev.wechatmood.memory.MemorySettings.KEY_REUSE_REPLY,
                    dev.jev.wechatmood.memory.MemorySettings.DEFAULT_REUSE_REPLY)
                editor.putString(memoryKey, dev.jev.wechatmood.memory.MemorySettings.effort(reuse, read).name)
            }
        }

        fun publish(context: Context) {
            val config = runCatching { snapshot(context) }.getOrElse {
                MoodLog.e("SYNC_PUBLISH_FAILED 设置已落盘但同步失败", it)
                return
            }
            // Apply local saves through the same session callback, without waiting for Provider I/O.
            runCatching { ModulePrefs.applyLocalSettings(config) }
                .onFailure { MoodLog.e("LOCAL_SETTINGS_APPLY_FAILED", it) }
            // A transport failure must not misreport a successful disk write as a failed save.
            runCatching { SettingsSync.publish(context, config) }
                .onFailure { MoodLog.e("SYNC_PUBLISH_FAILED 设置已落盘但同步失败", it) }
        }
    }
}

internal data class ThinkingEffortUpdate<T>(val saved: Boolean, val snapshot: T)

/** Provider lock covers this entire operation; no unrelated stale fields are accepted from a host. */
internal fun <T> updateThinkingEffort(expectedGeneration: String, effort: dev.jev.wechatmood.reply.ThinkingEffort,
    snapshot: () -> T, generation: (T) -> String?, commit: (dev.jev.wechatmood.reply.ThinkingEffort) -> Boolean,
    rollback: (T) -> Unit): ThinkingEffortUpdate<T> {
    val before = snapshot()
    if (generation(before) != expectedGeneration) return ThinkingEffortUpdate(false, before)
    if (!commit(effort)) {
        rollback(before)
        return ThinkingEffortUpdate(false, before)
    }
    return ThinkingEffortUpdate(true, snapshot())
}
