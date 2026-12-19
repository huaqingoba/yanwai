package dev.jev.wechatmood.usage

import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

internal data class UsageBreakdown(
    val action: String,
    val calls: Long,
    val total: Long?,
    val input: Long?,
    val output: Long?,
    val cached: Long?,
    val cacheInput: Long?,
    val cost: CostTotals = CostTotals(),
)

internal data class UsageContactBreakdown(
    val kind: ChatKind,
    val id: String,
    val talker: String,
    val label: String,
    val calls: Long,
    val total: Long?,
    val input: Long?,
    val output: Long?,
    val cached: Long?,
    val cacheInput: Long?,
    val cost: CostTotals = CostTotals(),
)

internal data class UsagePagePeriod(
    val summary: UsageSummary,
    val models: List<UsageModel>,
    val cost: CostTotals,
    val modelCosts: Map<String, CostTotals>,
    val actions: List<UsageBreakdown> = emptyList(),
    val contacts: List<UsageContactBreakdown> = emptyList(),
)

internal data class UsagePageSummary(val today: UsagePagePeriod, val month: UsagePagePeriod,
    val knownModels: List<String>, val budgetMeters: List<BudgetMeter>)

internal class UsagePageReader(
    private val hasTalker: Boolean = true,
    private val query: (String, Array<String>, (UsagePageRow) -> Unit) -> Unit,
) {
    companion object {
        private fun actionRows(rowKind: Int) = """SELECT $rowKind, 0, action,
            SUM(input), SUM(output), SUM(CASE WHEN cached BETWEEN 0 AND input THEN cached END), SUM(total),
            action, 'UNKNOWN', '', '', '', COUNT(*),
            SUM(CASE WHEN cached BETWEEN 0 AND input THEN input END)
            FROM usage_event WHERE at_ms >= ? AND at_ms < ? GROUP BY action"""

        private fun contactRows(rowKind: Int, talker: String): String {
            val id = "CASE WHEN $talker != '' THEN $talker ELSE chat_key END"
            return """SELECT $rowKind, 0, $id,
                SUM(input), SUM(output), SUM(CASE WHEN cached BETWEEN 0 AND input THEN cached END), SUM(total),
                '', kind, MIN(chat_key), MAX(label), MAX($talker), COUNT(*),
                SUM(CASE WHEN cached BETWEEN 0 AND input THEN input END)
                FROM usage_event WHERE at_ms >= ? AND at_ms < ? AND kind IN ('PRIVATE', 'GROUP')
                AND ($talker != '' OR chat_key != '') GROUP BY kind, $id"""
        }

        fun sql(hasTalker: Boolean): String {
            val talker = if (hasTalker) "talker" else "''"
            return """SELECT 0 AS row_kind, at_ms, model, input, output, cached, total, action, kind,
                chat_key, label, $talker AS talker, 1 AS calls,
                CASE WHEN cached BETWEEN 0 AND input THEN input END AS cache_input
                FROM usage_event WHERE at_ms >= ? AND at_ms < ?
                UNION ALL SELECT 1, MAX(at_ms), model, NULL, NULL, NULL, NULL, '', 'UNKNOWN', '', '', '', 0, NULL
                FROM usage_event WHERE model != '' GROUP BY model
                UNION ALL ${actionRows(2)}
                UNION ALL ${contactRows(3, talker)}
                UNION ALL ${actionRows(4)}
                UNION ALL ${contactRows(5, talker)}
                ORDER BY row_kind, at_ms DESC, model"""
        }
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
        query(sql(hasTalker), arrayOf(start, end, start, end, start, end, dayStart, dayEnd, dayStart, dayEnd).map { it.toString() }.toTypedArray()) { row ->
            when (row.rowKind) {
                0 -> {
                    monthly.addEvent(row)
                    if (row.at >= dayStart && row.at < dayEnd) today.addEvent(row)
                }
                1 -> known.add(row.model)
                2 -> monthly.addAction(row)
                3 -> monthly.addContact(row)
                4 -> today.addAction(row)
                5 -> today.addContact(row)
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
        private val actionRows = mutableMapOf<String, UsageBreakdown>()
        private val actionCosts = mutableMapOf<String, CostAccumulator>()
        private val contactRows = mutableMapOf<Pair<ChatKind, String>, UsageContactBreakdown>()
        private val contactCosts = mutableMapOf<Pair<ChatKind, String>, CostAccumulator>()

        fun addEvent(row: UsagePageRow) {
            total.add(row.usage, row.total)
            models.getOrPut(row.model) { Counters() }.add(row.usage, row.total)
            if (prices.isNotEmpty()) {
                val price = prices[ModelPrice.normalizeKey(row.model)]
                costs.add(price, row.at, row.usage, zone)
                modelCosts.getOrPut(row.model) { CostAccumulator() }.add(price, row.at, row.usage, zone)
                actionCosts.getOrPut(row.action) { CostAccumulator() }.add(price, row.at, row.usage, zone)
                contactId(row)?.let { id ->
                    contactCosts.getOrPut(row.scopeKind to id) { CostAccumulator() }
                        .add(price, row.at, row.usage, zone)
                }
            }
        }

        fun addAction(row: UsagePageRow) {
            actionRows[row.action] = UsageBreakdown(row.action, row.calls, row.total, row.usage.input,
                row.usage.output, row.usage.cached, row.cacheInput)
        }

        fun addContact(row: UsagePageRow) {
            val id = row.model
            contactRows[row.scopeKind to id] = UsageContactBreakdown(row.scopeKind, id, row.talker,
                row.label, row.calls, row.total, row.usage.input, row.usage.output, row.usage.cached,
                row.cacheInput)
        }

        fun build() = UsagePagePeriod(total.summary(),
            models.map { (model, counts) -> UsageModel(model, counts.calls, counts.sums[0]) }
                .sortedWith(compareByDescending<UsageModel> { it.total }.thenByDescending { it.calls }.thenBy { it.model }),
            costs.build(), modelCosts.mapValues { it.value.build() },
            actionRows.values.map { it.copy(cost = actionCosts[it.action]?.build() ?: CostTotals()) }
                .sortedWith(compareByDescending<UsageBreakdown> { it.total }.thenByDescending { it.calls }.thenBy { it.action }),
            contactRows.map { (key, contact) -> contact.copy(cost = contactCosts[key]?.build() ?: CostTotals()) }
                .sortedWith(compareByDescending<UsageContactBreakdown> { it.total }.thenByDescending { it.calls }
                    .thenBy { it.label }.thenBy { it.id }))

        private fun contactId(row: UsagePageRow): String? = row.talker.ifBlank { row.chatKey }.takeIf {
            row.scopeKind == ChatKind.PRIVATE || row.scopeKind == ChatKind.GROUP
        }?.takeIf(String::isNotBlank)
    }
}

internal data class UsagePageRow(
    val rowKind: Int,
    val at: Long,
    val model: String,
    val usage: TokenUsage,
    val total: Long? = usage.total,
    val action: String = "",
    val scopeKind: ChatKind = ChatKind.UNKNOWN,
    val chatKey: String = "",
    val label: String = "",
    val talker: String = "",
    val calls: Long = 1L,
    val cacheInput: Long? = null,
)
