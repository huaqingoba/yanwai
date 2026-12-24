package dev.jev.wechatmood.mcp

import org.json.JSONObject

data class McpTool(
    val name: String,
    val description: String,
    val server: McpServer,
    val remoteName: String,
    val inputSchema: JSONObject,
)

class McpToolRegistry(
    private val client: McpClient,
    private val servers: () -> List<McpServer>,
    private val resultLimit: Int = DEFAULT_RESULT_LIMIT,
) {
    @Volatile private var registered = emptyList<McpTool>()
    @Volatile var lastErrors: List<String> = emptyList()
        private set

    val tools: List<McpTool> get() = registered

    fun refresh(): List<McpTool> {
        val next = mutableListOf<McpTool>()
        val errors = mutableListOf<String>()
        val names = HashSet<String>()
        servers().filter(McpServer::enabled).forEach { server ->
            when (val result = client.listTools(server)) {
                is McpResult.Success -> {
                    result.value.forEachIndexed { index, remote ->
                        val suffix = remote.name.replace(Regex("[^A-Za-z0-9_-]"), "_").take(36).ifBlank { "tool" }
                        val baseName = "${server.id.take(20)}__$suffix".take(64)
                        var name = baseName
                        var disambiguator = index
                        while (!names.add(name)) {
                            val marker = "_${disambiguator++}"
                            name = "${baseName.take(64 - marker.length)}$marker"
                        }
                        next += McpTool(name, remote.description, server, remote.name, remote.inputSchema)
                    }
                }
                is McpResult.Failure -> errors += "${server.name}: ${result.message}"
            }
        }
        registered = next
        lastErrors = errors
        return next
    }

    fun call(name: String, argsJson: String): String {
        val tool = registered.firstOrNull { it.name == name }
            ?: return "MCP 工具不可用，请刷新服务列表后重试"
        return when (val result = client.callTool(tool.server, tool.remoteName, argsJson)) {
            is McpResult.Failure -> "MCP 工具调用失败：${result.message}"
            is McpResult.Success -> buildString {
                if (result.value.isError) append("MCP 工具报告错误：")
                append(result.value.content.joinToString("\n"))
                if (result.value.content.isEmpty()) append(result.value.raw.toString())
            }.take(resultLimit)
        }
    }

    companion object { const val DEFAULT_RESULT_LIMIT = 8_000 }
}
