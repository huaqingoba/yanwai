package dev.jev.wechatmood.reply

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Immutable model connection and generation settings; never include credentials in toString. */
class ReplySettings private constructor(val endpoint: String, val apiKey: String, val model: String,
    val effort: ThinkingEffort = ThinkingEffort.MINIMAL, variants: Int = DEFAULT_VARIANTS,
    internal val configurationScope: String = "reply") {
    /** 1..5：每次请求要求模型给出的候选条数。1 表示沿用原来的「一轮连续短消息」自由发挥。 */
    val variants: Int = variants.coerceIn(MIN_VARIANTS, MAX_VARIANTS)
    val isConfigured get() = endpoint.isNotBlank() && model.isNotBlank() && apiKey.isNotBlank()
    /** 只换条数，地址 / Key / 模型 / 思考档位保持不变（面板改条数后由本地 prefs 覆盖）。 */
    fun withVariants(value: Int): ReplySettings {
        val normalized = variantsOf(value)
        return if (normalized == variants) this else ReplySettings(endpoint, apiKey, model, effort, normalized, configurationScope)
    }
    /** Only a digest enters cache keys/checkpoints; credentials never enter their text form. */
    internal val connectionFingerprint: String by lazy {
        dev.jev.wechatmood.core.AnalysisCacheKey.digest(configurationScope, endpoint, model, apiKey, effort.name)
    }
    internal fun withConfigurationScope(scope: String): ReplySettings =
        if (scope == configurationScope) this else ReplySettings(endpoint, apiKey, model, effort, variants, scope)
    companion object {
        const val KEY_ENDPOINT = "reply_endpoint"
        const val KEY_API_KEY = "reply_api_key"
        const val KEY_MODEL = "reply_model"
        const val KEY_CONSENT = "reply_consent"
        // Reply model only; analysis and memory keep their own independent effort keys.
        const val KEY_THINKING_EFFORT = "reply_thinking_effort"
        // Written by the in-chat panel as an Int; read back as an Int, never as a string.
        const val KEY_VARIANT_COUNT = "reply_variant_count"
        const val MIN_VARIANTS = 1
        const val MAX_VARIANTS = 5
        const val DEFAULT_VARIANTS = 3
        /** 越界或缺失一律收敛到合法区间，绝不把非法条数写进提示词。 */
        fun variantsOf(value: Int?): Int = (value ?: DEFAULT_VARIANTS).coerceIn(MIN_VARIANTS, MAX_VARIANTS)
        fun readEffort(read: (String) -> String?) = ThinkingEffort.resolve(read(KEY_THINKING_EFFORT))
        fun saveEffort(effort: ThinkingEffort, write: (String, String) -> Unit) = write(KEY_THINKING_EFFORT, effort.name)
        fun empty(effort: ThinkingEffort = ThinkingEffort.MINIMAL, variants: Int = DEFAULT_VARIANTS) =
            ReplySettings("", "", "", effort, variants)
        fun fromInput(endpoint: String, apiKey: String, model: String,
            effort: ThinkingEffort = ThinkingEffort.MINIMAL, variants: Int = DEFAULT_VARIANTS): ReplySettings =
            parse(endpoint, apiKey, model, effort, variants, checkTransport = true)

        /** Keep an old HTTP profile editable; saving it and every network request still validate. */
        internal fun fromStoredInput(endpoint: String, apiKey: String, model: String,
            effort: ThinkingEffort = ThinkingEffort.MINIMAL, variants: Int = DEFAULT_VARIANTS): ReplySettings =
            parse(endpoint, apiKey, model, effort, variants, checkTransport = false)

        private fun parse(endpoint: String, apiKey: String, model: String, effort: ThinkingEffort,
            variants: Int, checkTransport: Boolean): ReplySettings {
            if (endpoint.isBlank() && apiKey.isBlank() && model.isBlank()) return empty(effort, variants)
            val url = endpoint.trim().toHttpUrlOrNull()
            require(url != null && url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null) {
                "请填写 HTTP(S) 地址，不要包含账号密码、查询参数或锚点"
            }
            if (checkTransport) dev.jev.wechatmood.core.CredentialEndpoint.requireAllowed(url)
            val key = apiKey.trim()
            require(key.all { it.code in 33..126 }) { "API Key 不能包含空格、换行或中文字符" }
            val name = model.trim()
            require(name.none { it.isWhitespace() || it.isISOControl() }) { "模型名不能包含空格或换行" }
            val base = url.toString().trimEnd('/')
            val normalized = when {
                url.encodedPath.trimEnd('/') == "" -> "$base/v1/chat/completions"
                url.encodedPath.trimEnd('/').endsWith("/chat/completions") -> base
                url.encodedPath.trimEnd('/').endsWith("/v1/messages") -> base
                else -> "$base/chat/completions"
            }
            return ReplySettings(normalized, key, name, effort, variants)
        }
    }
}
