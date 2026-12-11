package dev.jev.wechatmood.ui

import android.view.View
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.jev.wechatmood.R
import dev.jev.wechatmood.databinding.UsageStatsBinding
import dev.jev.wechatmood.usage.AmountEdit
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONException
import java.math.BigDecimal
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
    private val storage = PricingStorage(activity)
    private var prices: Map<String, ModelPrice> = emptyMap()
    private var shownModel: String? = null
    private var shownPrice: ModelPrice? = null
    private var shownBudget: BudgetConfig? = null
    private var loading: Job? = null

    init {
        binding.usageRefresh.setOnClickListener { load() }
        binding.usageSavePrice.setOnClickListener { savePrice() }
        binding.usageRemovePrice.setOnClickListener { confirmRemoval() }
        binding.usageSaveBudget.setOnClickListener { saveBudget() }
        binding.usagePriceModel.doAfterTextChanged { fillPrice(it.toString()) }
        binding.usagePriceModel.setOnItemClickListener { parent, _, position, _ ->
            val completed = binding.usagePriceModel.text.toString()
            val selected = selectedPriceModel(position, parent::getItemAtPosition, completed)
            if (selected != completed) binding.usagePriceModel.setText(selected, false)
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

    private fun read(): Frame {
        val prices = storage.prices()
        val budget = storage.budget()
        return try {
            TokenUsageMonitor.init(activity)
            val now = LocalDate.now(zone)
            val month = YearMonth.from(now)
            val all = UsageFilter()
            val today = TokenUsageMonitor.snapshot(UsageQuery(UsagePeriod.TODAY, now, month, now, zone, all), prices, budget)
            val months = TokenUsageMonitor.snapshot(UsageQuery(UsagePeriod.MONTH, now, month, now, zone, all), prices, budget)
            Frame(today, months, prices, budget, BudgetNotifier.lastAlert, null)
        } catch (e: Exception) { Frame(null, null, prices, budget, null, e.javaClass.simpleName) }
    }

    private fun load() {
        report(binding.usageStatus, "正在读取用量", R.color.status_neutral)
        // 顺手重算一次阈值：首页入口的红色提示读的就是 BudgetNotifier.lastAlert。
        BudgetNotifier.checkAsync(activity)
        loading?.cancel()
        loading = scope.launch {
            val frame = try {
                withContext(Dispatchers.IO) { read() }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                report(binding.usageStatus, "单价或预算暂时不可读，请刷新后重试。", R.color.status_error)
                return@launch
            }
            render(frame)
        }
    }

    private fun render(frame: Frame) {
        renderForms(frame)
        val today = frame.today
        val month = frame.month
        if (frame.error != null || today == null || month == null) {
            binding.usageSummary.visibility = View.GONE
            binding.usageModels.visibility = View.GONE
            binding.usageAlert.visibility = View.GONE
            report(binding.usageStatus, "用量账本暂时不可读（${frame.error ?: "未知错误"}）。可稍后点「刷新用量」重试。", R.color.status_error)
            return
        }
        binding.usageStatus.visibility = View.GONE
        binding.usageSummary.visibility = View.VISIBLE
        binding.usageModels.visibility = View.VISIBLE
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
            val color = if (today.budgetMeters.any { it.level == BudgetLevel.EXCEEDED } || frame.alert != null)
                R.color.status_error else R.color.status_warning
            SettingsStatus.show(binding.usageAlert, alert, color)
            binding.usageAlert.visibility = View.VISIBLE
        }

        renderModels(binding.usageTodayModels, binding.usageTodayEmpty, today.models, today)
        renderModels(binding.usageMonthModels, binding.usageMonthEmpty, month.models, month)
    }

    private fun renderForms(frame: Frame) {
        val knownModels = (frame.prices.values.map { it.model } + frame.month?.knownModels.orEmpty() + frame.today?.knownModels.orEmpty())
            .distinctBy { ModelPrice.normalizeKey(it) }.sortedBy { it.lowercase(Locale.ROOT) }
        binding.usagePriceModel.setAdapter(ArrayAdapter(activity,
            android.R.layout.simple_list_item_1, knownModels))
        prices = frame.prices
        if (binding.usagePriceModel.text.isNullOrBlank()) knownModels.firstOrNull()?.let { binding.usagePriceModel.setText(it, false) }
        fillPrice(binding.usagePriceModel.text.toString())
        val budget = frame.budget
        binding.usageBudgetSection.text = "预算（${budget.currency.code}）"
        binding.usageBudgetHint.text = "预算填 0 表示不设上限。超支提醒已${if (budget.notifyOnExceed) "开启" else "关闭"}。"
        fillAmount(binding.usageBudgetDaily, shownBudget?.dailyLimit ?: 0.0, budget.dailyLimit ?: 0.0, shownBudget != null)
        fillAmount(binding.usageBudgetMonthly, shownBudget?.monthlyLimit ?: 0.0, budget.monthlyLimit ?: 0.0, shownBudget != null)
        shownBudget = budget
        binding.usageSavePrice.isEnabled = true
        binding.usageSaveBudget.isEnabled = true
    }

    private fun alertText(frame: Frame): String? {
        if (!frame.budget.notifyOnExceed) return null
        val meters = frame.today?.budgetMeters.orEmpty()
        val exceeded = meters.filter { it.level == BudgetLevel.EXCEEDED }.map { meterLine(it) }
        val warn = meters.filter { it.level == BudgetLevel.WARNING }.map { meterLine(it) }
        // 冷启动后 lastAlert 还是空的，所以超支直接由本次读到的 meter 判定，不依赖后台线程时序。
        return when {
            exceeded.isNotEmpty() -> exceeded.joinToString(" · ") + "（已达上限）"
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

    private fun fillAmount(field: EditText, before: Double?, after: Double?, keepDraft: Boolean) {
        fun text(value: Double?) = value?.let { BigDecimal.valueOf(it).stripTrailingZeros().toPlainString() }.orEmpty()
        val draft = field.text.toString()
        if (!keepDraft || draft == text(before) || (before != null && AmountEdit(draft, before).value == before)) {
            field.setText(text(after))
            field.error = null
        }
    }

    private fun fillPrice(model: String) {
        val key = ModelPrice.normalizeKey(model)
        val price = prices[key]
        val keepDraft = key == shownModel
        fillAmount(binding.usagePriceInput, shownPrice?.inputPerMillion, price?.inputPerMillion, keepDraft)
        fillAmount(binding.usagePriceOutput, shownPrice?.outputPerMillion, price?.outputPerMillion, keepDraft)
        binding.usagePriceSection.text = "单价（${(price?.currency ?: PriceCurrency.CNY).code} / 每百万 token）"
        binding.usageRemovePrice.isEnabled = price != null
        shownModel = key
        shownPrice = price
    }

    private fun amountEdit(field: EditText, original: Double?): AmountEdit =
        AmountEdit(field.text.toString(), original).also {
            field.error = if (it.value == null) "请输入大于或等于 0 的有限数字" else null
        }

    private fun savePrice() {
        val model = binding.usagePriceModel.text?.toString()?.trim().orEmpty()
        if (model.isEmpty()) {
            report(binding.usagePriceStatus, "请先填写或选择模型名。", R.color.status_error)
            return
        }
        val input = amountEdit(binding.usagePriceInput, shownPrice?.inputPerMillion)
        val output = amountEdit(binding.usagePriceOutput, shownPrice?.outputPerMillion)
        if (input.value == null || output.value == null) return
        persist(binding.usagePriceStatus, "已保存 $model 的单价。") { storage.savePrice(model, input, output) }
    }

    private fun confirmRemoval() {
        val model = shownPrice?.model ?: return
        MaterialAlertDialogBuilder(activity)
            .setTitle("移除 $model 的单价？")
            .setMessage("输入、输出、缓存单价和分时规则将一并移除。")
            .setNegativeButton("取消", null)
            .setPositiveButton("移除单价") { _, _ ->
                persist(binding.usagePriceStatus, "已移除 $model 的单价。") {
                    storage.removePrice(model)
                    shownModel = null
                }
            }.show()
    }

    private fun saveBudget() {
        val budget = shownBudget ?: return
        val daily = amountEdit(binding.usageBudgetDaily, budget.dailyLimit ?: 0.0)
        val monthly = amountEdit(binding.usageBudgetMonthly, budget.monthlyLimit ?: 0.0)
        if (daily.value == null || monthly.value == null) return
        persist(binding.usageBudgetStatus, "预算已保存。") { storage.saveBudget(daily, monthly) }
    }

    private fun persist(feedback: TextView, message: String, write: () -> Unit) {
        try {
            write()
        } catch (_: JSONException) {
            report(feedback, "原始记录格式异常，已保留原文，本次未写入。", R.color.status_error)
            return
        } catch (e: Exception) {
            report(feedback, e.localizedMessage ?: "保存失败，请刷新后重试。", R.color.status_error)
            return
        }
        report(feedback, message, R.color.status_success)
        load()
    }

    private fun report(view: TextView, message: String, color: Int) {
        SettingsStatus.show(view, message, color)
        view.visibility = View.VISIBLE
    }
}

// Material can report no position in accessibility mode after it has already completed the text.
internal fun selectedPriceModel(position: Int, itemAt: (Int) -> Any?, completedText: String): String =
    (if (position >= 0) itemAt(position) as? String else null) ?: completedText
