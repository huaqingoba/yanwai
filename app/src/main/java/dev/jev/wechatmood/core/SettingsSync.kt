package dev.jev.wechatmood.core

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import androidx.core.content.ContextCompat

/** Push complete settings to the running host without keeping the settings app alive. */
object SettingsSync {
    private const val ACTION = "dev.jev.wechatmood.SETTINGS_CHANGED"
    internal const val PERMISSION = "dev.jev.wechatmood.permission.SYNC_SETTINGS"
    private const val EXTRA = "config"
    private var registered = false

    internal data class ContextUsages(val style: ReplyContextSwitches, val profile: ReplyContextSwitches)

    internal fun contextUsages(style: String?, profile: String?, legacyStyle: String? = null,
        legacyProfile: String? = null) = ContextUsages(
        style?.let { ReplyContextSwitches.parse(it, ReplyContextSwitches.DEFAULT_STYLE) }
            ?: ReplyContextSwitches.fromLegacy(legacyStyle, ReplyContextSwitches.DEFAULT_STYLE),
        profile?.let { ReplyContextSwitches.parse(it, ReplyContextSwitches.DEFAULT_PROFILE) }
            ?: ReplyContextSwitches.fromLegacy(legacyProfile, ReplyContextSwitches.DEFAULT_PROFILE))

    internal fun analysisSettings(read: (String) -> Any?) = AnalysisSettings.read(read)

    @Synchronized fun register(context: Context, receive: (Bundle) -> Unit) {
        if (registered || context.packageName != "com.tencent.mm") return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == ACTION) intent.getBundleExtra(EXTRA)?.let(receive)
            }
        }
        // The permission here restricts the SENDER to the signed module app, not WeChat.
        ContextCompat.registerReceiver(context, receiver, IntentFilter(ACTION), PERMISSION, null,
            ContextCompat.RECEIVER_EXPORTED)
        dev.jev.wechatmood.memory.SettingsTidyHistory.registerHost(context)
        registered = true
    }

    fun publish(context: Context, config: Bundle) {
        context.sendBroadcast(Intent(ACTION).setPackage("com.tencent.mm")
            .addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY).putExtra(EXTRA, config))
    }

    /** Copy the wire payload once; never persist the host's local variant-count overlay. */
    fun candidate(bundle: Bundle, overlay: (RuntimeSettings) -> RuntimeSettings = { it }): SettingsCandidate<Bundle>? {
        val raw = Bundle(bundle)
        return decode(raw)?.let { SettingsCandidate(overlay(it), raw) }
    }

    /** Snapshot fields are scalar wire values; key order must not cause another encryption. */
    @Suppress("DEPRECATION")
    internal fun sameSnapshot(first: Bundle, second: Bundle): Boolean = first.keySet() == second.keySet() &&
        first.keySet().all { first.get(it) == second.get(it) }

    fun decode(bundle: Bundle): RuntimeSettings? = runCatching {
        require(bundle.containsKey(ModulePrefs.KEY_EXPLORE))
        val generation = bundle.getString(SettingsProvider.KEY_GENERATION).orEmpty()
        require(generation.isNotBlank())
        val variants = runCatching {
            bundle.getInt(dev.jev.wechatmood.reply.ReplySettings.KEY_VARIANT_COUNT,
                dev.jev.wechatmood.reply.ReplySettings.DEFAULT_VARIANTS)
        }.getOrDefault(dev.jev.wechatmood.reply.ReplySettings.DEFAULT_VARIANTS)
        val emotion = EmotionSettings.load { bundle.getString(it) }
        val replyEffort = dev.jev.wechatmood.reply.ReplySettings.readEffort { bundle.getString(it) }
        val intentEffort = bundle.getString(IntentSettings.KEY_THINKING_EFFORT)
            ?.let(dev.jev.wechatmood.reply.ThinkingEffort::resolve) ?: replyEffort
        val memoryReuseReply = bundle.getBoolean(dev.jev.wechatmood.memory.MemorySettings.KEY_REUSE_REPLY,
            dev.jev.wechatmood.memory.MemorySettings.DEFAULT_REUSE_REPLY)
        val memoryEffort = dev.jev.wechatmood.memory.MemorySettings.effort(memoryReuseReply) { bundle.getString(it) }
        val usages = contextUsages(bundle.getString(ReplyContextSwitches.STYLE_KEY),
            bundle.getString(ReplyContextSwitches.PROFILE_KEY),
            bundle.getString(ReplyContextSwitches.LEGACY_STYLE_KEY),
            bundle.getString(ReplyContextSwitches.LEGACY_PROFILE_KEY))
        val analysis = analysisSettings { bundle.get(it) }
        RuntimeSettings(revision = bundle.getLong(SettingsProvider.KEY_REVISION, 0L),
            exploreMode = bundle.getBoolean(ModulePrefs.KEY_EXPLORE), generation = generation,
            reply = runCatching { dev.jev.wechatmood.reply.ReplySettings.fromStoredInput(
                bundle.getString(dev.jev.wechatmood.reply.ReplySettings.KEY_ENDPOINT).orEmpty(),
                bundle.getString(dev.jev.wechatmood.reply.ReplySettings.KEY_API_KEY).orEmpty(),
                bundle.getString(dev.jev.wechatmood.reply.ReplySettings.KEY_MODEL).orEmpty(),
                dev.jev.wechatmood.reply.ReplySettings.readEffort { bundle.getString(it) }, variants) }
                .getOrElse { dev.jev.wechatmood.reply.ReplySettings.empty(
                    dev.jev.wechatmood.reply.ReplySettings.readEffort { bundle.getString(it) }, variants) },
            replyConsent = bundle.getBoolean(dev.jev.wechatmood.reply.ReplySettings.KEY_CONSENT, false),
            polish = dev.jev.wechatmood.reply.PolishConfig.load(
                read = { bundle.getString(it) },
                readBoolean = { key, default -> bundle.getBoolean(key, default) },
                readInt = { key, default -> bundle.getInt(key, default) }),
            intent = IntentSettings.load { key -> if (key == IntentSettings.KEY_THINKING_EFFORT) intentEffort.name else bundle.getString(key) },
            cardDisplay = CardDisplaySettings.load { bundle.getBoolean(it, true) }, emotion = emotion,
            rolesRevision = bundle.getLong(ReplyIdentityProvider.KEY_ROLE_REVISION, 0),
            cardPalette = CardPalette.load { bundle.getString(it) },
            conversationLearning = bundle.getBoolean(SettingsProvider.CONVERSATION_LEARNING),
            // Older Moments code uses this field before an AnalysisInput exists to decide whether
            // it may capture photos, so retain the image gate there. ModulePrefs exposes image||emoji.
            analysisMediaEnabled = analysis.imageEnabled, analysisImageEnabled = analysis.imageEnabled,
            analysisEmojiEnabled = analysis.emojiEnabled, analysisContextEnabled = analysis.contextEnabled,
            analysisContextBefore = analysis.contextBefore, analysisContextAfter = analysis.contextAfter,
            analysisLocationEnabled = analysis.locationEnabled,
            momentsLocationEnabled = analysis.momentsLocationEnabled,
            momentsAntiDelete = bundle.getBoolean(ModulePrefs.KEY_MOMENTS_ANTI_DELETE, false),
            chatAntiRecall = bundle.getBoolean(ModulePrefs.KEY_CHAT_ANTI_RECALL, false),
            chatAntiRecallOutgoing = bundle.getBoolean(ModulePrefs.KEY_CHAT_ANTI_RECALL_OUTGOING, false),
            wechatTabBarGlassEnabled = bundle.getBoolean(ModulePrefs.KEY_WECHAT_TAB_BAR_GLASS_ENABLED, false),
            localFtsEnabled = bundle.getBoolean(ModulePrefs.KEY_LOCAL_FTS_ENABLED, false),
            chatAntiRecallBadge = ChatAntiRecallSettings.badge(bundle.get(ModulePrefs.KEY_CHAT_ANTI_RECALL_BADGE)),
            memoryEffort = memoryEffort, styleUsage = usages.style, profileUsage = usages.profile,
            weatherRefreshMinutes = WeatherRefresh.normalize(bundle.getInt(WeatherRefresh.KEY, WeatherRefresh.DEFAULT)),
            glassMaterial = GlassMaterialSettings.read { bundle.get(it) },
            mcpServers = dev.jev.wechatmood.mcp.McpConfig.decode(bundle.getString(dev.jev.wechatmood.mcp.McpConfig.KEY_SERVERS)))
    }.getOrNull()
}
