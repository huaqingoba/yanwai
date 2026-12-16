package dev.jev.wechatmood.privacy

import dev.jev.wechatmood.core.AesGcmCipher
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import org.json.JSONArray
import org.json.JSONObject

/** The on-disk format is deliberately independent from Android Parcelable/Bundle formats. */
object PrivacyBackupCodec {
    const val FORMAT = "yanwai-privacy-backup"
    const val VERSION = 1
    const val MAX_BYTES = 16 * 1024 * 1024
    const val MAX_PASSWORD_LENGTH = 256
    private const val MIN_PASSWORD_LENGTH = 8
    private const val KDF_ITERATIONS = 120_000
    private const val KDF_BITS = 256
    private const val SALT_BYTES = 16

    enum class Section(val wireName: String, val label: String) {
        SETTINGS("settings", "模型与应用配置"),
        ROLES("roles", "角色与口吻"),
        PROFILES("profiles", "联系人档案"),
        REPORTS("reports", "关系报告");

        companion object {
            fun fromWire(value: String) = entries.firstOrNull { it.wireName == value }
        }
    }

    data class Preview(
        val version: Int,
        val encryptedPayload: Boolean,
        val encryptedCredentials: Boolean,
        val redacted: Boolean,
        val sections: Map<Section, Int>,
        val byteCount: Int,
    ) {
        val sectionLabels: List<String> get() = sections.map { (section, count) -> "${section.label}（$count）" }
    }

    data class Decoded(
        val preview: Preview,
        val settings: JSONObject,
        val roles: JSONArray,
        val profiles: JSONArray,
        val reports: JSONArray,
        val credentials: Map<String, String>,
    )

    /** Build a backup. Credentials are never written unless a password is supplied explicitly. */
    fun encode(
        settings: JSONObject = JSONObject(),
        roles: JSONArray = JSONArray(),
        profiles: JSONArray = JSONArray(),
        reports: JSONArray = JSONArray(),
        credentials: Map<String, String> = emptyMap(),
        password: String? = null,
        encryptWholeBackup: Boolean = false,
    ): String {
        require(credentials.keys.all { isCredentialName(it) }) { "备份中含未知的密钥字段" }
        require(credentials.values.all { it.length <= 16 * 1024 }) { "API Key 过长" }
        require(credentials.isEmpty() || !password.isNullOrEmpty()) { "导出 API Key 必须设置备份密码" }
        require(!encryptWholeBackup || !password.isNullOrEmpty()) { "密码加密备份必须设置密码" }
        password?.let(::checkPassword)
        val root = JSONObject()
            .put("format", FORMAT)
            .put("version", VERSION)
            .put("created_at", System.currentTimeMillis())
            .put("redacted", true)
            .put("credentials_encrypted", credentials.isNotEmpty())
            .put("sections", JSONObject()
                .put(Section.SETTINGS.wireName, settings.length())
                .put(Section.ROLES.wireName, roles.length())
                .put(Section.PROFILES.wireName, profiles.length())
                .put(Section.REPORTS.wireName, reports.length()))
            .put("settings", settings)
            .put("roles", roles)
            .put("profiles", profiles)
            .put("reports", reports)
        if (credentials.isNotEmpty()) {
            root.put("credentials", encryptCredentials(credentials, requireNotNull(password)))
        }
        val plain = root.toString()
        val encoded = if (encryptWholeBackup) {
            val sectionCounts = root.getJSONObject("sections")
            val salt = ByteArray(SALT_BYTES).also(SecureRandom()::nextBytes)
            val payload = AesGcmCipher { derive(requireNotNull(password), salt) }
                .seal(plain.toByteArray(StandardCharsets.UTF_8))
            JSONObject()
                .put("format", FORMAT)
                .put("version", VERSION)
                .put("created_at", root.getLong("created_at"))
                .put("redacted", true)
                .put("encrypted_payload", true)
                .put("credentials_encrypted", credentials.isNotEmpty())
                .put("sections", sectionCounts)
                .put("payload", encryptionContainer(salt, payload)).toString(2)
        } else root.toString(2)
        require(encoded.toByteArray(StandardCharsets.UTF_8).size <= MAX_BYTES) { "备份文件过大" }
        inspect(encoded)
        return encoded
    }

    /** Parse only the header and section counts; useful before asking for an API-key password. */
    fun inspect(raw: String): Preview {
        requireSize(raw)
        val root = JSONObject(raw)
        require(root.optString("format") == FORMAT) { "不是言外隐私备份文件" }
        val version = root.optInt("version", -1)
        require(version == VERSION) { "不支持的备份版本：$version" }
        if (root.optBoolean("encrypted_payload", false)) {
            val counts = root.optJSONObject("sections") ?: throw IllegalArgumentException("备份缺少区块目录")
            val sections = linkedMapOf<Section, Int>()
            Section.entries.forEach { section ->
                val count = counts.optInt(section.wireName, -1)
                require(count in 0..10_000) { "备份区块数量无效" }
                sections[section] = count
            }
            val container = root.optJSONObject("payload") ?: throw IllegalArgumentException("备份缺少加密内容")
            validateEncryptionContainer(container)
            return Preview(version, true, root.optBoolean("credentials_encrypted", false),
                root.optBoolean("redacted", false), sections, raw.toByteArray(StandardCharsets.UTF_8).size)
        }
        val settings = objectField(root, "settings")
        val roles = arrayField(root, "roles")
        val profiles = arrayField(root, "profiles")
        val reports = arrayField(root, "reports")
        validateSections(root.optJSONObject("sections"), settings, roles, profiles, reports)
        validateRoles(roles)
        validateProfiles(profiles)
        validateReports(reports)
        val encrypted = root.optBoolean("credentials_encrypted", false)
        if (encrypted) require(root.optJSONObject("credentials") != null) { "备份缺少加密密钥区" }
        return Preview(version, false, encrypted, root.optBoolean("redacted", false), linkedMapOf(
            Section.SETTINGS to settings.length(), Section.ROLES to roles.length(),
            Section.PROFILES to profiles.length(), Section.REPORTS to reports.length()), raw.toByteArray(StandardCharsets.UTF_8).size)
    }

    fun decode(raw: String, password: String? = null, includeCredentials: Boolean = false): Decoded {
        val preview = inspect(raw)
        val outer = JSONObject(raw)
        val root = if (preview.encryptedPayload) {
            checkPassword(requireNotNull(password))
            val container = outer.getJSONObject("payload")
            val plain = decryptPayload(container, requireNotNull(password))
            val decoded = JSONObject(plain)
            require(decoded.optBoolean("encrypted_payload", false).not()) { "备份加密层无效" }
            val innerPreview = inspect(plain)
            require(innerPreview.sections == preview.sections) { "加密备份区块目录不匹配" }
            decoded
        } else outer
        val credentials = if (preview.encryptedCredentials && includeCredentials && password != null) {
            checkPassword(password)
            decryptCredentials(root.getJSONObject("credentials"), password)
        } else emptyMap()
        return Decoded(preview, objectField(root, "settings"), arrayField(root, "roles"),
            arrayField(root, "profiles"), arrayField(root, "reports"), credentials)
    }

    internal fun isCredentialName(name: String): Boolean =
        name.startsWith("encrypted_v1_") || name == "api_key" || name == "reply_api_key" ||
            name == "intent_api_key" || name == "memory_api_key" ||
            ((name.startsWith("channel_") || name.startsWith("reply_profile_") ||
                name.startsWith("intent_profile_")) && name.endsWith("_key"))

    internal fun validateProfileKey(key: String) {
        require(key.matches(Regex("book\\.[0-9a-f]{64}"))) { "档案键无效" }
        require(!key.contains("..") && !key.contains('/') && !key.contains('\\') && !key.contains('\u0000')) {
            "档案路径无效"
        }
    }

    internal fun validateReportIdentity(hash: String, stamp: Long) {
        require(hash.matches(Regex("[0-9a-f]{64}"))) { "报告编号无效" }
        require(stamp >= 0) { "报告时间无效" }
    }

    private fun objectField(root: JSONObject, key: String) = root.optJSONObject(key)
        ?: throw IllegalArgumentException("备份缺少 $key 区")

    private fun arrayField(root: JSONObject, key: String) = root.optJSONArray(key)
        ?: throw IllegalArgumentException("备份缺少 $key 区")

    private fun validateSections(declared: JSONObject?, settings: JSONObject, roles: JSONArray,
        profiles: JSONArray, reports: JSONArray) {
        if (declared == null) return
        require(declared.optInt(Section.SETTINGS.wireName, -1) == settings.length()) { "配置数量校验失败" }
        require(declared.optInt(Section.ROLES.wireName, -1) == roles.length()) { "角色数量校验失败" }
        require(declared.optInt(Section.PROFILES.wireName, -1) == profiles.length()) { "档案数量校验失败" }
        require(declared.optInt(Section.REPORTS.wireName, -1) == reports.length()) { "报告数量校验失败" }
    }

    private fun validateProfiles(profiles: JSONArray) {
        require(profiles.length() <= 10_000) { "档案数量过多" }
        for (index in 0 until profiles.length()) {
            val item = profiles.optJSONObject(index) ?: throw IllegalArgumentException("档案条目无效")
            validateProfileKey(item.optString("key"))
            require(item.optJSONObject("data") != null) { "档案内容无效" }
        }
    }

    private fun validateRoles(roles: JSONArray) {
        require(roles.length() <= 100) { "角色数量过多" }
        for (index in 0 until roles.length()) {
            val raw = roles.optString(index, "")
            val role = runCatching { JSONObject(raw) }.getOrElse { throw IllegalArgumentException("角色条目无效") }
            require(role.optString("id").matches(Regex("role:[0-9a-f-]{36}|contact:[0-9a-f]{64}"))) { "角色编号无效" }
            require(role.optString("name").isNotBlank() && role.optString("name").length <= 40) { "角色名称无效" }
            require(role.optString("background").length <= 2_000) { "角色背景过长" }
            require(role.optString("revision").length in 1..64) { "角色版本无效" }
        }
    }

    private fun validateReports(reports: JSONArray) {
        require(reports.length() <= 10_000) { "报告数量过多" }
        for (index in 0 until reports.length()) {
            val item = reports.optJSONObject(index) ?: throw IllegalArgumentException("报告条目无效")
            val hash = item.optString("talker_hash")
            val stamp = item.optLong("created_at", -1)
            validateReportIdentity(hash, stamp)
            val raw = item.optString("json")
            require(raw.isNotBlank() && raw.toByteArray(StandardCharsets.UTF_8).size <= 2 * 1024 * 1024) { "报告内容无效" }
            val report = JSONObject(raw)
            require(report.optInt("schema_version", -1) == 1) { "不支持的报告格式" }
            require(report.optLong("created_at", -1) == stamp) { "报告文件名与内容不一致" }
        }
    }

    private fun requireSize(raw: String) {
        require(raw.toByteArray(StandardCharsets.UTF_8).size in 1..MAX_BYTES) { "备份文件大小无效" }
    }

    private fun checkPassword(password: String) {
        require(password.length in MIN_PASSWORD_LENGTH..MAX_PASSWORD_LENGTH) { "备份密码需为 8–256 个字符" }
    }

    private fun encryptCredentials(values: Map<String, String>, password: String): JSONObject {
        val salt = ByteArray(SALT_BYTES).also(SecureRandom()::nextBytes)
        val sealed = AesGcmCipher { derive(password, salt) }
            .seal(JSONObject(values).toString().toByteArray(StandardCharsets.UTF_8))
        return encryptionContainer(salt, sealed)
    }

    private fun encryptionContainer(salt: ByteArray, payload: String) = JSONObject()
        .put("algorithm", "PBKDF2WithHmacSHA256/AES-256-GCM")
        .put("iterations", KDF_ITERATIONS)
        .put("salt", Base64.getEncoder().encodeToString(salt))
        .put("payload", payload)

    private fun validateEncryptionContainer(container: JSONObject) {
        require(container.optString("algorithm") == "PBKDF2WithHmacSHA256/AES-256-GCM") { "不支持的备份加密算法" }
        require(container.optInt("iterations") == KDF_ITERATIONS) { "不支持的备份加密参数" }
        val salt = runCatching { Base64.getDecoder().decode(container.getString("salt")) }
            .getOrElse { throw IllegalArgumentException("备份密钥盐值无效") }
        require(salt.size == SALT_BYTES && container.optString("payload").isNotBlank()) { "备份加密内容无效" }
    }

    private fun decryptPayload(container: JSONObject, password: String): String {
        validateEncryptionContainer(container)
        val salt = Base64.getDecoder().decode(container.getString("salt"))
        val plain = runCatching {
            AesGcmCipher { derive(password, salt) }.unseal(container.getString("payload"))
        }.getOrElse { throw IllegalArgumentException("备份密码错误或文件已损坏") }
        require(plain.size <= MAX_BYTES) { "解密后的备份文件过大" }
        return String(plain, StandardCharsets.UTF_8)
    }

    private fun decryptCredentials(container: JSONObject, password: String): Map<String, String> {
        validateEncryptionContainer(container)
        val salt = runCatching { Base64.getDecoder().decode(container.getString("salt")) }
            .getOrElse { throw IllegalArgumentException("备份密钥盐值无效") }
        require(salt.size == SALT_BYTES) { "备份密钥盐值无效" }
        val plain = runCatching {
            AesGcmCipher { derive(password, salt) }.unseal(container.getString("payload"))
        }.getOrElse { throw IllegalArgumentException("备份密码错误或密钥区已损坏") }
        val json = runCatching { JSONObject(String(plain, StandardCharsets.UTF_8)) }
            .getOrElse { throw IllegalArgumentException("备份密钥区已损坏") }
        val values = linkedMapOf<String, String>()
        json.keys().forEach { key ->
            require(isCredentialName(key) && !key.startsWith("encrypted_v1_")) { "备份中含未知的密钥字段" }
            values[key] = json.optString(key)
        }
        return values
    }

    private fun derive(password: String, salt: ByteArray): SecretKeySpec {
        val spec = PBEKeySpec(password.toCharArray(), salt, KDF_ITERATIONS, KDF_BITS)
        return try {
            SecretKeySpec(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded, "AES")
        } finally { spec.clearPassword() }
    }
}
