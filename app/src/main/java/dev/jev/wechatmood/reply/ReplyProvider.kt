package dev.jev.wechatmood.reply

/** Ordinary pay-as-you-go APIs, not Coding Plan or consumer chat subscriptions. */
enum class ReplyProvider(val id: String, val label: String, val endpoint: String,
    val consoleUrl: String, val hint: String, val referenceModels: List<String> = emptyList()) {
    // All five DeepSeek IDs occur under api.deepseek.com in 2.33.0's AnalysisThinking.canDisable.
    DEEPSEEK("deepseek", "DeepSeek", "https://api.deepseek.com/v1",
        "https://platform.deepseek.com/", "新连接默认使用 deepseek-flash。deepseek-chat 和 deepseek-reasoner 是旧版名称，可通过账户模型列表核对。",
        listOf("deepseek-flash", "deepseek-chat", "deepseek-reasoner", "deepseek-v4-pro", "deepseek-v4-flash")),
    OPENAI("openai", "OpenAI", "https://api.openai.com/v1",
        "https://platform.openai.com/api-keys", "使用 OpenAI 平台的 API Key 和 API 额度。",
        listOf("gpt-4.1-mini", "gpt-4o-mini", "gpt-5")),
    DASHSCOPE("dashscope", "阿里百炼", "https://dashscope.aliyuncs.com/compatible-mode/v1",
        "https://bailian.console.aliyun.com/", "使用阿里云百炼北京地域的 API Key。",
        listOf("qwen-plus", "qwen-flash")),
    DASHSCOPE_INTL("dashscope_intl", "阿里百炼（国际）", "https://dashscope-intl.aliyuncs.com/compatible-mode/v1",
        "https://bailian.console.alibabacloud.com/", "使用阿里云百炼新加坡地域的 API Key。",
        listOf("qwen-plus", "qwen-flash")),
    DOUBAO("doubao", "火山方舟", "https://ark.cn-beijing.volces.com/api/v3",
        "https://console.volcengine.com/ark", "使用火山方舟 API Key。也可手动填写已开通的模型 ID 或 ep- 开头的推理接入点。",
        listOf("doubao-seed-2-1-pro-260628", "doubao-seed-2-1-lite-260915")),
    XIAOMI("xiaomi", "小米 MiMo", "https://api.xiaomimimo.com/v1",
        "https://platform.xiaomimimo.com/", "使用小米 MiMo 开放平台的 API Key。",
        listOf("mimo-v2.5", "mimo-v2.5-pro")),
    GLM("glm", "智谱", "https://open.bigmodel.cn/api/paas/v4",
        "https://bigmodel.cn/usercenter/proj-mgmt/apikeys", "使用智谱开放平台按量调用的 API Key。",
        listOf("glm-5.2", "glm-5.3", "glm-5.3-flash", "glm-4.7-flash")),
    ZAI("zai", "Z.AI", "https://api.z.ai/api/paas/v4",
        "https://z.ai/manage-apikey/apikey-list", "使用 Z.AI 国际平台的 API Key。",
        listOf("glm-5.2", "glm-4.7-flash")),
    KIMI("kimi", "Moonshot", "https://api.moonshot.cn/v1",
        "https://platform.kimi.com/console/api-keys", "使用 Kimi 开放平台的 API Key。",
        listOf("kimi-k2.5")),
    KIMI_INTL("kimi_intl", "Moonshot（国际）", "https://api.moonshot.ai/v1",
        "https://platform.moonshot.ai/console/api-keys", "使用 Moonshot 国际平台的 API Key。",
        listOf("kimi-k2.5")),
    ANTHROPIC("anthropic", "Anthropic", "https://api.anthropic.com/v1",
        "https://platform.claude.com/settings/keys", "使用 Claude 开放平台的 API Key。",
        listOf("claude-sonnet-4-6", "claude-haiku-4-5")),
    GEMINI("gemini", "Gemini", "https://generativelanguage.googleapis.com/v1beta/openai",
        "https://aistudio.google.com/apikey", "使用 Google AI Studio 的 Gemini API Key。",
        listOf("gemini-3.1-flash-lite", "gemini-2.5-flash")),
    OPENROUTER("openrouter", "OpenRouter", "https://openrouter.ai/api/v1",
        "https://openrouter.ai/settings/keys", "使用 OpenRouter 的 API Key。",
        listOf("openai/gpt-4.1-mini")),
    VERCEL("vercel", "Vercel AI Gateway", "https://ai-gateway.vercel.sh/v1",
        "https://vercel.com/ai-gateway", "使用 Vercel AI Gateway 的 API Key。",
        listOf("openai/gpt-4.1-mini")),
    CUSTOM("custom", "自定义 · OpenAI 兼容", "", "",
        "填写服务商的 Base URL 或完整 Chat Completions 地址。模型列表按同一路径下的 /models 获取。");

    internal val chatEndpoint by lazy { ReplySettings.fromInput(endpoint, "", "").endpoint }

    companion object {
        fun resolve(id: String?, endpoint: String): ReplyProvider {
            if (id == CUSTOM.id) return CUSTOM
            val normalized = runCatching { ReplySettings.fromInput(endpoint, "", "").endpoint }.getOrNull()
            return entries.firstOrNull { provider -> provider != CUSTOM &&
                (normalized == provider.chatEndpoint ||
                    provider == DEEPSEEK && normalized == "https://api.deepseek.com/chat/completions")
            } ?: CUSTOM
        }
    }
}

object ReplyProfiles {
    const val KEY_PROVIDER = "reply_provider"
    const val KEY_PRESET_SELECTED = "reply_preset_selected"
    private fun key(provider: ReplyProvider, field: String) = "reply_profile_${provider.id}_$field"

    fun load(provider: ReplyProvider, read: (String) -> String?): ReplySettings {
        val activeEndpoint = read(ReplySettings.KEY_ENDPOINT).orEmpty()
        val active = ReplyProvider.resolve(read(KEY_PROVIDER), activeEndpoint)
        val legacy = read(key(provider, "key")) == null && provider == active
        val endpoint = if (legacy) activeEndpoint else read(key(provider, "endpoint")).orEmpty()
        val apiKey = read(if (legacy) ReplySettings.KEY_API_KEY else key(provider, "key")).orEmpty()
        val model = read(if (legacy) ReplySettings.KEY_MODEL else key(provider, "model")).orEmpty()
        return ReplySettings.fromStoredInput(endpoint.ifBlank { provider.endpoint }, apiKey, model,
            ReplySettings.readEffort(read))
    }

    /** Only the selected profile is published to WeChat; all other keys stay in app preferences. */
    fun valuesToSave(provider: ReplyProvider, settings: ReplySettings, read: (String) -> String?): Map<String, String> {
        val updates = linkedMapOf<String, String>()
        val previousEndpoint = read(ReplySettings.KEY_ENDPOINT).orEmpty()
        val previous = ReplyProvider.resolve(read(KEY_PROVIDER), previousEndpoint)
        if (read(key(previous, "key")) == null) {
            updates[key(previous, "endpoint")] = previousEndpoint
            updates[key(previous, "key")] = read(ReplySettings.KEY_API_KEY).orEmpty()
            updates[key(previous, "model")] = read(ReplySettings.KEY_MODEL).orEmpty()
        }
        updates.putAll(mapOf(KEY_PROVIDER to provider.id,
            ReplySettings.KEY_ENDPOINT to settings.endpoint, ReplySettings.KEY_API_KEY to settings.apiKey,
            ReplySettings.KEY_MODEL to settings.model, key(provider, "endpoint") to settings.endpoint,
            key(provider, "key") to settings.apiKey, key(provider, "model") to settings.model))
        ReplySettings.saveEffort(settings.effort) { key, value -> updates[key] = value }
        return updates
    }
}
