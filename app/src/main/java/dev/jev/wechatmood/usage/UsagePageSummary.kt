package dev.jev.wechatmood.usage

import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

/** Only dimensions rendered by the settings page; one cursor supplies both periods. */
internal data class UsagePagePeriod(val summary: UsageSummary, val models: List<UsageModel>,
    val cost: CostTotals, val modelCosts: Map<String, CostTotals>)

internal data class UsagePageSummary(val today: UsagePagePeriod, val month: UsagePagePeriod,
    val knownModels: List<String>, val budgetMeters: List<BudgetMeter>)

internal class UsagePageReader(private val query: (String, Array<String>, (UsagePageRow) -> Unit) -> Unit) {
    companion object {
        // Historical model names need no token payload. The month rows retain event timestamps
        // so currency, invalid cache counts and time-of-day pricing keep their exact semantics.
        const val SQL = """SELECT 0 AS row_kind, at_ms, model, input, output, cached, total FROM usage_event
            WHERE at_ms >= ? AND at_ms < ?
            UNION ALL SELECT 1, MAX(at_ms), model, NULL, NULL, NULL, NULL FROM usage_event
            WHERE model != '' GROUP BY model ORDER BY row_kind, at_ms DESC, model"""
    }

    fun read(prices: Map<String, ModelPrice>, budget: BudgetConfig, day: LocalDate, zone: ZoneId): UsagePageSummary {
        val month = YearMonth.from(day)
        fun midnight(value: LocalDate) = value.atStartOfDay(zone).toInstant().toEpochMilli()
        val start = midnight(month.atDay(1))
        val end = midnight(month.plusMonths(1).atDay(1))
        val dayStart = midnight(day)
        val dayEnd = midnight(day.plusDays(1))
        val today = PeriodAccumulator(prices, zone)
        val monthly = PeriodAccumulator(prices, zone)
        val known = mutableListOf<String>()
        query(SQL, arrayOf(start.toString(), end.toString())) { row ->
            if (row.knownModel) known.add(row.model)
            else {
                monthly.add(row)
                if (row.at >= dayStart && row.at < dayEnd) today.add(row)
            }
        }
        val todayResult = today.build()
        val monthResult = monthly.build()
        val meters = if (prices.isEmpty()) emptyList() else buildList {
            budget.dailyLimit?.takeIf { it > 0.0 }?.let {
                add(BudgetMeter("今日预算", budget.currency, todayResult.cost.amountIn(budget.currency), it))
            }
            budget.monthlyLimit?.takeIf { it > 0.0 }?.let {
                add(BudgetMeter("本月预算", budget.currency, monthResult.cost.amountIn(budget.currency), it))
            }
        }
        return UsagePageSummary(todayResult, monthResult, known, meters)
    }

    private class PeriodAccumulator(private val prices: Map<String, ModelPrice>, private val zone: ZoneId) {
        private class Counters {
            var calls = 0L
            val sums = arrayOfNulls<Long>(6)
            val reports = LongArray(4)
            fun add(usage: TokenUsage, total: Long?) {
                calls++
                val counts = arrayOf(total, usage.input, usage.output, usage.cached,
                    usage.cached?.takeIf { usage.input != null && it in 0..usage.input },
                    usage.input?.takeIf { usage.cached != null && usage.cached in 0..it })
                counts.forEachIndexed { index, value ->
                    if (value != null) {
                        sums[index] = Math.addExact(sums[index] ?: 0, value)
                        if (index < 4) reports[index]++
                    }
                }
            }
            fun summary() = UsageSummary(calls, sums[0], sums[1], sums[2], sums[3],
                reports[0], reports[1], reports[2], reports[3], sums[4], sums[5])
        }
        private val total = Counters()
        private val models = mutableMapOf<String, Counters>()
        private val costs = CostAccumulator()
        private val modelCosts = mutableMapOf<String, CostAccumulator>()
        fun add(row: UsagePageRow) {
            total.add(row.usage, row.total)
            models.getOrPut(row.model) { Counters() }.add(row.usage, row.total)
            if (prices.isNotEmpty()) {
                val price = prices[ModelPrice.normalizeKey(row.model)]
                costs.add(price, row.at, row.usage, zone)
                modelCosts.getOrPut(row.model) { CostAccumulator() }.add(price, row.at, row.usage, zone)
            }
        }
        fun build() = UsagePagePeriod(total.summary(),
            models.map { (model, counts) -> UsageModel(model, counts.calls, counts.sums[0]) }
                .sortedWith(compareByDescending<UsageModel> { it.total }.thenByDescending { it.calls }.thenBy { it.model }),
            costs.build(), modelCosts.mapValues { it.value.build() })
    }
}

internal data class UsagePageRow(val knownModel: Boolean, val at: Long, val model: String,
    val usage: TokenUsage, val total: Long? = usage.total)
