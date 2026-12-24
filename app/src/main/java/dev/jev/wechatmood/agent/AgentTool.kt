package dev.jev.wechatmood.agent

import org.json.JSONObject

data class AgentTool(
    val name: String,
    val description: String,
    val jsonSchema: JSONObject,
    val execute: suspend (argsJson: String) -> String,
) {
    fun openAiDefinition() = JSONObject()
        .put("type", "function")
        .put("function", JSONObject()
            .put("name", name)
            .put("description", description)
            .put("parameters", jsonSchema))
}
