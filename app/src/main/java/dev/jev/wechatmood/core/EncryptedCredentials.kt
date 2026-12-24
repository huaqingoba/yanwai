package dev.jev.wechatmood.core

/** No Android dependency: migration can be exercised with real AES/GCM and durable-store failures. */
internal class EncryptedCredentials(
    private val read: (String) -> String?,
    private val commit: (Map<String, String?>) -> Boolean,
    private val seal: (String) -> String,
    private val unseal: (String) -> String,
    private val protect: (String) -> Unit = {},
    private val failure: (String, Throwable) -> Unit = { _, _ -> },
) {
    fun get(name: String): String? {
        val plain = read(name)
        if (plain != null) {
            protect(plain)
            // Keep the old value until the persisted ciphertext has actually been read back.
            runCatching {
                val encrypted = read(encryptedName(name))
                if (encrypted == null || runCatching { unseal(encrypted) }.getOrNull() != plain) {
                    val updates = encoded(name, plain).filterKeys { it != name }
                    check(commit(updates)) { "Encrypted credential write failed" }
                }
                check(unseal(requireNotNull(read(encryptedName(name)))) == plain) { "Credential verification failed" }
                check(commit(mapOf(name to null))) { "Plaintext credential cleanup failed" }
            }.onFailure { failure(name, it) }
            return plain
        }
        return runCatching { read(encryptedName(name))?.let(unseal)?.also(protect) }
            .onFailure { failure(name, it) }.getOrNull()
    }

    /** A failed seal aborts the entire settings edit before SharedPreferences.commit(). */
    fun encoded(name: String, value: String?): Map<String, String?> {
        if (value == null) return mapOf(name to null, encryptedName(name) to null)
        protect(value)
        val encrypted = seal(value)
        check(unseal(encrypted) == value) { "Credential verification failed" }
        return mapOf(name to null, encryptedName(name) to encrypted)
    }

    companion object {
        private const val PREFIX = "encrypted_v1_"
        fun encryptedName(name: String) = PREFIX + name
        fun isCredential(name: String) = name in setOf("reply_api_key", "intent_api_key", "memory_api_key", "jev_api_key") ||
            name.startsWith(dev.jev.wechatmood.mcp.McpConfig.TOKEN_PREFIX) ||
            ((name.startsWith("reply_profile_") || name.startsWith("intent_profile_")) && name.endsWith("_key"))
    }
}
