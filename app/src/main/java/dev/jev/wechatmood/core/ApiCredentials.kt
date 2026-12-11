package dev.jev.wechatmood.core

import android.content.SharedPreferences

/** The only module-side credential boundary. Wire bundles still carry the selected key in memory. */
object ApiCredentials {
    private fun store(prefs: SharedPreferences) = EncryptedCredentials(
        { prefs.getString(it, null) },
        { values ->
            val before = values.keys.associateWith { prefs.getString(it, null) }
            val saved = prefs.edit().apply { values.forEach { (key, value) -> putString(key, value) } }.commit()
            // Android updates its in-memory map even when commit returns false. Restore that map,
            // too, so a failed cleanup cannot hide the surviving plaintext from the next read.
            if (!saved) prefs.edit().apply { before.forEach { (key, value) -> putString(key, value) } }.commit()
            saved
        },
        { checkNotNull(SettingsSnapshotCache.sealText(it)) { "Keystore encryption unavailable" } },
        { checkNotNull(SettingsSnapshotCache.unsealText(it)) { "Keystore decryption unavailable" } },
        MoodLog::protect,
        { name, error -> MoodLog.w("CREDENTIAL_STORAGE_FAILED field=$name ${error.javaClass.simpleName}") },
    )

    @Synchronized fun getString(prefs: SharedPreferences, name: String, default: String? = null): String? =
        if (EncryptedCredentials.isCredential(name)) store(prefs).get(name) ?: default
        else prefs.getString(name, default)

    /** Include inactive historical channels on the first settings read. Failures preserve each key. */
    @Synchronized fun migrate(prefs: SharedPreferences) {
        val credentials = store(prefs)
        prefs.all.keys.filter(EncryptedCredentials::isCredential).forEach(credentials::get)
    }

    /** Serialize saves with migration so an old plaintext read cannot overwrite a newly saved key. */
    @Synchronized fun commit(prefs: SharedPreferences, edit: SharedPreferences.Editor.() -> Unit): Boolean =
        SecretEditor(prefs.edit(), store(prefs)).apply(edit).commit()

    private class SecretEditor(private val delegate: SharedPreferences.Editor,
        private val credentials: EncryptedCredentials) : SharedPreferences.Editor {
        override fun putString(key: String, value: String?) = apply {
            if (EncryptedCredentials.isCredential(key)) {
                credentials.encoded(key, value).forEach { (name, sealed) -> delegate.putString(name, sealed) }
            } else delegate.putString(key, value)
        }
        override fun remove(key: String) = apply {
            delegate.remove(key)
            if (EncryptedCredentials.isCredential(key)) delegate.remove(EncryptedCredentials.encryptedName(key))
        }
        override fun putStringSet(key: String, values: MutableSet<String>?) = apply { delegate.putStringSet(key, values) }
        override fun putInt(key: String, value: Int) = apply { delegate.putInt(key, value) }
        override fun putLong(key: String, value: Long) = apply { delegate.putLong(key, value) }
        override fun putFloat(key: String, value: Float) = apply { delegate.putFloat(key, value) }
        override fun putBoolean(key: String, value: Boolean) = apply { delegate.putBoolean(key, value) }
        override fun clear() = apply { delegate.clear() }
        override fun commit() = delegate.commit()
        override fun apply() = delegate.apply()
    }
}
