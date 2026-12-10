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

    /** 最近一次判定命中的文案；UI 读它显示红色横幅，null 表示未超支。 */
    @Volatile var lastAlert: String? = null
        private set

    fun checkAsync(context: Context) {
        val app = context.applicationContext
        worker.execute {
            runCatching { checkNow(app) }
                .onFailure { MoodLog.w("BUDGET_CHECK_FAILED ${it.javaClass.simpleName}") }
        }
    }

    private fun checkNow(context: Context) {
        val budget = PricingStorage.budget(context)
        if (!budget.notifyOnExceed || !budget.hasAnyLimit) { lastAlert = null; return }
        val prices = PricingStorage.prices(context)
        if (prices.isEmpty()) { lastAlert = null; return }

        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val month = YearMonth.from(today)
        val meters = TokenUsageMonitor.budgetMeters(context, prices, budget, today, month, zone)

        val dayKey = today.toString()
        val daily = meters.firstOrNull { it.label == "今日预算" }
        if (daily != null && daily.level == BudgetLevel.EXCEEDED && PricingStorage.alertedDay(context) != dayKey) {
            PricingStorage.markDayAlerted(context, dayKey)
            MoodLog.w("BUDGET_DAILY_EXCEEDED ${PriceFormatter.format(daily.currency, daily.spent)}/" +
                PriceFormatter.format(daily.currency, daily.limit))
        }

        val monthKey = month.toString()
        val monthly = meters.firstOrNull { it.label == "本月预算" }
        if (monthly != null && monthly.level == BudgetLevel.EXCEEDED && PricingStorage.alertedMonth(context) != monthKey) {
            PricingStorage.markMonthAlerted(context, monthKey)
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
