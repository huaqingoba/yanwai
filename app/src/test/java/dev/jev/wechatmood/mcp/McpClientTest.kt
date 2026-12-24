package dev.jev.wechatmood.mcp

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class McpClientTest {
    @Test fun initializeSendsNotificationAndReusesSessionForListAndCall() = withServer({ body, headers ->
        val request = JSONObject(body)
        methods += request.optString("method")
        sessions += headers["Mcp-Session-Id"]
        when (request.optString("method")) {
            "initialize" -> json(JSONObject().put("jsonrpc", "2.0").put("id", request.getInt("id"))
                .put("result", JSONObject().put("protocolVersion", McpClient.PROTOCOL_VERSION)), "session-a")
            "notifications/initialized" -> empty()
            "tools/list" -> json(JSONObject().put("jsonrpc", "2.0").put("id", request.getInt("id"))
                .put("result", JSONObject().put("tools", org.json.JSONArray().put(JSONObject()
                    .put("name", "echo").put("description", "Echo text")
                    .put("inputSchema", JSONObject().put("type", "object"))))))
            "tools/call" -> json(JSONObject().put("jsonrpc", "2.0").put("id", request.getInt("id"))
                .put("result", JSONObject().put("content", org.json.JSONArray().put(JSONObject()
                    .put("type", "text").put("text", "done")))))
            else -> LocalMcpHttpServer.Response(404, "", "", null)
        }
    }) { local ->
        val target = McpServer("test", "Test", local.url())
        val client = McpClient()

        val listed = client.listTools(target) as McpResult.Success
        assertEquals("echo", listed.value.single().name)
        val called = client.callTool(target, "echo", "{\"text\":\"hi\"}") as McpResult.Success

        assertEquals(listOf("initialize", "notifications/initialized", "tools/list", "tools/call"), methods)
        assertEquals(listOf(null, "session-a", "session-a", "session-a"), sessions)
        assertEquals(listOf("done"), called.value.content)
    }

    @Test fun sseResponsesAreParsedAndBearerHeaderIsSent() = withServer({ body, headers ->
        val request = JSONObject(body)
        authorization += headers["Authorization"]
        when (request.optString("method")) {
            "initialize" -> sse(JSONObject().put("jsonrpc", "2.0").put("id", request.getInt("id"))
                .put("result", JSONObject().put("protocolVersion", McpClient.PROTOCOL_VERSION)))
            "notifications/initialized" -> empty()
            "tools/list" -> sse(
                JSONObject().put("jsonrpc", "2.0").put("method", "notifications/progress"),
                JSONObject().put("jsonrpc", "2.0").put("id", request.getInt("id"))
                    .put("result", JSONObject().put("tools", org.json.JSONArray().put(JSONObject()
                        .put("name", "search").put("inputSchema", JSONObject().put("type", "object"))))))
            else -> LocalMcpHttpServer.Response(404, "", "", null)
        }
    }) { local ->
        val target = McpServer("test", "Test", local.url(), McpTransport.SSE, "secret-token")
        val result = McpClient().listTools(target) as McpResult.Success
        assertEquals("search", result.value.single().name)
        assertTrue(authorization.all { it == "Bearer secret-token" })
    }

    @Test fun timeoutAndJsonRpcErrorsReturnStructuredFailures() {
        withServer({ _, _ ->
            Thread.sleep(300)
            json(JSONObject().put("jsonrpc", "2.0").put("id", 1).put("result", JSONObject()))
        }) { local ->
            val result = McpClient(timeoutMs = 75).initialize(McpServer("test", "Test", local.url())) as McpResult.Failure
            assertEquals("timeout", result.code)
        }
        withServer({ body, _ ->
            val request = JSONObject(body)
            json(JSONObject().put("jsonrpc", "2.0").put("id", request.opt("id"))
                .put("error", JSONObject().put("code", -32001).put("message", "denied")))
        }) { local ->
            val result = McpClient().initialize(McpServer("test", "Test", local.url())) as McpResult.Failure
            assertEquals("-32001", result.code)
            assertEquals("denied", result.message)
        }
    }

    @Test fun mismatchedJsonRpcResponseIdIsRejected() = withServer({ body, _ ->
        val request = JSONObject(body)
        json(JSONObject().put("jsonrpc", "2.0").put("id", request.getInt("id") + 1)
            .put("result", JSONObject().put("protocolVersion", McpClient.PROTOCOL_VERSION)))
    }) { local ->
        val result = McpClient().initialize(McpServer("test", "Test", local.url())) as McpResult.Failure
        assertEquals("invalid_response", result.code)
    }

    @Test fun changingBearerTokenStartsANewMcpSession() {
        val sessionsSeen = CopyOnWriteArrayList<String?>()
        withServer({ body, headers ->
            val request = JSONObject(body)
            val token = headers["Authorization"].orEmpty().removePrefix("Bearer ")
            sessionsSeen += headers["Mcp-Session-Id"]
            when (request.optString("method")) {
                "initialize" -> json(JSONObject().put("jsonrpc", "2.0").put("id", request.getInt("id"))
                    .put("result", JSONObject().put("protocolVersion", McpClient.PROTOCOL_VERSION)), "session-$token")
                "notifications/initialized" -> empty()
                "tools/list" -> json(JSONObject().put("jsonrpc", "2.0").put("id", request.getInt("id"))
                    .put("result", JSONObject().put("tools", org.json.JSONArray())))
                else -> LocalMcpHttpServer.Response(404, "", "", null)
            }
        }) { local ->
            val client = McpClient()
            val base = McpServer("same", "Same", local.url())

            assertTrue(client.listTools(base.copy(bearerToken = "token-a")) is McpResult.Success)
            assertTrue(client.listTools(base.copy(bearerToken = "token-b")) is McpResult.Success)

            assertEquals(listOf(null, "session-token-a", "session-token-a", null,
                "session-token-b", "session-token-b"), sessionsSeen)
        }
    }

    @Test fun initializationFailureDoesNotExposeBearerToken() = withServer({ body, _ ->
        val request = JSONObject(body)
        json(JSONObject().put("jsonrpc", "2.0").put("id", request.opt("id"))
            .put("error", JSONObject().put("code", 401).put("message", "bad private-token")))
    }) { local ->
        val result = McpClient().initialize(McpServer("test", "Test", local.url(), bearerToken = "private-token")) as McpResult.Failure
        assertFalse(result.message.contains("private-token"))
    }

    @Test fun registryDisambiguatesNormalizedToolNamesAcrossServers() {
        val listed = AtomicInteger()
        withServer({ body, _ ->
            val request = JSONObject(body)
            when (request.optString("method")) {
                "initialize" -> json(JSONObject().put("jsonrpc", "2.0").put("id", request.getInt("id"))
                    .put("result", JSONObject().put("protocolVersion", McpClient.PROTOCOL_VERSION)))
                "notifications/initialized" -> empty()
                "tools/list" -> {
                    val remoteName = if (listed.getAndIncrement() == 0) "x__y" else "y"
                    json(JSONObject().put("jsonrpc", "2.0").put("id", request.getInt("id"))
                        .put("result", JSONObject().put("tools", org.json.JSONArray().put(JSONObject()
                            .put("name", remoteName).put("inputSchema", JSONObject().put("type", "object"))))))
                }
                "tools/call" -> json(JSONObject().put("jsonrpc", "2.0").put("id", request.getInt("id"))
                    .put("result", JSONObject().put("content", org.json.JSONArray().put(JSONObject()
                        .put("type", "text").put("text", request.getJSONObject("params").getString("name"))))))
                else -> LocalMcpHttpServer.Response(404, "", "", null)
            }
        }) { local ->
            val first = McpServer("alpha", "Alpha", local.url())
            val second = McpServer("alpha__x", "Alpha X", local.url())
            val registry = McpToolRegistry(McpClient(), { listOf(first, second) })

            val tools = registry.refresh()

            assertEquals(2, tools.size)
            assertEquals(2, tools.map { it.name }.toSet().size)
            assertEquals("y", registry.call(tools[1].name, "{}"))
        }
    }

    private val methods = CopyOnWriteArrayList<String>()
    private val sessions = CopyOnWriteArrayList<String?>()
    private val authorization = CopyOnWriteArrayList<String?>()

    private fun withServer(handler: LocalMcpHttpServer.Handler, block: (LocalMcpHttpServer) -> Unit) {
        LocalMcpHttpServer(handler).use(block)
    }

    private fun json(body: JSONObject, session: String? = null) =
        LocalMcpHttpServer.Response(200, "application/json", body.toString(), session)

    private fun sse(vararg bodies: JSONObject) = LocalMcpHttpServer.Response(200, "text/event-stream",
        bodies.joinToString("\n\n") { body ->
            val text = body.toString()
            val split = text.indexOf(',').takeIf { it > 0 } ?: text.length
            "event: message\ndata: ${text.substring(0, split)}\ndata: ${text.substring(split)}"
        } + "\n\n", null)

    private fun empty() = LocalMcpHttpServer.Response(202, "", "", null)
}
