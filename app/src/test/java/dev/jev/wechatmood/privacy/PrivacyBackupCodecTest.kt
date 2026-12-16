package dev.jev.wechatmood.privacy

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PrivacyBackupCodecTest {
    private fun profile(key: String = "book." + "a".repeat(64)) =
        JSONArray().put(JSONObject().put("key", key).put("data", JSONObject().put("book", "{}")))

    @Test fun defaultBackupIsRedactedAndRoundTrips() {
        val raw = PrivacyBackupCodec.encode(
            settings = JSONObject().put("api_model", "model"),
            profiles = profile(),
        )
        val decoded = PrivacyBackupCodec.decode(raw)
        assertEquals(1, decoded.preview.sections[PrivacyBackupCodec.Section.PROFILES])
        assertTrue(decoded.credentials.isEmpty())
    }

    @Test fun encryptedCredentialsNeedPasswordAndRoundTrip() {
        val raw = PrivacyBackupCodec.encode(credentials = mapOf("api_key" to "secret-key"), password = "correct horse")
        assertFalse(raw.contains("secret-key"))
        assertTrue(PrivacyBackupCodec.inspect(raw).encryptedCredentials)
        assertTrue(PrivacyBackupCodec.decode(raw).credentials.isEmpty())
        assertEquals("secret-key", PrivacyBackupCodec.decode(raw, "correct horse", includeCredentials = true).credentials["api_key"])
        try {
            PrivacyBackupCodec.decode(raw, "wrong password", includeCredentials = true)
            throw AssertionError("wrong password accepted")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    @Test fun malformedPathsAndReportPairsAreRejected() {
        val path = JSONArray().put(JSONObject().put("key", "book../escape").put("data", JSONObject()))
        try {
            PrivacyBackupCodec.encode(profiles = path)
            throw AssertionError("path traversal accepted")
        } catch (_: IllegalArgumentException) {
            // expected
        }
        val report = JSONArray().put(JSONObject().put("talker_hash", "b".repeat(64)).put("created_at", 7)
            .put("json", JSONObject().put("schema_version", 1).put("created_at", 8).toString()))
        try {
            PrivacyBackupCodec.inspect(PrivacyBackupCodec.encode(reports = report))
            throw AssertionError("mismatched report accepted")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }
}
