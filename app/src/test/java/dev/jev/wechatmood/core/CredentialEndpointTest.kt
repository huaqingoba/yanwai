package dev.jev.wechatmood.core

import dev.jev.wechatmood.reply.ReplyHttpClient
import dev.jev.wechatmood.reply.ReplyModelsClient
import dev.jev.wechatmood.reply.ReplySettings
import dev.jev.wechatmood.analysis.JevHttpClient
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CredentialEndpointTest {
    @Test fun publicHttpIsRejectedForJevAndBothLlmForms() {
        for (host in listOf("example.org", "8.8.8.8", "172.15.0.1", "172.32.0.1", "192.169.1.2", "100.64.0.1",
            "localhost.evil.example", "192.168.1.2.evil.example", "[2001:4860:4860::8888]")) {
            val address = "http://$host/v1"
            val jev = assertThrows(address, IllegalArgumentException::class.java) { ApiSettings.fromInput(address, "secret", "custom") }
            val llm = assertThrows(address, IllegalArgumentException::class.java) { ReplySettings.fromInput(address, "secret", "model") }
            assertEquals("公网地址请用 HTTPS", jev.message)
            assertEquals(jev.message, llm.message)
        }
    }

    @Test fun loopbackAndPrivateLiteralHttpEndpointsAreAllowed() {
        for (host in listOf("localhost", "localhost.", "127.0.0.1", "127.2.3.4", "10.0.0.1", "172.16.0.1",
            "172.31.255.255", "192.168.1.2", "169.254.1.2", "[::1]", "[fc00::1]", "[fd12::1]", "[fe80::1]")) {
            assertTrue(ApiSettings.fromInput("http://$host:8080/jev", "secret", "custom").isConfigured)
            assertTrue(ReplySettings.fromInput("http://$host:8080/v1", "secret", "model").isConfigured)
        }
    }

    @Test fun httpsPublicEndpointsRemainAllowed() {
        assertTrue(ApiSettings.fromInput("https://example.org/jev", "secret", "custom").isConfigured)
        assertTrue(ReplySettings.fromInput("https://8.8.8.8/v1", "secret", "model").isConfigured)
    }

    @Test fun legacyPublicHttpProfileCannotCreateChatOrModelListCall() = runBlocking {
        var calls = 0
        val factory = Call.Factory { calls++; error("A rejected endpoint must never reach the network") }
        val legacy = ReplySettings.fromStoredInput("http://example.org/v1", "secret", "model")
        val chatError = runCatching {
            ReplyHttpClient(factory, { _, _ -> }, sessionCache = null).request(legacy, JSONObject()) { it }
        }.exceptionOrNull()
        val modelsError = runCatching { ReplyModelsClient(factory).list(legacy) }.exceptionOrNull()
        assertEquals("公网地址请用 HTTPS", chatError?.message)
        assertEquals(chatError?.message, modelsError?.message)
        assertEquals(0, calls)
    }

    @Test fun legacyJevHttpProfileCannotCreateSyncOrAsyncCall() = runBlocking {
        var calls = 0
        val factory = Call.Factory { calls++; error("A rejected endpoint must never reach the network") }
        val legacy = ApiSettings.fromStoredInput("http://example.org/jev", "secret", "custom")
        val client = JevHttpClient(factory)
        val sync = runCatching { client.exchange(JSONObject(), legacy) }.exceptionOrNull()
        val async = runCatching { client.exchangeSuspending(JSONObject(), legacy) }.exceptionOrNull()
        assertEquals("公网地址请用 HTTPS", sync?.message)
        assertEquals(sync?.message, async?.message)
        assertEquals(0, calls)
    }
}
