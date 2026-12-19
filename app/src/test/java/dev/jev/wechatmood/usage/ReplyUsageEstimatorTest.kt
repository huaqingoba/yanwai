package dev.jev.wechatmood.usage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.ZoneId

class ReplyUsageEstimatorTest {
    private val zone = ZoneId.of("UTC")

    @Test fun missingHistoryUsesDefaultAndVariantCountScalesOutput() {
        val counts = listOf(1, 2, 3, 5)
        val estimates = counts.map { ReplyUsageEstimator.estimate(null, it, null, 0L, zone) }

        assertEquals(ReplyUsageEstimator.DEFAULT_PROMPT_TOKENS, estimates.first().inputTokens)
        counts.forEachIndexed { index, count ->
            assertEquals(count * 180L, estimates[index].outputTokensLow)
            assertEquals(count * 300L, estimates[index].outputTokensHigh)
            assertEquals(estimates[index].inputTokens + count * 180L, estimates[index].totalTokensLow)
            assertEquals(estimates[index].inputTokens + count * 300L, estimates[index].totalTokensHigh)
        }
    }

    @Test fun configuredModelPriceEstimatesInputAndOutputRange() {
        val price = ModelPrice("demo", inputPerMillion = 2.0, outputPerMillion = 5.0)
        val estimate = ReplyUsageEstimator.estimate(1_000L, 1, price, 0L, zone)

        assertEquals(0.0029, estimate.costLow ?: -1.0, 1e-12)
        assertEquals(0.0035, estimate.costHigh ?: -1.0, 1e-12)
        assertEquals(PriceCurrency.CNY, estimate.currency)
    }

    @Test fun missingPriceKeepsTokenEstimateWithoutCurrency() {
        val estimate = ReplyUsageEstimator.estimate(2_000L, 3, null, 0L, zone)

        assertEquals(2_000L, estimate.inputTokens)
        assertEquals(2_540L, estimate.totalTokensLow)
        assertEquals(2_900L, estimate.totalTokensHigh)
        assertNull(estimate.currency)
        assertNull(estimate.costLow)
        assertNull(estimate.costHigh)
    }

    @Test fun messagesProvidePromptEstimateWithDefaultFallback() {
        assertEquals(ReplyUsageEstimator.DEFAULT_PROMPT_TOKENS, ReplyUsageEstimator.promptTokens(emptyList()))
        assertEquals(ReplyUsageEstimator.DEFAULT_PROMPT_TOKENS,
            ReplyUsageEstimator.promptTokens(listOf("你好"), imageCount = 1))
        assertNull(ReplyUsageEstimator.promptTokens(null))
    }
}
