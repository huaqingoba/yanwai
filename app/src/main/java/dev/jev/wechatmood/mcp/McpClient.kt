package dev.jev.wechatmood.mcp

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

sealed interface McpResult<out T> {
    data class Success<T>(val value: T) : McpResult<T>
    data class Failure(val code: String, val message: String, val httpStatus: Int? = null) : McpResult<Nothing>
}

data class McpRemoteTool(val name: String, val description: String, val inputSchema: JSONObject)
data class McpToolResponse(val content: List<String>, val isError: Boolean, val raw: JSONObject)

class McpClient(
    private val timeoutMs: Int = DEFAULT_TIMEOUT_MS,
    private val connectionFactory: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
) {
    private class SessionState(val bearerToken: String, val sessionId: String?)

    private val sessions = ConcurrentHashMap<String, SessionState>()
    private val locks = ConcurrentHashMap<String, Any>()
    private val requestIds = AtomicInteger(0)

    init { require(timeoutMs in 50..20_000) }

    fun initialize(server: McpServer): McpResult<Unit> {
        val key = sessionKey(server)
        return synchronized(locks.getOrPut(key) { Any() }) {
            if (sessions[key]?.bearerToken == server.bearerToken) return@synchronized McpResult.Success(Unit)
            val response = post(server, JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", requestIds.incrementAndGet())
                .put("method", "initialize")
                .put("params", JSONObject()
                    .put("protocolVersion", PROTOCOL_VERSION)
                    .put("capabilities", JSONObject())
                    .put("clientInfo", JSONObject().put("name", "Yanwai").put("version", "1"))), true)
            if (response is McpResult.Failure) return@synchronized response
            response as McpResult.Success
            sessions[key] = SessionState(server.bearerToken, response.value.sessionId)
            val initialized = post(server, JSONObject()
                .put("jsonrpc", "2.0")
                .put("method", "notifications/initialized"), false)
            if (initialized is McpResult.Failure) {
                sessions.remove(key)
                initialized
            } else McpResult.Success(Unit)
        }
    }

    fun listTools(server: McpServer): McpResult<List<McpRemoteTool>> {
        val initialized = initialize(server)
        if (initialized is McpResult.Failure) return initialized
        val response = post(server, JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", requestIds.incrementAndGet())
            .put("method", "tools/list")
            .put("params", JSONObject()), true)
        if (response is McpResult.Failure) return response
        val root = (response as McpResult.Success).value.body ?: return failure("empty_response", "MCP 服务未返回工具列表")
        val tools = root.optJSONObject("result")?.optJSONArray("tools")
            ?: return failure("invalid_response", "MCP 服务返回的工具列表格式无效")
        return runCatching {
            McpResult.Success((0 until tools.length()).map { index ->
                val item = tools.getJSONObject(index)
                val name = item.getString("name").take(128)
                require(name.isNotBlank())
                McpRemoteTool(name, item.optString("description").take(2000),
                    item.optJSONObject("inputSchema") ?: JSONObject().put("type", "object"))
            })
        }.getOrElse { failure("invalid_response", "MCP 服务返回的工具定义无效") }
    }

    fun callTool(server: McpServer, name: String, argumentsJson: String): McpResult<McpToolResponse> {
        val arguments = runCatching { JSONObject(argumentsJson) }.getOrElse {
            return failure("invalid_arguments", "工具参数不是有效的 JSON 对象")
        }
        val initialized = initialize(server)
        if (initialized is McpResult.Failure) return initialized
        val response = post(server, JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", requestIds.incrementAndGet())
            .put("method", "tools/call")
            .put("params", JSONObject().put("name", name).put("arguments", arguments)), true)
        if (response is McpResult.Failure) return response
        val root = (response as McpResult.Success).value.body ?: return failure("empty_response", "MCP 工具没有返回结果")
        val result = root.optJSONObject("result") ?: return failure("invalid_response", "MCP 工具结果格式无效")
        val content = result.optJSONArray("content") ?: JSONArray()
        val text = (0 until content.length()).mapNotNull { index ->
            content.optJSONObject(index)?.takeIf { it.optString("type") == "text" }?.optString("text")
        }
        return McpResult.Success(McpToolResponse(text, result.optBoolean("isError", false), result))
    }

    private data class Response(val body: JSONObject?, val sessionId: String?)

    private fun post(server: McpServer, payload: JSONObject, requireBody: Boolean): McpResult<Response> {
        var connection: HttpURLConnection? = null
        return try {
            connection = connectionFactory(URL(server.url))
            connection.requestMethod = "POST"
            connection.connectTimeout = timeoutMs
            connection.readTimeout = timeoutMs
            connection.instanceFollowRedirects = false
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setRequestProperty("Accept", if (server.transport == McpTransport.SSE)
                "text/event-stream, application/json" else "application/json, text/event-stream")
            if (server.bearerToken.isNotBlank()) connection.setRequestProperty("Authorization", "Bearer ${server.bearerToken}")
            sessions[sessionKey(server)]?.takeIf { it.bearerToken == server.bearerToken }?.sessionId
                ?.let { connection.setRequestProperty(SESSION_HEADER, it) }
            connection.outputStream.use { it.write(payload.toString().toByteArray(StandardCharsets.UTF_8)) }
            val status = connection.responseCode
            val sessionId = connection.getHeaderField(SESSION_HEADER)
            val input = if (status in 200..299) connection.inputStream else connection.errorStream
            val requestId = payload.opt("id")
            val body = input?.use { readBody(it, connection.contentType, requestId) }
            if (status !in 200..299) {
                val rpcError = body?.optJSONObject("error")
                if (rpcError != null) return failure(rpcError.opt("code")?.toString() ?: "rpc_error",
                    safeMessage(server, rpcError.optString("message", "MCP 请求失败")), status)
                return failure("http_error", "MCP 服务返回 HTTP $status", status)
            }
            if (requestId != null && body != null && (body.optString("jsonrpc") != "2.0" ||
                    body.opt("id")?.toString() != requestId.toString())) {
                return failure("invalid_response", "MCP 服务返回了不匹配的 JSON-RPC 响应", status)
            }
            val error = body?.optJSONObject("error")
            if (error != null) return failure(error.opt("code")?.toString() ?: "rpc_error",
                safeMessage(server, error.optString("message", "MCP 请求失败")), status)
            if (requireBody && body == null) return failure("empty_response", "MCP 服务返回空响应", status)
            McpResult.Success(Response(body, sessionId))
        } catch (error: Exception) {
            failure(if (error is java.net.SocketTimeoutException) "timeout" else "network_error",
                if (error is java.net.SocketTimeoutException) "MCP 请求超时" else "MCP 服务连接失败：${error.javaClass.simpleName}")
        } finally {
            connection?.disconnect()
        }
    }

    private fun readBody(input: InputStream, contentType: String?, expectedId: Any?): JSONObject? {
        if (contentType.orEmpty().contains("text/event-stream", ignoreCase = true)) return readSse(input, expectedId)
        val text = readLimited(input, MAX_RESPONSE_CHARS)
        return text.takeIf(String::isNotBlank)?.let(::JSONObject)
    }

    private fun readSse(input: InputStream, expectedId: Any?): JSONObject? {
        val reader = BufferedReader(InputStreamReader(input, StandardCharsets.UTF_8))
        val data = StringBuilder()
        var consumed = 0
        fun parseEvent(): JSONObject? {
            val text = data.toString().trim()
            data.setLength(0)
            if (text.isBlank() || text == "[DONE]") return null
            return runCatching { JSONObject(text) }.getOrNull()
        }
        while (true) {
            val line = reader.readLine() ?: break
            consumed += line.length
            if (consumed > MAX_RESPONSE_CHARS) throw IllegalStateException("MCP 响应过大")
            when {
                line.isEmpty() -> {
                    val event = parseEvent()
                    if (event != null && (expectedId == null || event.opt("id")?.toString() == expectedId.toString()))
                        return event
                }
                line.startsWith("data:") -> {
                    if (data.isNotEmpty()) data.append('\n')
                    data.append(line.substring(5).trimStart())
                }
            }
        }
        return parseEvent()?.takeIf { expectedId == null || it.opt("id")?.toString() == expectedId.toString() }
    }

    private fun readLimited(input: InputStream, limit: Int): String {
        val reader = BufferedReader(InputStreamReader(input, StandardCharsets.UTF_8))
        val output = StringBuilder()
        val buffer = CharArray(4096)
        while (true) {
            val count = reader.read(buffer)
            if (count < 0) break
            if (output.length + count > limit) throw IllegalStateException("MCP 响应过大")
            output.append(buffer, 0, count)
        }
        return output.toString()
    }

    private fun sessionKey(server: McpServer) = "${server.id}:${server.url}"
    private fun safeMessage(server: McpServer, message: String): String {
        val redacted = if (server.bearerToken.isBlank()) message else message.replace(server.bearerToken, "[redacted]")
        return redacted.take(1000).ifBlank { "MCP 请求失败" }
    }
    private fun failure(code: String, message: String, status: Int? = null): McpResult.Failure =
        McpResult.Failure(code, message, status)

    companion object {
        const val DEFAULT_TIMEOUT_MS = 15_000
        const val SESSION_HEADER = "Mcp-Session-Id"
        const val PROTOCOL_VERSION = "2025-03-26"
        private const val MAX_RESPONSE_CHARS = 1_000_000
    }
}
