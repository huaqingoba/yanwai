package dev.jev.wechatmood.mcp

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI

enum class McpTransport { HTTP, SSE }

data class McpServer(
    val id: String,
    val name: String,
    val url: String,
    val transport: McpTransport = McpTransport.HTTP,
    val bearerToken: String = "",
    val enabled: Boolean = true,
) {
    override fun toString() = "McpServer(id=$id, name=$name, url=$url, transport=$transport, bearerToken=<redacted>, enabled=$enabled)"
}

object McpConfig {
    const val KEY_SERVERS = "mcp_servers_json"
    const val CONFIG_EXTRA = "config_json"
    const val METHOD_PUT = "mcp_config_put"
    const val TOKEN_PREFIX = "mcp_token_"

    fun tokenKey(id: String) = TOKEN_PREFIX + id

    fun encode(servers: List<McpServer>, includeTokens: Boolean = true): String {
        require(servers.size <= 20) { "最多配置 20 个 MCP 服务" }
        val ids = HashSet<String>()
        val values = JSONArray()
        servers.forEach { server ->
            validate(server)
            require(ids.add(server.id)) { "MCP 服务 ID 重复" }
            values.put(JSONObject()
                .put("id", server.id)
                .put("name", server.name)
                .put("url", server.url)
                .put("transport", server.transport.name)
                .put("enabled", server.enabled)
                .apply { if (includeTokens) put("bearerToken", server.bearerToken) })
        }
        return values.toString()
    }

    fun decode(raw: String?): List<McpServer> {
        if (raw.isNullOrBlank()) return emptyList()
        val values = try { JSONArray(raw) } catch (_: Exception) { throw IllegalArgumentException("MCP 配置格式无效") }
        require(values.length() <= 20) { "最多配置 20 个 MCP 服务" }
        val ids = HashSet<String>()
        return (0 until values.length()).map { index ->
            val item = values.optJSONObject(index) ?: throw IllegalArgumentException("MCP 服务配置无效")
            val server = try {
                McpServer(
                    id = item.getString("id"),
                    name = item.getString("name"),
                    url = item.getString("url"),
                    transport = McpTransport.valueOf(item.optString("transport", McpTransport.HTTP.name)),
                    bearerToken = item.optString("bearerToken"),
                    enabled = item.optBoolean("enabled", true),
                )
            } catch (_: Exception) { throw IllegalArgumentException("MCP 服务配置无效") }
            validate(server)
            require(ids.add(server.id)) { "MCP 服务 ID 重复" }
            server
        }
    }

    private fun validate(server: McpServer) {
        require(server.id.matches(Regex("[A-Za-z0-9_-]{1,64}"))) { "MCP 服务 ID 无效" }
        require(server.name.isNotBlank() && server.name.length <= 100) { "MCP 服务名称无效" }
        require(server.url.length <= 2048) { "MCP 服务地址过长" }
        val uri = runCatching { URI(server.url) }.getOrNull()
        require(uri != null && uri.scheme in setOf("http", "https") && !uri.host.isNullOrBlank() &&
            uri.userInfo == null && uri.fragment == null) { "MCP 服务地址必须是有效的 HTTP/HTTPS 地址" }
        require(server.bearerToken.length <= 4096 && server.bearerToken.none { it == '\r' || it == '\n' }) {
            "MCP Token 无效"
        }
    }
}
