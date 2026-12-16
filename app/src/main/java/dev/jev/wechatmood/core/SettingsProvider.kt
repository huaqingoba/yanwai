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
import dev.jev.wechatmood.reply.ReplyKnowledgeMode
import dev.jev.wechatmood.report.ReportBridge
import dev.jev.wechatmood.report.ReportJobBridge
import dev.jev.wechatmood.report.ReportHistoryBridge
import java.util.UUID
import dev.jev.wechatmood.timeline.TimelineStore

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
                ReplyWeatherBridge.STATUS, ReplyWeatherBridge.REFRESH -> ReplyWeatherBridge.dispatch(ctx, method, arg)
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
                "reply_limit_get", "reply_limit_put" -> {
                    val prefs = ctx.getSharedPreferences(ModulePrefs.FILE_NAME, 0)
                    val store = dev.jev.wechatmood.reply.ReplyLimitPreferences(caller,
                        { key -> runCatching { if (prefs.contains(key)) prefs.getInt(key, 100) else null }.getOrNull() },
                        { key, value -> check(prefs.edit().putInt(key, value).commit()) })
                    val account = requireNotNull(arg)
                    if (method == "reply_limit_get") Bundle().apply { putInt("limit", store.load(account)) }
                    else {
                        store.save(account, requireNotNull(extras).getInt("limit", 0))
                        Bundle().apply { putBoolean("saved", true) }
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
                "conversation_state", "conversation_collect" -> dev.jev.wechatmood.memory.ContactLearning.dispatch(ctx, caller, method, arg, extras)
                "cache_get", "cache_put" -> AnalysisCacheProvider.call(ctx, caller, method, arg, extras)
                // 用量投递：微信进程写完本地行后经这里落到本应用账本，回执 saved 才删本地行。
                "token_usage_record" -> dev.jev.wechatmood.usage.TokenUsageMonitor.receive(ctx, arg, requireNotNull(extras))
                "config" -> snapshot(ctx)
                REPLY_EFFORT_PUT -> saveThinkingEffort(ctx, requireNotNull(arg),
                    requireNotNull(extras?.getString(KEY_GENERATION)))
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
        internal const val REPLY_WEATHER = "reply_weather_get"
        internal const val REPLY_EFFORT_PUT = "reply_effort_put"
        /** 对话记忆学习的总开关；默认关闭（只有 opt-in 后 since>0 才算开启）。 */
        const val CONVERSATION_LEARNING = "conversation_learning"

        /** This operation changes one shared field, never writes back a host's entire snapshot. */
        @Synchronized private fun saveThinkingEffort(context: Context, value: String, generation: String): Bundle {
            val effort = requireNotNull(dev.jev.wechatmood.reply.ThinkingEffort.entries.firstOrNull { it.name == value })
            val result = updateThinkingEffort(generation, effort, { snapshot(context) }, { it.getString(KEY_GENERATION) },
                { picked -> save(context) {
                    dev.jev.wechatmood.reply.ReplySettings.saveEffort(picked) { key, setting -> putString(key, setting) }
                } }, { before ->
                    // Commit failure can update SharedPreferences' memory map. Restore before replying.
                    val prefs = context.getSharedPreferences(ModulePrefs.FILE_NAME, 0)
                    val restored = prefs.edit().putLong(KEY_REVISION, before.getLong(KEY_REVISION))
                        .putString(dev.jev.wechatmood.reply.ReplySettings.KEY_THINKING_EFFORT,
                            before.getString(dev.jev.wechatmood.reply.ReplySettings.KEY_THINKING_EFFORT)).commit()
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
                putLong(ReplyIdentityProvider.KEY_ROLE_REVISION, ReplyIdentityProvider.rolesRevision(context))
                putBoolean(ModulePrefs.KEY_EXPLORE, prefs.getBoolean(ModulePrefs.KEY_EXPLORE, false))
                putBoolean(AnalysisMedia.KEY, AnalysisMedia.enabled { prefs.all[it] })
                CardDisplaySettings.KEYS.forEach { putBoolean(it, prefs.getBoolean(it, true)) }
                putInt(CardOpacity.KEY, CardOpacity.load { prefs.all[it] })
                putString(CardPalette.KEY, CardPalette.load { prefs.all[it] }.id)
                putString(ModulePrefs.KEY_API_BASE, prefs.getString(ModulePrefs.KEY_API_BASE, ApiSettings.DEFAULT_ENDPOINT))
                putString(ModulePrefs.KEY_API_KEY, ApiCredentials.getString(prefs, ModulePrefs.KEY_API_KEY, ""))
                putString(ModulePrefs.KEY_API_PROVIDER, prefs.getString(ModulePrefs.KEY_API_PROVIDER, null))
                putString(ModulePrefs.KEY_API_MODEL, prefs.getString(ModulePrefs.KEY_API_MODEL, ""))
                listOf(IntentSettings.KEY_ROUTE, IntentSettings.KEY_ENDPOINT, IntentSettings.KEY_API_KEY,
                    IntentSettings.KEY_MODEL, EmotionSettings.KEY_SOURCE, EmotionSettings.KEY_REUSE_REPLY,
                    EmotionSettings.KEY_REUSE_CONTEXT).forEach { putString(it, ApiCredentials.getString(prefs, it, "")) }
                listOf(dev.jev.wechatmood.reply.ReplySettings.KEY_ENDPOINT,
                    dev.jev.wechatmood.reply.ReplySettings.KEY_API_KEY,
                    dev.jev.wechatmood.reply.ReplySettings.KEY_MODEL,
                    dev.jev.wechatmood.reply.ReplySettings.KEY_THINKING_EFFORT).forEach { putString(it, ApiCredentials.getString(prefs, it, "")) }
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
                    edit()
                    putLong(KEY_REVISION, prefs.getLong(KEY_REVISION, 0L) + 1L)
                }
            }.onFailure { MoodLog.w("SETTINGS_ENCRYPTED_SAVE_FAILED ${it.javaClass.simpleName}") }.getOrDefault(false)
            MoodLog.i("SETTINGS_DISK_SAVE saved=$saved revision=${prefs.getLong(KEY_REVISION, 0L)}")
            if (saved) publish(context)
            return saved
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
