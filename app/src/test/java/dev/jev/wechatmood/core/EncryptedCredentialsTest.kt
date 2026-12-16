package dev.jev.wechatmood.core

import dev.jev.wechatmood.reply.ReplyProfiles
import dev.jev.wechatmood.reply.ReplyProvider
import dev.jev.wechatmood.reply.ReplySettings
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64
import javax.crypto.KeyGenerator

class EncryptedCredentialsTest {
    private class Fixture {
        val values = mutableMapOf<String, String>()
        val errors = mutableListOf<String>()
        var writes = 0
        var allowCommit = true
        var allowSeal = true
        var allowUnseal = true
        private val cipher = AesGcmCipher(KeyGenerator.getInstance("AES").apply { init(256) }.generateKey().let { key -> { key } })
        fun commit(updates: Map<String, String?>): Boolean {
            writes++
            if (!allowCommit) return false
            updates.forEach { (name, value) -> if (value == null) values.remove(name) else values[name] = value }
            return true
        }
        val store = EncryptedCredentials(values::get, ::commit,
            { check(allowSeal); cipher.seal(it.toByteArray(Charsets.UTF_8)) },
            { check(allowUnseal); cipher.unseal(it).toString(Charsets.UTF_8) },
            failure = { name, error -> errors += "$name:${error.javaClass.simpleName}" })
    }

    @Test fun encryptedKeyRoundTripsWithoutPlaintext() {
        val f = Fixture()
        val secret = "sk-secret-value-12345678"
        f.commit(f.store.encoded("api_key", secret))
        assertEquals(secret, f.store.get("api_key"))
        assertFalse(f.values.containsKey("api_key"))
        val bytes = Base64.getDecoder().decode(f.values.getValue(EncryptedCredentials.encryptedName("api_key")))
        assertFalse(bytes.toString(Charsets.UTF_8).contains(secret))
    }

    @Test fun independentMemoryKeyUsesTheSameEncryptedCredentialBoundary() {
        val f = Fixture()
        val secret = "memory-only-private-key"
        assertTrue(EncryptedCredentials.isCredential("memory_api_key"))
        f.commit(f.store.encoded("memory_api_key", secret))
        assertEquals(secret, f.store.get("memory_api_key"))
        assertFalse(f.values.containsKey("memory_api_key"))
        val encrypted = f.values.getValue(EncryptedCredentials.encryptedName("memory_api_key"))
        assertFalse(Base64.getDecoder().decode(encrypted).toString(Charsets.UTF_8).contains(secret))
        assertFalse(f.values.keys.any(EncryptedCredentials::isCredential))
    }

    @Test fun migrationIsIdempotentAndDeletesPlaintextKeys() {
        val f = Fixture()
        val keys = listOf("api_key", "channel_typesafe_key", "reply_api_key", "memory_api_key", "reply_profile_openai_key",
            "intent_api_key", "intent_profile_custom_key")
        keys.forEach { f.values[it] = "secret-$it" }
        keys.forEach { assertEquals("secret-$it", f.store.get(it)) }
        val writes = f.writes
        val ciphertexts = f.values.toMap()
        repeat(4) { keys.forEach { assertEquals("secret-$it", f.store.get(it)) } }
        assertEquals(writes, f.writes)
        assertEquals(ciphertexts, f.values)
        keys.forEach { assertFalse(f.values.containsKey(it)) }
    }

    @Test fun encryptionOrCommitFailureKeepsLegacyKeyAndLogsWithoutSecret() {
        for (encryptionFailure in listOf(true, false)) {
            val f = Fixture()
            f.values["api_key"] = "private-legacy-key"
            f.allowSeal = !encryptionFailure
            f.allowCommit = encryptionFailure
            assertEquals("private-legacy-key", f.store.get("api_key"))
            assertEquals("private-legacy-key", f.values["api_key"])
            assertTrue(f.errors.isNotEmpty())
            assertFalse(f.errors.joinToString().contains("private-legacy-key"))
            f.allowSeal = true; f.allowCommit = true
            assertEquals("private-legacy-key", f.store.get("api_key"))
            assertFalse(f.values.containsKey("api_key"))
        }
    }

    @Test fun interruptedMigrationVerifiesPersistedCiphertextBeforeCleanup() {
        val f = Fixture()
        f.values["api_key"] = "legacy-key"
        val encrypted = f.store.encoded("api_key", "legacy-key").filterKeys { it != "api_key" }
        f.commit(encrypted)
        val previous = f.values[EncryptedCredentials.encryptedName("api_key")]
        f.allowUnseal = false
        assertEquals("legacy-key", f.store.get("api_key"))
        assertEquals("legacy-key", f.values["api_key"])
        f.allowUnseal = true
        assertEquals("legacy-key", f.store.get("api_key"))
        assertFalse(f.values.containsKey("api_key"))
        assertEquals(previous, f.values[EncryptedCredentials.encryptedName("api_key")])
    }

    @Test fun failedCleanupRetainsPlaintextAndRetriesWithoutReencrypting() {
        val f = Fixture()
        f.values["api_key"] = "legacy-key"
        f.commit(f.store.encoded("api_key", "legacy-key").filterKeys { it != "api_key" })
        f.allowCommit = false
        assertEquals("legacy-key", f.store.get("api_key"))
        assertEquals("legacy-key", f.values["api_key"])
        assertTrue(f.errors.isNotEmpty())
        f.allowCommit = true
        f.store.get("api_key")
        assertFalse(f.values.containsKey("api_key"))
    }

    @Test fun tamperingFailsAuthenticationAndKeepsEncryptedValue() {
        val f = Fixture()
        f.commit(f.store.encoded("api_key", "private-key"))
        val name = EncryptedCredentials.encryptedName("api_key")
        val bytes = Base64.getDecoder().decode(f.values.getValue(name))
        bytes[bytes.lastIndex] = (bytes.last().toInt() xor 1).toByte()
        val corrupted = Base64.getEncoder().encodeToString(bytes)
        f.values[name] = corrupted
        assertNull(f.store.get("api_key"))
        assertEquals(corrupted, f.values[name])
        assertTrue(f.errors.isNotEmpty())
    }

    @Test fun freshNonceMakesEqualKeysDifferentCiphertexts() {
        val f = Fixture()
        val name = EncryptedCredentials.encryptedName("api_key")
        assertNotEquals(f.store.encoded("api_key", "same-key")[name], f.store.encoded("api_key", "same-key")[name])
    }

    @Test fun encryptedProfilesSurviveSwitchAndExplicitClear() {
        val f = Fixture()
        f.values.putAll(mapOf("api_base" to ApiSettings.DEFAULT_ENDPOINT, "api_key" to "jev-old"))
        val updates = ApiProfiles.valuesToSave(ApiSettings.fromInput("", "jev-new", "openrouter"), f.store::get)
        updates.forEach { (name, value) -> f.commit(if (EncryptedCredentials.isCredential(name)) f.store.encoded(name, value) else mapOf(name to value)) }
        assertEquals("jev-old", f.store.get("channel_typesafe_key"))
        assertEquals("jev-new", f.store.get("api_key"))
        for (intent in listOf(false, true)) {
            val values = if (intent) IntentProfiles.valuesToSave(ReplyProvider.OPENAI,
                ReplySettings.fromInput(ReplyProvider.OPENAI.endpoint, "model-key", "model"), f.store::get)
            else ReplyProfiles.valuesToSave(ReplyProvider.OPENAI,
                ReplySettings.fromInput(ReplyProvider.OPENAI.endpoint, "model-key", "model"), f.store::get)
            values.forEach { (name, value) -> f.commit(if (EncryptedCredentials.isCredential(name)) f.store.encoded(name, value) else mapOf(name to value)) }
            val key = if (intent) "intent_api_key" else "reply_api_key"
            assertEquals("model-key", f.store.get(key))
            f.commit(f.store.encoded(key, ""))
            assertEquals("", f.store.get(key))
            assertFalse(f.values.containsKey(key))
        }
        assertTrue(f.values.keys.none(EncryptedCredentials::isCredential))
    }
}
