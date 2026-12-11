package dev.jev.wechatmood.usage

import android.content.Context
import dev.jev.wechatmood.core.MoodLog
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.util.concurrent.Executors

/**
 * 预算阈值判断。
 *
 * 2.33 这里会发通知渠道；2.7.7 基线完全没有通知渠道、也不申请 POST_NOTIFICATIONS，
 * 因此本移植只做「阈值判断 + 记下已提醒的日/月 + 供 UI 展示的文案」，
 * 不创建通知渠道、不弹系统通知（见交接报告）。
 */
internal object BudgetNotifier {
    const val EXTRA_OPEN_USAGE = "open_token_usage"
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "yanwai-budget-check") }
    private val refresh = BudgetRefreshState()
    private data class SummaryKey(val pricing: Long, val usage: Long, val day: LocalDate, val zone: ZoneId)
    @Volatile private var lastSummary: SummaryKey? = null

    /** 最近一次判定命中的文案；UI 读它显示红色横幅，null 表示未超支。 */
    @Volatile var lastAlert: String? = null
        private set

    fun checkAsync(context: Context) {
        val app = context.applicationContext ?: context
        if (!refresh.request()) return
        worker.execute {
            do {
                val ticket = refresh.ticket()
                runCatching { checkNow(app, ticket) }
                    .onFailure { MoodLog.w("BUDGET_CHECK_FAILED ${it.javaClass.simpleName}") }
            } while (!refresh.finish(ticket))
        }
    }

    /** Reuse page costs without scheduling a second ledger read. */
    fun acceptSummary(context: Context, budget: BudgetConfig, meters: List<BudgetMeter>, today: LocalDate,
        zone: ZoneId, pricingRevision: Long, usageRevision: Long) {
        refresh.accept {
            if (pricingRevision == PricingStorage.changes.value && usageRevision == TokenUsageMonitor.changes.value) {
                publish(PricingStorage(context), budget, meters, today)
                lastSummary = SummaryKey(pricingRevision, usageRevision, today, zone)
            }
        }
    }

    private fun checkNow(context: Context, ticket: Long) {
        val storage = PricingStorage(context)
        val pricingRevision = PricingStorage.changes.value
        val usageRevision = TokenUsageMonitor.changes.value
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val key = SummaryKey(pricingRevision, usageRevision, today, zone)
        if (lastSummary == key) return
        val budget = storage.budget()
        val prices = storage.prices()

        val month = YearMonth.from(today)
        val meters = if (!budget.notifyOnExceed || !budget.hasAnyLimit || prices.isEmpty()) emptyList()
            else TokenUsageMonitor.budgetMeters(context, prices, budget, today, month, zone)
        refresh.publish(ticket) {
            if (pricingRevision == PricingStorage.changes.value && usageRevision == TokenUsageMonitor.changes.value) {
                publish(storage, budget, meters, today)
                lastSummary = key
            }
        }
    }

    private fun publish(storage: PricingStorage, budget: BudgetConfig, meters: List<BudgetMeter>, today: LocalDate) {
        if (!budget.notifyOnExceed) { lastAlert = null; return }
        val month = YearMonth.from(today)

        val dayKey = today.toString()
        val daily = meters.firstOrNull { it.label == "今日预算" }
        if (daily != null && daily.level == BudgetLevel.EXCEEDED && storage.alertedDay() != dayKey) {
            storage.markDayAlerted(dayKey)
            MoodLog.w("BUDGET_DAILY_EXCEEDED ${PriceFormatter.format(daily.currency, daily.spent)}/" +
                PriceFormatter.format(daily.currency, daily.limit))
        }

        val monthKey = month.toString()
        val monthly = meters.firstOrNull { it.label == "本月预算" }
        if (monthly != null && monthly.level == BudgetLevel.EXCEEDED && storage.alertedMonth() != monthKey) {
            storage.markMonthAlerted(monthKey)
            MoodLog.w("BUDGET_MONTHLY_EXCEEDED ${PriceFormatter.format(monthly.currency, monthly.spent)}/" +
                PriceFormatter.format(monthly.currency, monthly.limit))
        }

        val exceeded = meters.filter { it.level == BudgetLevel.EXCEEDED }
        lastAlert = if (exceeded.isEmpty()) null else exceeded.joinToString(" · ") {
            "${it.label}已超支，估算 ${PriceFormatter.format(it.currency, it.spent)}，" +
                "上限 ${PriceFormatter.format(it.currency, it.limit)}"
        }
    }
}
