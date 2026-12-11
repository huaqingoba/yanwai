package dev.jev.wechatmood.core

import java.security.MessageDigest

/** Only explicit, verified account/chat opt-ins are stored. Reads never infer a legacy owner. */
class ConversationSwitches(initial: Set<String>, private val persist: (Set<String>) -> Boolean) {
    @Volatile private var enabledKeys = initial.mapTo(linkedSetOf()) {
        // The old format was exactly SHA-256(talker), with no account information at all.
        // Retain it as an unassigned migration marker, never as an account's authorization.
        if (HASH.matches(it)) LEGACY + it else it
    }.toSet()

    init {
        if (enabledKeys != initial) persist(enabledKeys)
    }

    fun isEnabled(account: String?, talker: String?): Boolean = storageKey(account, talker)?.let { it in enabledKeys } == true

    fun needsMigration(account: String?, talker: String?): Boolean = !talker.isNullOrBlank() &&
        LEGACY + digest(talker) in enabledKeys && !isEnabled(account, talker)

    @Synchronized fun setEnabled(account: String?, talker: String?, enabled: Boolean): Boolean {
        val key = storageKey(account, talker) ?: return false
        val next = if (enabled) enabledKeys + key else enabledKeys - key
        if (next == enabledKeys) return true
        if (!persist(next)) return false
        enabledKeys = next
        return true
    }

    companion object {
        private val HASH = Regex("[0-9a-f]{64}")
        private const val LEGACY = "legacy-unassigned:"

        /** Account is ReplyDatabaseHistory's verified database scope; pending/memory scopes fail closed. */
        fun storageKey(account: String?, talker: String?): String? {
            if (account == null || !HASH.matches(account) || talker.isNullOrBlank()) return null
            return "account-v1:" + digest("$account\u0000$talker")
        }

        private fun digest(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }
}
