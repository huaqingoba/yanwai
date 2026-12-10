package dev.jev.wechatmood.usage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

class ModelPricingTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private val price = ModelPrice(model = "deepseek-chat", inputPerMillion = 2.0,
        cachedPerMillion = 0.5, outputPerMillion = 8.0)

    @Test fun `cost splits cached and uncached input`() {
        val cost = price.calculate(0L, TokenUsage(input = 1_000_000, output = 1_000_000, cached = 400_000), zone)
        // 600k 未命中 * 2 + 400k 命中 * 0.5 + 1M 输出 * 8 = 1.2 + 0.2 + 8
        assertEquals(9.4, cost!!.cost, 1e-9)
        assertEquals(0.6, cost.cacheSaved, 1e-9)
        assertNull(cost.appliedTimePercent)
    }

    @Test fun `off peak rule halves the whole call and records the percentile`() {
        val discounted = price.copy(timeRules = listOf(TimePriceRule(30, 510, 50, true)))
        // 01:00 北京时间，落在 00:30–08:30 窗口内。
        val at = java.time.LocalDateTime.of(2026, 1, 2, 1, 0).atZone(zone).toInstant().toEpochMilli()
        val cost = discounted.calculate(at, TokenUsage(input = 1_000_000, output = 1_000_000), zone)!!
        assertEquals(5.0, cost.cost, 1e-9)
        assertEquals(50, cost.appliedTimePercent)
        // 12:00 不在窗口内，按原价。
        val noon = java.time.LocalDateTime.of(2026, 1, 2, 12, 0).atZone(zone).toInstant().toEpochMilli()
        assertNull(discounted.calculate(noon, TokenUsage(input = 1_000_000, output = 1_000_000), zone)!!.appliedTimePercent)
    }

    @Test fun `surge rule reports a negative saving delta`() {
        val surge = price.copy(timeRules = listOf(TimePriceRule(540, 720, 150, true)))
        val at = java.time.LocalDateTime.of(2026, 1, 2, 10, 0).atZone(zone).toInstant().toEpochMilli()
        val cost = surge.calculate(at, TokenUsage(input = 1_000_000, output = 0), zone)!!
        assertEquals(3.0, cost.cost, 1e-9)
        assertTrue(cost.timeSavedDelta < 0.0)
        assertEquals(150, cost.appliedTimePercent)
    }

    @Test fun `usage without any split is not priced`() {
        assertNull(price.calculate(0L, TokenUsage(), zone))
    }

    @Test fun `accumulator counts unpriced models separately`() {
        val acc = CostAccumulator()
        acc.add(null, 0L, TokenUsage(10, 10), zone)
        acc.add(price, 0L, TokenUsage(), zone)
        acc.add(price, 0L, TokenUsage(1_000_000, 0L), zone)
        val totals = acc.build()
        assertEquals(1L, totals.pricedCalls)
        assertEquals(1L, totals.unpricedModelCalls)
        assertEquals(1L, totals.missingSplitCalls)
        assertEquals(2.0, totals.amountIn(PriceCurrency.CNY), 1e-9)
        assertTrue(totals.hasPriced)
        assertFalse(totals.hasCacheSavings)
    }

    @Test fun `budget levels follow spent ratio`() {
        assertEquals(BudgetLevel.OK, BudgetMeter("今日预算", PriceCurrency.CNY, 1.0, 10.0).level)
        assertEquals(BudgetLevel.WARNING, BudgetMeter("今日预算", PriceCurrency.CNY, 8.5, 10.0).level)
        assertEquals(BudgetLevel.EXCEEDED, BudgetMeter("今日预算", PriceCurrency.CNY, 10.0, 10.0).level)
        assertFalse(BudgetConfig().hasAnyLimit)
        assertTrue(BudgetConfig(dailyLimit = 1.0).hasAnyLimit)
        assertFalse(BudgetConfig(dailyLimit = 0.0).hasAnyLimit)
    }

    @Test fun `price json round trips including time rules`() {
        val source = price.copy(timeRules = listOf(TimePriceRule(30, 510, 50, true)))
        val restored = ModelPrice.fromJson(org.json.JSONObject(source.toJson().toString()))!!
        assertEquals(source, restored)
        // 缺少输入或输出单价视为无效，避免把 0 当成免费。
        assertNull(ModelPrice.fromJson(org.json.JSONObject("""{"model":"x","input":1}""")))
    }

    @Test fun `price formatter keeps small amounts readable`() {
        assertEquals("¥0.00", PriceFormatter.format(PriceCurrency.CNY, 0.0))
        assertEquals("¥0.0042", PriceFormatter.format(PriceCurrency.CNY, 0.0042))
        assertEquals("¥0.123", PriceFormatter.format(PriceCurrency.CNY, 0.1234))
        assertEquals("$1.23", PriceFormatter.format(PriceCurrency.USD, 1.234))
    }

    @Test fun `normalized keys ignore case and spaces`() {
        assertEquals(ModelPrice.normalizeKey("  DeepSeek-Chat "), ModelPrice.normalizeKey("deepseek-chat"))
    }

    @Test fun `month budget window covers the whole month in the chosen zone`() {
        val today = LocalDate.of(2026, 3, 15)
        val query = UsageQuery(UsagePeriod.MONTH, today, YearMonth.of(2026, 3), today, zone, UsageFilter())
        assertEquals(java.time.LocalDateTime.of(2026, 3, 1, 0, 0).atZone(zone).toInstant().toEpochMilli(), query.start)
        assertEquals(java.time.LocalDateTime.of(2026, 4, 1, 0, 0).atZone(zone).toInstant().toEpochMilli(), query.end)
    }
}
