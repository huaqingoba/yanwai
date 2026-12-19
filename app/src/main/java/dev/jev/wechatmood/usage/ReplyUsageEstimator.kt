package dev.jev.wechatmood.usage

import java.time.ZoneId

internal data class ReplyUsageEstimate(
    val inputTokens: Long,
    val outputTokensLow: Long,
    val outputTokensHigh: Long,
    val totalTokensLow: Long,
    val totalTokensHigh: Long,
    val currency: PriceCurrency?,
    val costLow: Double?,
    val costHigh: Double?,
)

internal object ReplyUsageEstimator {
    const val DEFAULT_PROMPT_TOKENS = 1_200L
    private const val BASE_PROMPT_TOKENS = 800L
    private const val MAX_PROMPT_TOKENS = 1_000_000L
    private const val IMAGE_TOKENS = 256L

    fun promptTokens(messages: List<String>?, draft: String = "", imageCount: Int = 0): Long? {
        if (messages == null) return null
        var bytes = draft.toByteArray(Charsets.UTF_8).size.toLong()
        messages.forEach { text -> bytes = Math.addExact(bytes, text.toByteArray(Charsets.UTF_8).size.toLong()) }
        val textTokens = (bytes + 2L) / 3L
        val images = imageCount.coerceAtLeast(0).toLong() * IMAGE_TOKENS
        return (BASE_PROMPT_TOKENS + textTokens + images).coerceAtLeast(DEFAULT_PROMPT_TOKENS)
            .coerceAtMost(MAX_PROMPT_TOKENS)
    }

    fun estimate(promptTokens: Long?, variants: Int, price: ModelPrice?, atMs: Long, zone: ZoneId,
        includeCoaching: Boolean = true): ReplyUsageEstimate {
        val input = (promptTokens?.takeIf { it > 0L } ?: DEFAULT_PROMPT_TOKENS).coerceAtMost(MAX_PROMPT_TOKENS)
        val count = variants.coerceIn(1, 5).toLong()
        val coachLow = if (includeCoaching) 60L else 0L
        val coachHigh = if (includeCoaching) 100L else 0L
        val outputLow = count * (120L + coachLow)
        val outputHigh = count * (200L + coachHigh)
        val costLow = price?.calculate(atMs, TokenUsage(input, outputLow), zone)?.cost
        val costHigh = price?.calculate(atMs, TokenUsage(input, outputHigh), zone)?.cost
        return ReplyUsageEstimate(input, outputLow, outputHigh, input + outputLow, input + outputHigh,
            price?.currency, costLow, costHigh)
    }
}
