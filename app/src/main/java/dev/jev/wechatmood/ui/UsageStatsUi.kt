package dev.jev.wechatmood.ui

import android.view.View
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import dev.jev.wechatmood.R
import dev.jev.wechatmood.databinding.UsageStatsBinding
import dev.jev.wechatmood.usage.BudgetConfig
import dev.jev.wechatmood.usage.BudgetLevel
import dev.jev.wechatmood.usage.BudgetMeter
import dev.jev.wechatmood.usage.BudgetNotifier
import dev.jev.wechatmood.usage.ModelPrice
import dev.jev.wechatmood.usage.PriceCurrency
import dev.jev.wechatmood.usage.PriceFormatter
import dev.jev.wechatmood.usage.PricingStorage
import dev.jev.wechatmood.usage.TokenUsageMonitor
import dev.jev.wechatmood.usage.UsageFilter
import dev.jev.wechatmood.usage.UsageModel
import dev.jev.wechatmood.usage.UsagePeriod
import dev.jev.wechatmood.usage.UsageQuery
import dev.jev.wechatmood.usage.UsageSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.util.Locale

/**
 * 「用量与预算」最小列表页。
 *
 * 数据全部来自本地 usage_event 表：今日 / 本月 token、按模型分组、按已保存单价估算的费用与预算余量。
 * 写操作只有两处：单价、预算，都进 PricingStorage 的本地 prefs，不动设置同步。
 */
class UsageStatsUi(private val activity: AppCompatActivity, private val binding: UsageStatsBinding,
    private val scope: CoroutineScope) {
    private val zone: ZoneId = ZoneId.systemDefault()
    private var knownModels: List<String> = emptyList()
    private var prices: Map<String, ModelPrice> = emptyMap()
    private var rendering = false

    init {
        binding.usageRefresh.setOnClickListener { load() }
        binding.usageSavePrice.setOnClickListener { savePrice() }
        binding.usageSaveBudget.setOnClickListener { saveBudget() }
        binding.usagePriceModel.setOnItemClickListener { _, _, position, _ ->
            fillPrice(knownModels.getOrNull(position))
        }
    }

    fun onShown() = load()

    private class Frame(
        val today: UsageSnapshot?,
        val month: UsageSnapshot?,
        val prices: Map<String, ModelPrice>,
        val budget: BudgetConfig,
        val alert: String?,
        val error: String?,
    )

    private fun read(): Frame = runCatching {
        TokenUsageMonitor.init(activity)
        val now = LocalDate.now(zone)
        val month = YearMonth.from(now)
        val all = UsageFilter()
        val prices = PricingStorage.prices(activity)
        val budget = PricingStorage.budget(activity)
        val today = TokenUsageMonitor.snapshot(UsageQuery(UsagePeriod.TODAY, now, month, now, zone, all), prices, budget)
        val months = TokenUsageMonitor.snapshot(UsageQuery(UsagePeriod.MONTH, now, month, now, zone, all), prices, budget)
        Frame(today, months, prices, budget, BudgetNotifier.lastAlert, null)
    }.getOrElse { Frame(null, null, emptyMap(), BudgetConfig(), null, it.javaClass.simpleName) }

    private fun load() {
        binding.usageStatus.visibility = View.GONE
        // 顺手重算一次阈值：首页入口的红色提示读的就是 BudgetNotifier.lastAlert。
        BudgetNotifier.checkAsync(activity)
        scope.launch {
            val frame = withContext(Dispatchers.IO) { read() }
            render(frame)
        }
    }

    private fun render(frame: Frame) {
        rendering = true
        val today = frame.today
        val month = frame.month
        if (frame.error != null || today == null || month == null) {
            SettingsStatus.show(binding.usageTodayBadge, "用量账本暂时不可读（${frame.error ?: "未知错误"}）", R.color.status_error)
            SettingsStatus.show(binding.usageStatus, "读取失败，可稍后点「刷新用量」重试。", R.color.status_error)
            binding.usageStatus.visibility = View.VISIBLE
            rendering = false
            return
        }
        SettingsStatus.show(binding.usageTodayBadge,
            "今日 ${tokens(today.summary.total)} tokens · ${today.summary.responses} 次调用", R.color.status_neutral)
        binding.usageTodayDetail.text = "输入 ${tokens(today.summary.input)} · 输出 ${tokens(today.summary.output)}" +
            cacheLine(today.summary.cached, today.summary.input)
        binding.usageMonthDetail.text = "本月 ${tokens(month.summary.total)} tokens · ${month.summary.responses} 次调用" +
            " · 输入 ${tokens(month.summary.input)} · 输出 ${tokens(month.summary.output)}"
        binding.usageCostDetail.text = costLine(today, month)

        val alert = alertText(frame)
        if (alert == null) {
            binding.usageAlert.visibility = View.GONE
        } else {
            SettingsStatus.show(binding.usageAlert, alert, R.color.status_error)
            binding.usageAlert.visibility = View.VISIBLE
        }

        renderModels(binding.usageTodayModels, binding.usageTodayEmpty, today.models, today)
        renderModels(binding.usageMonthModels, binding.usageMonthEmpty, month.models, month)

        knownModels = (frame.prices.values.map { it.model } + month.knownModels + today.knownModels)
            .distinctBy { ModelPrice.normalizeKey(it) }.sortedBy { it.lowercase(Locale.ROOT) }
        binding.usagePriceModel.setAdapter(ArrayAdapter(activity,
            android.R.layout.simple_list_item_1, knownModels))
        prices = frame.prices
        if (binding.usagePriceModel.text.isNullOrBlank()) {
            knownModels.firstOrNull()?.let { fillPrice(it) }
        } else {
            fillPrice(knownModels.firstOrNull { ModelPrice.normalizeKey(it) == ModelPrice.normalizeKey(binding.usagePriceModel.text.toString()) })
        }
        val budget = frame.budget
        binding.usageBudgetDaily.setText(amountText(budget.dailyLimit))
        binding.usageBudgetMonthly.setText(amountText(budget.monthlyLimit))
        rendering = false
    }

    private fun alertText(frame: Frame): String? {
        val meters = frame.today?.budgetMeters.orEmpty()
        val exceeded = meters.filter { it.level == BudgetLevel.EXCEEDED }.map { meterLine(it) }
        val warn = meters.filter { it.level == BudgetLevel.WARNING }.map { meterLine(it) }
        // 冷启动后 lastAlert 还是空的，所以超支直接由本次读到的 meter 判定，不依赖后台线程时序。
        return when {
            exceeded.isNotEmpty() -> exceeded.joinToString(" · ") + "（已超支）"
            frame.alert != null -> frame.alert
            warn.isNotEmpty() -> warn.joinToString(" · ") + "（接近上限）"
            else -> null
        }
    }

    private fun meterLine(meter: BudgetMeter): String =
        "${meter.label} ${PriceFormatter.format(meter.currency, meter.spent)}" +
            " / ${PriceFormatter.format(meter.currency, meter.limit)}"

    private fun costLine(today: UsageSnapshot, month: UsageSnapshot): String {
        val todayCost = PriceFormatter.formatMap(today.cost.byCurrency)
        val monthCost = PriceFormatter.formatMap(month.cost.byCurrency)
        if (todayCost.isEmpty() && monthCost.isEmpty()) return "费用估算：未设置单价，先填下方单价再刷新。"
        val parts = buildList {
            if (todayCost.isNotEmpty()) add("今日 $todayCost")
            if (monthCost.isNotEmpty()) add("本月 $monthCost")
            if (today.cost.hasCacheSavings) add("缓存节省 ${PriceFormatter.formatMap(today.cost.cacheSavedByCurrency)}")
            if (today.cost.unpricedCalls > 0L) add("${today.cost.unpricedCalls} 次未计价模型")
        }
        return "费用估算：" + parts.joinToString(" · ")
    }

    private fun renderModels(container: LinearLayout, empty: TextView, models: List<UsageModel>, snapshot: UsageSnapshot) {
        container.removeAllViews()
        if (models.isEmpty()) {
            empty.visibility = View.VISIBLE
            return
        }
        empty.visibility = View.GONE
        models.take(8).forEach { model ->
            val cost = PriceFormatter.formatMap(snapshot.modelCosts[model.model]?.byCurrency.orEmpty())
            val row = TextView(activity).apply {
                text = "${model.model} · ${model.calls} 次 · ${tokens(model.total)} tokens" +
                    if (cost.isEmpty()) "" else " · $cost"
                setTextColor(ContextCompat.getColor(activity, R.color.text_secondary))
                textSize = 13f
                setPadding(0, dp(6), 0, dp(6))
            }
            container.addView(row, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
    }

    private fun dp(value: Int): Int = (value * activity.resources.displayMetrics.density).toInt()

    private fun tokens(value: Long?): String =
        if (value == null) "—" else String.format(Locale.US, "%,d", value)

    private fun cacheLine(cached: Long?, input: Long?): String =
        if (cached == null || cached <= 0L || input == null || input <= 0L) "" else {
            " · 缓存命中 ${tokens(cached)}（${String.format(Locale.US, "%.0f", cached * 100.0 / input)}%）"
        }

    private fun amountText(value: Double?): String =
        if (value == null || value <= 0.0) "" else String.format(Locale.US, "%.2f", value)

    private fun fillPrice(model: String?) {
        val key = model ?: return
        if (!binding.usagePriceModel.text.isNullOrBlank() &&
            ModelPrice.normalizeKey(binding.usagePriceModel.text.toString()) != ModelPrice.normalizeKey(key)) {
            // 用户正在自己输入模型名时不要覆盖。
            return
        }
        binding.usagePriceModel.setText(key, false)
        val price = prices[ModelPrice.normalizeKey(key)]
        binding.usagePriceInput.setText(price?.let { unitText(it.inputPerMillion) } ?: "")
        binding.usagePriceOutput.setText(price?.let { unitText(it.outputPerMillion) } ?: "")
    }

    private fun unitText(value: Double): String =
        if (value <= 0.0) "" else ModelPrice.formatUnit(value)

    private fun savePrice() {
        if (rendering) return
        val model = binding.usagePriceModel.text?.toString()?.trim().orEmpty()
        if (model.isEmpty()) {
            report("请先填写或选择模型名。", R.color.status_error)
            return
        }
        val input = binding.usagePriceInput.text?.toString()?.trim()?.toDoubleOrNull() ?: 0.0
        val output = binding.usagePriceOutput.text?.toString()?.trim()?.toDoubleOrNull() ?: 0.0
        if (input < 0.0 || output < 0.0) {
            report("单价不能为负。", R.color.status_error)
            return
        }
        if (input <= 0.0 && output <= 0.0) {
            PricingStorage.removePrice(activity, model)
            report("已移除 $model 的单价。", R.color.status_success)
        } else {
            PricingStorage.savePrice(activity, ModelPrice(model = model, currency = PriceCurrency.CNY,
                inputPerMillion = input, outputPerMillion = output))
            report("已保存 $model 的单价：输入 ${ModelPrice.formatUnit(input)} / 输出 ${ModelPrice.formatUnit(output)}。",
                R.color.status_success)
        }
        load()
    }

    private fun saveBudget() {
        if (rendering) return
        val daily = parseAmount(binding.usageBudgetDaily.text?.toString())
        val monthly = parseAmount(binding.usageBudgetMonthly.text?.toString())
        if (daily == INVALID || monthly == INVALID) {
            report("预算请填数字，留空表示不设上限。", R.color.status_error)
            return
        }
        PricingStorage.saveBudget(activity, BudgetConfig(PriceCurrency.CNY,
            daily.takeIf { it > 0.0 }, monthly.takeIf { it > 0.0 }, true))
        report("预算已保存。", R.color.status_success)
        load()
    }

    private fun parseAmount(raw: String?): Double {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return 0.0
        val value = text.toDoubleOrNull() ?: return INVALID
        return if (value < 0.0) INVALID else value
    }

    private fun report(message: String, color: Int) {
        SettingsStatus.show(binding.usageStatus, message, color)
        binding.usageStatus.visibility = View.VISIBLE
    }

    private companion object {
        const val INVALID = -1.0
    }
}
