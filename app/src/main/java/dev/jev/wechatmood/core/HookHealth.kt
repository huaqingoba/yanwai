package dev.jev.wechatmood.core

import android.content.Context
import android.os.Bundle
import android.os.Process
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors

data class HookHealthEntry(
    val key: String,
    val label: String,
    val ok: Boolean,
    val detail: String,
    val method: String,
    val updatedAt: Long,
)

data class HookHealthSnapshot(
    val wechatVersionName: String = "",
    val wechatVersionCode: Long = 0L,
    val processPid: Int = 0,
    val processStartedAt: Long = 0L,
    val updatedAt: Long = 0L,
    val entries: List<HookHealthEntry> = emptyList(),
) {
    fun displayEntries(): List<HookHealthEntry> = HookHealth.expected.map { spec ->
        entries.firstOrNull { it.key == spec.key } ?: HookHealthEntry(
            key = spec.key,
            label = spec.label,
            ok = false,
            detail = "微信进程尚未上报",
            method = spec.method,
            updatedAt = 0L,
        )
    }
}

data class HookHealthRowText(val icon: String, val state: String, val detail: String)

object HookHealthPresentation {
    fun row(entry: HookHealthEntry): HookHealthRowText = if (entry.ok) {
        HookHealthRowText("✓", "已命中", entry.detail)
    } else {
        HookHealthRowText("✗", "未命中", entry.detail)
    }

    fun homeSummary(snapshot: HookHealthSnapshot): String {
        if (snapshot.entries.isEmpty()) return "微信适配自检 · 尚未收到微信上报"
        val failures = snapshot.displayEntries().count { !it.ok }
        return if (failures == 0) "微信适配自检 · 全部命中"
        else "微信适配自检 · 当前微信版本有 $failures 项未适配"
    }

    fun hostSummary(snapshot: HookHealthSnapshot): String = buildString {
        if (snapshot.wechatVersionName.isBlank()) {
            appendLine("微信版本：尚未收到微信进程上报")
        } else {
            appendLine("微信版本：${snapshot.wechatVersionName} (${snapshot.wechatVersionCode})")
        }
        if (snapshot.processPid == 0) {
            appendLine("微信进程：尚未收到微信进程上报")
        } else {
            appendLine("微信进程：PID ${snapshot.processPid}，启动于 ${formatTime(snapshot.processStartedAt)}")
        }
        append("最近上报：${formatTime(snapshot.updatedAt)}")
    }

    private fun formatTime(value: Long): String = if (value <= 0L) "无" else {
        java.text.DateFormat.getDateTimeInstance().format(java.util.Date(value))
    }
}

object HookHealth {
    const val KEY_MOMENTS_IMPROVE = "moments.improve"
    const val KEY_MOMENTS_LEGACY = "moments.legacy"
    const val KEY_MOMENTS_DETAIL = "moments.detail"
    const val KEY_MOMENTS_POPUP_FIELD = "moments.improve_popup_field"
    const val KEY_MOMENTS_TIMELINE_IDS = "moments.native_timeline_ids"
    const val KEY_MOMENTS_DETAIL_IDS = "moments.native_detail_ids"
    const val KEY_MESSAGE_MENU = "message.menu"
    const val KEY_MESSAGE_BIND = "message.bind"
    const val KEY_SETTINGS_ENTRY = "settings.entry"
    const val KEY_CHAT_ANTI_RECALL = "chat.anti_recall"
    const val KEY_CHAT_INPUT_GLASS = "chat.input_glass"

    internal const val RECORD_METHOD = "hook_health_record"
    internal const val SESSION_METHOD = "hook_health_session"
    internal const val READ_METHOD = "hook_health_read"
    internal const val PAYLOAD = "hook_health_payload"

    private const val PREF_KEY = "hook_health_snapshot_v1"
    private const val MAX_DETAIL = 4 * 1024
    private const val MAX_METHOD = 2 * 1024

    internal data class Spec(val key: String, val label: String, val method: String)

    internal val expected = listOf(
        Spec(KEY_MOMENTS_IMPROVE, "朋友圈菜单 · IMPROVE", "gk4.j0.a(View) / ImproveInteractionUtil"),
        Spec(KEY_MOMENTS_LEGACY, "朋友圈菜单 · LEGACY", "az.a(View)"),
        Spec(KEY_MOMENTS_DETAIL, "朋友圈菜单 · DETAIL", "SnsCommentDetailUI$64.onClick(View)"),
        Spec(KEY_MOMENTS_POPUP_FIELD, "朋友圈 Popup 字段", "mk4.w.d / IMPROVE_POPUP_FIELD_NAME"),
        Spec(KEY_MOMENTS_TIMELINE_IDS, "朋友圈原生菜单 · 列表 ID", "MomentsNativeMenuLayouts.timeline"),
        Spec(KEY_MOMENTS_DETAIL_IDS, "朋友圈原生菜单 · 详情 ID", "MomentsNativeMenuLayouts.detail"),
        Spec(KEY_MESSAGE_MENU, "聊天「翻译意图 / 帮我回」菜单", "MessageMenu builders/select handlers"),
        Spec(KEY_MESSAGE_BIND, "聊天消息绑定", "xl5.g.h / MvvmChattingItem.onBindView"),
        Spec(KEY_SETTINGS_ENTRY, "微信设置入口", "SETTINGS_ENTRY_HOOK_READY"),
        Spec(KEY_CHAT_ANTI_RECALL, "聊天防撤回", "XmlParser / NetSceneRevokeMsg"),
        Spec(KEY_CHAT_INPUT_GLASS, "聊天输入栏液态玻璃", "ChatFooter.initSmileyBtn / SnsCommentFooter"),
    )

    private val reporter = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "yanwai-hook-health").apply { isDaemon = true }
    }
    private var hostContext: Context? = null
    private var processStartedAt = 0L
    private var wechatVersionName = ""
    private var wechatVersionCode = 0L

    @Synchronized
    fun start(context: Context) {
        if (hostContext != null) return
        hostContext = context.applicationContext ?: context
        processStartedAt = System.currentTimeMillis()
        runCatching {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo("com.tencent.mm", 0).let {
                wechatVersionName = it.versionName.orEmpty()
                wechatVersionCode = it.longVersionCode
            }
        }
        val extras = Bundle().apply {
            putString("version_name", wechatVersionName)
            putLong("version_code", wechatVersionCode)
            putInt("pid", Process.myPid())
            putLong("process_started_at", processStartedAt)
        }
        enqueue(SESSION_METHOD, extras)
    }

    fun record(key: String, ok: Boolean, detail: String, method: String = "") {
        val context = hostContext ?: return
        val extras = Bundle().apply {
            putString("key", key)
            putBoolean("ok", ok)
            putString("detail", detail.take(MAX_DETAIL))
            putString("method", method.take(MAX_METHOD))
            putLong("updated_at", System.currentTimeMillis())
            putString("version_name", wechatVersionName)
            putLong("version_code", wechatVersionCode)
            putInt("pid", Process.myPid())
            putLong("process_started_at", processStartedAt)
        }
        enqueue(RECORD_METHOD, extras, context)
    }

    fun read(context: Context): HookHealthSnapshot {
        val payload = runCatching {
            SettingsTransport.call(context, READ_METHOD, null, null)?.getString(PAYLOAD)
        }.getOrNull()
        return decode(payload ?: readStoredPayload(context))
    }

    internal fun readCached(context: Context): HookHealthSnapshot = decode(readStoredPayload(context))

    internal fun storeSession(context: Context, extras: Bundle): Boolean {
        val snapshot = HookHealthSnapshot(
            wechatVersionName = extras.getString("version_name").orEmpty(),
            wechatVersionCode = extras.getLong("version_code"),
            processPid = extras.getInt("pid"),
            processStartedAt = extras.getLong("process_started_at"),
        )
        return writeStoredPayload(context, encode(snapshot))
    }

    internal fun storeRecord(context: Context, extras: Bundle): Boolean {
        val previous = readStored(context)
        val key = extras.getString("key").orEmpty()
        if (key.isBlank()) return false
        val entry = HookHealthEntry(
            key = key,
            label = expected.firstOrNull { it.key == key }?.label ?: key,
            ok = extras.getBoolean("ok"),
            detail = extras.getString("detail").orEmpty(),
            method = extras.getString("method").orEmpty()
                .ifBlank { expected.firstOrNull { it.key == key }?.method.orEmpty() },
            updatedAt = extras.getLong("updated_at").takeIf { it > 0L } ?: System.currentTimeMillis(),
        )
        val entries = previous.entries.filterNot { it.key == key } + entry
        val snapshot = previous.copy(
            wechatVersionName = extras.getString("version_name").orEmpty().ifBlank { previous.wechatVersionName },
            wechatVersionCode = extras.getLong("version_code").takeIf { it > 0L } ?: previous.wechatVersionCode,
            processPid = extras.getInt("pid").takeIf { it > 0 } ?: previous.processPid,
            processStartedAt = extras.getLong("process_started_at").takeIf { it > 0L } ?: previous.processStartedAt,
            updatedAt = maxOf(previous.updatedAt, entry.updatedAt),
            entries = entries,
        )
        return writeStoredPayload(context, encode(snapshot))
    }

    internal fun storedPayload(context: Context): String = encode(readStored(context))

    private fun enqueue(method: String, extras: Bundle, context: Context? = hostContext) {
        val target = context ?: return
        reporter.execute {
            runCatching { SettingsTransport.call(target, method, null, extras) }
                .onFailure { MoodLog.w("HOOK_HEALTH_REPORT_FAILED method=$method ${it.javaClass.simpleName}") }
        }
    }

    private fun readStoredPayload(context: Context): String = readStoredPreferences(context)
        .getString(PREF_KEY, "{}").orEmpty()

    private fun readStored(context: Context): HookHealthSnapshot = decode(readStoredPayload(context))

    private fun readStoredPreferences(context: Context) =
        context.getSharedPreferences(SettingsProvider.RUNTIME_FILE, Context.MODE_PRIVATE or Context.MODE_MULTI_PROCESS)

    private fun writeStoredPayload(context: Context, payload: String): Boolean = runCatching {
        readStoredPreferences(context).edit().putString(PREF_KEY, payload).commit()
    }.getOrDefault(false)

    internal fun encode(snapshot: HookHealthSnapshot): String = JSONObject().apply {
        put("wechat_version_name", snapshot.wechatVersionName)
        put("wechat_version_code", snapshot.wechatVersionCode)
        put("process_pid", snapshot.processPid)
        put("process_started_at", snapshot.processStartedAt)
        put("updated_at", snapshot.updatedAt)
        put("entries", JSONArray(snapshot.entries.map { entry ->
            JSONObject().apply {
                put("key", entry.key)
                put("label", entry.label)
                put("ok", entry.ok)
                put("detail", entry.detail)
                put("method", entry.method)
                put("updated_at", entry.updatedAt)
            }
        }))
    }.toString()

    internal fun decode(payload: String): HookHealthSnapshot = runCatching {
        val root = JSONObject(payload)
        val entries = root.optJSONArray("entries")?.let { array ->
            buildList {
                for (index in 0 until array.length()) {
                    val item = array.optJSONObject(index) ?: continue
                    val key = item.optString("key")
                    if (key.isBlank()) continue
                    add(HookHealthEntry(
                        key = key,
                        label = item.optString("label", expected.firstOrNull { it.key == key }?.label ?: key),
                        ok = item.optBoolean("ok", false),
                        detail = item.optString("detail"),
                        method = item.optString("method", expected.firstOrNull { it.key == key }?.method.orEmpty()),
                        updatedAt = item.optLong("updated_at", 0L),
                    ))
                }
            }
        }.orEmpty()
        HookHealthSnapshot(
            wechatVersionName = root.optString("wechat_version_name"),
            wechatVersionCode = root.optLong("wechat_version_code", 0L),
            processPid = root.optInt("process_pid", 0),
            processStartedAt = root.optLong("process_started_at", 0L),
            updatedAt = root.optLong("updated_at", 0L),
            entries = entries,
        )
    }.getOrDefault(HookHealthSnapshot())
}
