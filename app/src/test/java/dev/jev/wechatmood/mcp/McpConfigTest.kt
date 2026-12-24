package dev.jev.wechatmood.mcp

import dev.jev.wechatmood.core.EncryptedCredentials
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class McpConfigTest {
    @Test fun codecRoundTripsServersAndCanExcludeCredentialsFromMetadata() {
        val server = McpServer("local_1", "Local", "http://127.0.0.1:8080/mcp", McpTransport.SSE,
            "never-log-this", false)

        val full = McpConfig.decode(McpConfig.encode(listOf(server)))
        val metadata = McpConfig.encode(listOf(server), includeTokens = false)
        val stored = McpConfig.decode(metadata).single()

        assertEquals(server, full.single())
        assertEquals("", stored.bearerToken)
        assertFalse(metadata.contains("never-log-this"))
        assertFalse(server.toString().contains("never-log-this"))
        assertTrue(McpConfig.tokenKey(server.id).startsWith(McpConfig.TOKEN_PREFIX))
        assertTrue(EncryptedCredentials.isCredential(McpConfig.tokenKey(server.id)))
    }

    @Test fun codecRejectsInvalidUrlAndDuplicateIds() {
        val invalid = McpServer("bad", "Bad", "file:///tmp/config")
        assertTrue(runCatching { McpConfig.encode(listOf(invalid)) }.isFailure)
        val repeated = McpServer("same", "One", "https://example.org/mcp")
        assertTrue(runCatching { McpConfig.encode(listOf(repeated, repeated.copy(name = "Two"))) }.isFailure)
    }
}
