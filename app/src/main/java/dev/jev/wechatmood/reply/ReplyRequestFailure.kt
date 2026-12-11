package dev.jev.wechatmood.reply

import org.json.JSONObject

/**
 * 失败类型化：UI 只说「额度不足 / Key 不可用 / 请求过于频繁」，不再把一切都报成网络错误。
 *
 * UI 使用 [guidance] 或报告校验器生成的字段诊断，不展示服务端错误原文；
 * [diagnostic] 只保留类型名与 HTTP 状态码。
 */
internal enum class ReplyFailureKind(val guidance: String) {
    NETWORK("连接超时或网络中断，请检查网络后重试"),
    AUTH("API Key 无效或模型权限不可用，请检查模型配置"),
    QUOTA("模型账户额度不足，请检查余额或配额"),
    RATE_LIMIT("请求过于频繁，请稍后重试"),
    CONTEXT_LIMIT("输入超过模型长度上限，请减少参考消息或换用更大上下文的模型"),
    IMAGE_UNSUPPORTED("当前模型不支持图片输入"),
    IMAGE_UNAVAILABLE("待整理图片暂时无法使用，已保留本批消息"),
    BAD_REQUEST("请求参数错误：接口地址、模型或上下文长度不受支持，请检查配置"),
    ENDPOINT("接口地址或模型名不可用，请检查模型配置"),
    REDIRECT("模型接口发生重定向，请填写最终地址"),
    SERVICE("模型服务暂不可用，请稍后重试"),
    TRUNCATED("模型输出被截断，请换用输出上限更高的模型后重试"),
    REPORT_JSON("报告 JSON 语法解析失败，请重试或更换支持严格 JSON 的模型"),
    REPORT_FIELDS("报告缺少必需字段，请重试或更换模型"),
    REPORT_VALIDATION("报告字段类型、取值或证据引用校验失败，请重试或更换模型"),
    REPORT_RESPONSE("模型响应结构不符合报告接口要求，请检查接口和模型"),
    REPORT_REFUSED("模型拒绝生成报告或内容被过滤，请检查模型配置后重试"),
    MODEL_OUTPUT("模型返回格式不完整或无法解析，请重试或更换模型"),
    UNKNOWN("整理遇到未知错误，请重试")
}

/** reportDetail is a local validation diagnostic, never a provider error body. */
internal class ReplyRequestFailure(val kind: ReplyFailureKind, val httpStatus: Int? = null,
    val rejectsStreamOptions: Boolean = false, val reportField: String? = null, val retryCount: Int = 0,
    val reportDetail: String? = null) :
    IllegalStateException((reportDetail?.takeIf { kind in setOf(ReplyFailureKind.REPORT_JSON, ReplyFailureKind.REPORT_FIELDS,
        ReplyFailureKind.REPORT_VALIDATION, ReplyFailureKind.TRUNCATED) }?.let {
        it + if (retryCount > 0) "（已重试 $retryCount 次）" else ""
    } ?: if (retryCount > 0) kind.guidance.substringBefore("，") + "，已重试 $retryCount 次" else kind.guidance) + (reportField?.takeIf {
        reportDetail == null &&
        kind == ReplyFailureKind.REPORT_FIELDS && it.matches(Regex("[a-z_]+(?:\\.[a-z_]+)*"))
    }?.let { "（$it）" } ?: "") + (httpStatus?.let { "（HTTP $it）" } ?: "")) {
    val diagnostic get() = "reason=${kind.name}" + (httpStatus?.let { " http=$it" } ?: "")
    val retryable get() = kind == ReplyFailureKind.NETWORK ||
        (kind in setOf(ReplyFailureKind.SERVICE, ReplyFailureKind.RATE_LIMIT) && httpStatus in setOf(429, 502, 503, 504))
    fun afterRetries(count: Int) = ReplyRequestFailure(kind, httpStatus, rejectsStreamOptions, reportField, count, reportDetail)

    companion object {
        private val authCodes = setOf("invalid_api_key", "authentication_error", "permission_denied")
        private val quotaCodes = setOf("insufficient_quota", "insufficient_balance", "quota_exceeded", "billing_hard_limit_reached",
            "insufficient_user_quota", "insufficient_funds", "quota_error")
        private val quotaMessage = Regex("insufficient[ _-]+(?:quota|balance|credits?|funds)|exceeded your current quota|额度不足|余额不足|配额已用尽")
        private val imageCodes = setOf("image_input_not_supported", "unsupported_image_input")
        private val invalidRequestStatuses = setOf(400, 415, 422)

        fun service(status: Int?, error: JSONObject?): ReplyRequestFailure {
            val codes = listOfNotNull(error?.optString("code"), error?.optString("type")).map { it.lowercase() }
            val message = error?.optString("message").orEmpty().lowercase()
            val rejectsImage = codes.any(imageCodes::contains) || ("unsupported_modality" in codes && "image" in message) ||
                imageCapability.containsMatchIn(message)
            val kind = when {
                status == 401 -> ReplyFailureKind.AUTH
                status == 402 || codes.any(quotaCodes::contains) ||
                    (status in setOf(400, 403, 429) && quotaMessage.containsMatchIn(message)) -> ReplyFailureKind.QUOTA
                status == 403 || codes.any(authCodes::contains) -> ReplyFailureKind.AUTH
                status == 429 || "rate_limit_exceeded" in codes -> ReplyFailureKind.RATE_LIMIT
                status == 404 -> ReplyFailureKind.ENDPOINT
                status != null && status in 300..399 -> ReplyFailureKind.REDIRECT
                status != null && status >= 500 -> ReplyFailureKind.SERVICE
                status == 413 || "context_length_exceeded" in codes || message.contains("maximum context length") ||
                    message.contains("context length exceeded") -> ReplyFailureKind.CONTEXT_LIMIT
                rejectsImage && (status == null || status in invalidRequestStatuses) -> ReplyFailureKind.IMAGE_UNSUPPORTED
                status in invalidRequestStatuses -> ReplyFailureKind.BAD_REQUEST
                else -> ReplyFailureKind.SERVICE
            }
            val rejectsOptions = status in setOf(400, 422) && listOf("stream_options", "include_usage").any {
                message.contains(it) || error?.optString("param").orEmpty().contains(it)
            }
            return ReplyRequestFailure(kind, status, rejectsOptions)
        }

        /** 非 JSON 响应体（部分代理直接回纯文本）按「服务端拒绝」处理，不分类到具体业务错误。 */
        fun ofBody(status: Int?, body: String): ReplyRequestFailure =
            service(status, runCatching { JSONObject(body).optJSONObject("error") }.getOrNull())

        private val imageCapability = Regex(
            """(?:does not support|doesn't support|cannot accept) (?:images|image (?:input|content)|vision|multimodal input)\b""" +
            """|(?:images|image input|image_url|vision) (?:is |are )?(?:not supported|unsupported|only supported by certain models)""" +
            """|unknown variant [`'"]image_url[`'"], expected [`'"]text[`'"]""" +
            """|only supports? text (?:input|content)|不支持(?:图片|图像|视觉|多模态)(?:输入)?(?!格式|类型|大小)""")
    }
}
