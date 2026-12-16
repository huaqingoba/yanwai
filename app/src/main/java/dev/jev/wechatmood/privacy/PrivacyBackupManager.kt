package dev.jev.wechatmood.privacy

import android.content.Context
import android.content.SharedPreferences
import dev.jev.wechatmood.core.ApiCredentials
import dev.jev.wechatmood.core.EncryptedCredentials
import dev.jev.wechatmood.core.ModulePrefs
import dev.jev.wechatmood.core.ReplyIdentityProvider
import dev.jev.wechatmood.core.SettingsProvider
import dev.jev.wechatmood.memory.MemoryStorage
import dev.jev.wechatmood.report.ReportReading
import dev.jev.wechatmood.report.ReportStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets

data class PrivacyExportOptions(
    val sections: Set<PrivacyBackupCodec.Section> = PrivacyBackupCodec.Section.entries.toSet(),
    val includeApiKeys: Boolean = false,
    val password: String? = null,
    val encryptWholeBackup: Boolean = false,
)

data class PrivacyImportOptions(
    val sections: Set<PrivacyBackupCodec.Section> = PrivacyBackupCodec.Section.entries.toSet(),
    val overwrite: Boolean = true,
    val includeApiKeys: Boolean = false,
)

data class PrivacyImportResult(
    val settings: Int = 0,
    val roles: Int = 0,
    val profiles: Int = 0,
    val reports: Int = 0,
    val credentials: Int = 0,
)

/** Android-facing collection and restore boundary for [PrivacyBackupCodec]. */
object PrivacyBackupManager {
    fun export(context: Context, options: PrivacyExportOptions = PrivacyExportOptions()): String {
        val app = context.applicationContext ?: context
        val sections = options.sections
        val prefs = app.getSharedPreferences(ModulePrefs.FILE_NAME, Context.MODE_PRIVATE)
        ApiCredentials.migrate(prefs)
        val settings = if (PrivacyBackupCodec.Section.SETTINGS in sections)
            settings(prefs).put(SettingsProvider.CONVERSATION_LEARNING, MemoryStorage.enabled(app)) else JSONObject()
        val roles = if (PrivacyBackupCodec.Section.ROLES in sections) roles(app) else JSONArray()
        val profiles = if (PrivacyBackupCodec.Section.PROFILES in sections) profiles(app) else JSONArray()
        val reports = if (PrivacyBackupCodec.Section.REPORTS in sections) reports(app.filesDir) else JSONArray()
        val credentials = if (options.includeApiKeys) credentials(prefs) else emptyMap()
        return PrivacyBackupCodec.encode(settings, roles, profiles, reports, credentials,
            options.password, options.encryptWholeBackup)
    }

    fun preview(raw: String) = PrivacyBackupCodec.inspect(raw)

    fun restore(context: Context, raw: String, password: String? = null,
        options: PrivacyImportOptions = PrivacyImportOptions()): PrivacyImportResult {
        val app = context.applicationContext ?: context
        val decoded = PrivacyBackupCodec.decode(raw, password, options.includeApiKeys)
        var settingsCount = 0
        var roleCount = 0
        var profileCount = 0
        var reportCount = 0
        var credentialCount = 0
        if (PrivacyBackupCodec.Section.SETTINGS in options.sections &&
            (decoded.settings.length() > 0 || decoded.credentials.isNotEmpty())) {
            val learning = if (decoded.settings.has(SettingsProvider.CONVERSATION_LEARNING))
                decoded.settings.getBoolean(SettingsProvider.CONVERSATION_LEARNING) else null
            SettingsProvider.save(app) {
                decoded.settings.keys().asSequence().sorted().forEach { key ->
                    if (key != SettingsProvider.CONVERSATION_LEARNING && safeSettingKey(key)) {
                        putJsonValue(this, key, decoded.settings.get(key))
                        settingsCount++
                    }
                }
                decoded.credentials.forEach { (key, value) ->
                    if (PrivacyBackupCodec.isCredentialName(key)) {
                        putString(key, value)
                        credentialCount++
                    }
                }
            }.also { check(it) { "配置保存失败" } }
            learning?.let { MemoryStorage.enable(app, it) }
        }
        if (PrivacyBackupCodec.Section.ROLES in options.sections) {
            val existing = ReplyIdentityProvider.roles(app).associateBy { it.id }
            for (index in 0 until decoded.roles.length()) {
                val role = dev.jev.wechatmood.reply.ReplyRole.decode(decoded.roles.getString(index))
                val old = existing[role.id]
                if (old != null && !options.overwrite) continue
                ReplyIdentityProvider.restoreRole(app, role)
                roleCount++
            }
        }
        if (PrivacyBackupCodec.Section.PROFILES in options.sections) {
            for (index in 0 until decoded.profiles.length()) {
                val item = decoded.profiles.getJSONObject(index)
                val key = item.getString("key")
                PrivacyBackupCodec.validateProfileKey(key)
                val value = JSONObject(item.getJSONObject("data").toString())
                // Redacted exports intentionally omit identifying columns. The opaque key remains
                // stable for the same verified contact and is sufficient for a later profile read.
                value.put("account", value.optString("account"))
                    .put("talker", value.optString("talker"))
                    .put("name", value.optString("name"))
                    .put("alias", value.optString("alias").ifBlank { "已导入联系人 · ${key.takeLast(8)}" })
                if (!options.overwrite && MemoryStorage.row(app, key) != null) continue
                MemoryStorage.restoreRow(app, key, value)
                profileCount++
            }
        }
        if (PrivacyBackupCodec.Section.REPORTS in options.sections) {
            for (index in 0 until decoded.reports.length()) {
                val item = decoded.reports.getJSONObject(index)
                val hash = item.getString("talker_hash")
                val json = item.getString("json")
                ReportStore.receive(app.filesDir, hash, json)
                reportCount++
            }
        }
        return PrivacyImportResult(settingsCount, roleCount, profileCount, reportCount, credentialCount)
    }

    private fun settings(prefs: SharedPreferences): JSONObject = JSONObject().apply {
        prefs.all.toSortedMap().forEach { (key, value) ->
            // Generation/revision are local synchronization state; credentials are exported only
            // through the separately encrypted section.
            if (key == SettingsProvider.KEY_GENERATION || key == SettingsProvider.KEY_REVISION ||
                EncryptedCredentials.isCredential(key) || key.startsWith("encrypted_v1_")) return@forEach
            when (value) {
                is String, is Boolean, is Int, is Long, is Float, is Double -> put(key, value)
                is Set<*> -> put(key, JSONArray(value.filterIsInstance<String>().sorted()))
            }
        }
    }

    private fun credentials(prefs: SharedPreferences): Map<String, String> = buildMap {
        prefs.all.keys.filter { EncryptedCredentials.isCredential(it) && !it.startsWith("encrypted_v1_") }
            .sorted().forEach { key ->
                ApiCredentials.getString(prefs, key, null)?.takeIf(String::isNotEmpty)?.let { put(key, it) }
            }
    }

    private fun roles(context: Context): JSONArray = JSONArray(
        ReplyIdentityProvider.roles(context).map { it.encode(includeBackground = true) })

    private fun profiles(context: Context): JSONArray = JSONArray(
        MemoryStorage.backupRows(context).map { (key, raw) ->
            PrivacyBackupCodec.validateProfileKey(key)
            val data = JSONObject(raw.toString())
            // Keep facts and style so the backup remains useful, while removing clear contact
            // identifiers from the default export. The user can still restore by opaque key.
            listOf("account", "talker", "name", "alias").forEach(data::remove)
            JSONObject().put("key", key).put("data", data)
        })

    private fun reports(filesDir: File): JSONArray = JSONArray(
        ReportStore.list(filesDir).map { stored ->
            val json = ReportReading.read(stored.id.file(filesDir, "json"))
            PrivacyBackupCodec.validateReportIdentity(stored.id.talkerHash, stored.id.stamp)
            JSONObject().put("talker_hash", stored.id.talkerHash)
                .put("created_at", stored.id.stamp).put("json", json)
        })

    private fun safeSettingKey(key: String) = key.matches(Regex("[A-Za-z0-9_.-]{1,128}")) &&
        key != SettingsProvider.KEY_GENERATION && key != SettingsProvider.KEY_REVISION &&
        !PrivacyBackupCodec.isCredentialName(key)

    private fun putJsonValue(editor: SharedPreferences.Editor, key: String, value: Any) {
        when (value) {
            JSONObject.NULL -> editor.remove(key)
            is String -> editor.putString(key, value)
            is Boolean -> editor.putBoolean(key, value)
            is Int -> editor.putInt(key, value)
            is Long -> editor.putLong(key, value)
            is Float -> editor.putFloat(key, value)
            is Double -> editor.putString(key, value.toString())
            is JSONArray -> editor.putStringSet(key, (0 until value.length()).map { value.getString(it) }.toMutableSet())
            else -> editor.putString(key, value.toString())
        }
    }
}
