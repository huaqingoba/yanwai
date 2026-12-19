package dev.jev.wechatmood.ui

import android.view.View
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.widget.doAfterTextChanged
import dev.jev.wechatmood.glass.LiquidGlassDialogBuilder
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
import dev.jev.wechatmood.usage.UsageContactBreakdown
import dev.jev.wechatmood.usage.UsageModel
import dev.jev.wechatmood.usage.UsagePagePeriod
import dev.jev.wechatmood.usage.UsagePageSummary
import dev.jev.wechatmood.ui.UsageRefreshState.Field
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONException
import java.math.BigDecimal
import java.time.LocalDate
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
    private val refresh = UsageRefreshState()
    private var bindingForms = false
    private var contactsExpanded = false
    private var displayedContacts: List<UsageContactBreakdown> = emptyList()

    init {
        binding.usageRefresh.setOnClickListener { load() }
        binding.usageContactsToggle.setOnClickListener { contactsExpanded = !contactsExpanded; renderContacts() }
        binding.usageSavePrice.setOnClickListener { savePrice() }
        binding.usageRemovePrice.setOnClickListener { confirmRemoval() }
        binding.usageSaveBudget.setOnClickListener { saveBudget() }
        binding.usagePriceModel.doAfterTextChanged {
            if (!bindingForms) {
                refresh.edit(Field.MODEL)
                val model = it.toString()
                val changed = ModelPrice.normalizeKey(model) != shownModel
                if (changed) refresh.saved(Field.INPUT, Field.OUTPUT)
                fillPrice(model, changed)
            }
        }
        listOf(binding.usagePriceInput to Field.INPUT, binding.usagePriceOutput to Field.OUTPUT,
            binding.usageBudgetDaily to Field.DAILY, binding.usageBudgetMonthly to Field.MONTHLY).forEach { (view, field) ->
            view.doAfterTextChanged { if (!bindingForms) refresh.edit(field) }
        }
        binding.usagePriceModel.setOnItemClickListener { parent, _, position, _ ->
            val completed = binding.usagePriceModel.text.toString()
            val selected = selectedPriceModel(position, parent::getItemAtPosition, completed)
            if (selected != completed) binding.usagePriceModel.setText(selected, false)
        }
    }

    fun onShown() = load()

    private class Frame(
        val summary: UsagePageSummary?,
        val prices: Map<String, ModelPrice>,
        val budget: BudgetConfig,
        val day: LocalDate,
        val pricingRevision: Long,
        val usageRevision: Long,
        val error: String?,
    ) {
        val today get() = summary?.today
        val month get() = summary?.month
    }

    private fun read(): Frame {
        val pricingRevision = PricingStorage.changes.value
        val prices = storage.prices()
        val budget = storage.budget()
        val now = LocalDate.now(zone)
        TokenUsageMonitor.init(activity)
        val usageRevision = TokenUsageMonitor.changes.value
        return try {
            val summary = TokenUsageMonitor.pageSummary(prices, budget, now, zone)
            Frame(summary, prices, budget, now, pricingRevision, usageRevision, null)
        } catch (e: Exception) { Frame(null, prices, budget, now, pricingRevision, usageRevision, e.javaClass.simpleName) }
    }

    private fun load() {
        report(binding.usageStatus, "正在读取用量", R.color.status_neutral)
        val ticket = refresh.begin()
        loading?.cancel()
        loading = scope.launch {
            val frame = try {
                withContext(Dispatchers.IO) { read() }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                if (refresh.isCurrent(ticket))
                    report(binding.usageStatus, "单价或预算暂时不可读，请刷新后重试。", R.color.status_error)
                return@launch
            }
            if (!refresh.isCurrent(ticket)) return@launch
            if (frame.pricingRevision != PricingStorage.changes.value || frame.usageRevision != TokenUsageMonitor.changes.value ||
                frame.day != LocalDate.now(zone)) { load(); return@launch }
            frame.summary?.let { BudgetNotifier.acceptSummary(activity, frame.budget, it.budgetMeters, frame.day,
                zone, frame.pricingRevision, frame.usageRevision) }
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
            binding.usageBreakdowns.visibility = View.GONE
            binding.usageAlert.visibility = View.GONE
            report(binding.usageStatus, "用量账本暂时不可读（${frame.error ?: "未知错误"}）。可稍后点「刷新用量」重试。", R.color.status_error)
            return
        }
        binding.usageStatus.visibility = View.GONE
        binding.usageSummary.visibility = View.VISIBLE
        binding.usageModels.visibility = View.VISIBLE
        binding.usageBreakdowns.visibility = View.VISIBLE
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
            val color = if (frame.summary?.budgetMeters.orEmpty().any { it.level == BudgetLevel.EXCEEDED })
                R.color.status_error else R.color.status_warning
            SettingsStatus.show(binding.usageAlert, alert, color)
            binding.usageAlert.visibility = View.VISIBLE
        }

        renderModels(binding.usageTodayModels, binding.usageTodayEmpty, today.models, today)
        renderModels(binding.usageMonthModels, binding.usageMonthEmpty, month.models, month)
        renderBreakdowns(month)
    }

    private fun renderForms(frame: Frame) {
        val knownModels = (frame.prices.values.map { it.model } + frame.summary?.knownModels.orEmpty())
            .distinctBy { ModelPrice.normalizeKey(it) }.sortedBy { it.lowercase(Locale.ROOT) }
        binding.usagePriceModel.setAdapter(ArrayAdapter(activity,
            android.R.layout.simple_list_item_1, knownModels))
        prices = frame.prices
        if (refresh.mayFill(Field.MODEL) && binding.usagePriceModel.text.isNullOrBlank()) knownModels.firstOrNull()?.let {
            bindingForms = true
            try { binding.usagePriceModel.setText(it, false) } finally { bindingForms = false }
        }
        fillPrice(binding.usagePriceModel.text.toString())
        val budget = frame.budget
        binding.usageBudgetSection.text = "预算（${budget.currency.code}）"
        binding.usageBudgetHint.text = "预算填 0 表示不设上限。超支提醒已${if (budget.notifyOnExceed) "开启" else "关闭"}。"
        fillAmount(binding.usageBudgetDaily, budget.dailyLimit ?: 0.0, Field.DAILY)
        fillAmount(binding.usageBudgetMonthly, budget.monthlyLimit ?: 0.0, Field.MONTHLY)
        shownBudget = budget
        binding.usageSavePrice.isEnabled = true
        binding.usageSaveBudget.isEnabled = true
    }

    private fun alertText(frame: Frame): String? {
        if (!frame.budget.notifyOnExceed) return null
        val meters = frame.summary?.budgetMeters.orEmpty()
        val exceeded = meters.filter { it.level == BudgetLevel.EXCEEDED }.map { meterLine(it) }
        val warn = meters.filter { it.level == BudgetLevel.WARNING }.map { meterLine(it) }
        // 冷启动后 lastAlert 还是空的，所以超支直接由本次读到的 meter 判定，不依赖后台线程时序。
        return when {
            exceeded.isNotEmpty() -> exceeded.joinToString(" · ") + "（已达上限）"
            warn.isNotEmpty() -> warn.joinToString(" · ") + "（接近上限）"
            else -> null
        }
    }

    private fun meterLine(meter: BudgetMeter): String =
        "${meter.label} ${PriceFormatter.format(meter.currency, meter.spent)}" +
            " / ${PriceFormatter.format(meter.currency, meter.limit)}"

    private fun costLine(today: UsagePagePeriod, month: UsagePagePeriod): String {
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

    private fun renderModels(container: LinearLayout, empty: TextView, models: List<UsageModel>, snapshot: UsagePagePeriod) {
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

    private fun renderBreakdowns(period: UsagePagePeriod) {
        binding.usageActionRows.removeAllViews()
        binding.usageActionsEmpty.visibility = if (period.actions.isEmpty()) View.VISIBLE else View.GONE
        period.actions.forEach { item ->
            addBreakdownRow(binding.usageActionRows,
                "${actionLabel(item.action)} · ${item.calls} 次 · ${tokens(item.total)} tokens" +
                    cacheLine(item.cached, item.cacheInput) + costSuffix(item.cost))
        }
        displayedContacts = period.contacts
        renderContacts()
    }

    private fun renderContacts() {
        val contacts = displayedContacts
        binding.usageContactRows.removeAllViews()
        binding.usageContactsEmpty.visibility = if (contacts.isEmpty()) View.VISIBLE else View.GONE
        contacts.take(if (contactsExpanded) contacts.size else 10).forEach { item ->
            addBreakdownRow(binding.usageContactRows,
                "${contactLabel(item)} · ${item.calls} 次 · ${tokens(item.total)} tokens" +
                    cacheLine(item.cached, item.cacheInput) + costSuffix(item.cost))
        }
        binding.usageContactsToggle.visibility = if (contacts.size > 10) View.VISIBLE else View.GONE
        binding.usageContactsToggle.text = if (contactsExpanded) "收起联系人" else "展开全部联系人（${contacts.size}）"
    }

    private fun addBreakdownRow(container: LinearLayout, value: String) {
        val row = TextView(activity).apply {
            text = value
            setTextColor(ContextCompat.getColor(activity, R.color.text_secondary))
            textSize = 13f
            setPadding(0, dp(6), 0, dp(6))
        }
        container.addView(row, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
    }

    private fun actionLabel(action: String): String = when (action) {
        "帮我回", "找话题", "聊天分析", "朋友圈分析" -> action
        else -> "其它 · ${action.ifBlank { "未分类" }}"
    }

    private fun contactLabel(contact: UsageContactBreakdown): String {
        val label = contact.label.trim()
        val isReadable = label.isNotEmpty() && label != contact.talker &&
            !label.startsWith("账号待确认的") && !looksLikeTalkerId(label)
        if (isReadable) return label.take(64)
        val identifier = contact.talker.ifBlank { contact.id }
        val suffix = identifier.takeLast(4).ifBlank { "未知" }
        return "${contact.kind.title} · …$suffix"
    }

    private fun looksLikeTalkerId(value: String): Boolean {
        val normalized = value.lowercase(Locale.ROOT)
        return value.contains('@') || normalized.startsWith("wxid_") || normalized.startsWith("gh_") ||
            value.matches(Regex("[+0-9 ()-]{7,}")) ||
            (value.length >= 24 && value.none(Char::isWhitespace))
    }

    private fun costSuffix(cost: dev.jev.wechatmood.usage.CostTotals): String =
        PriceFormatter.formatMap(cost.byCurrency).takeIf(String::isNotEmpty)?.let { " · $it" }.orEmpty()

    private fun dp(value: Int): Int = (value * activity.resources.displayMetrics.density).toInt()

    private fun tokens(value: Long?): String =
        if (value == null) "—" else String.format(Locale.US, "%,d", value)

    private fun cacheLine(cached: Long?, input: Long?): String =
        if (cached == null || cached <= 0L || input == null || input <= 0L) "" else {
            " · 缓存命中 ${tokens(cached)}（${String.format(Locale.US, "%.0f", cached * 100.0 / input)}%）"
        }

    private fun fillAmount(field: EditText, after: Double?, id: Field, force: Boolean = false) {
        fun text(value: Double?) = value?.let { BigDecimal.valueOf(it).stripTrailingZeros().toPlainString() }.orEmpty()
        if (force) refresh.saved(id)
        if (refresh.mayFill(id)) {
            refresh.filled(id, after)
            bindingForms = true
            try { field.setText(text(after)); field.error = null } finally { bindingForms = false }
        }
    }

    private fun fillPrice(model: String, force: Boolean = false) {
        val key = ModelPrice.normalizeKey(model)
        val price = prices[key]
        fillAmount(binding.usagePriceInput, price?.inputPerMillion, Field.INPUT, force)
        fillAmount(binding.usagePriceOutput, price?.outputPerMillion, Field.OUTPUT, force)
        binding.usagePriceSection.text = "单价（${(price?.currency ?: PriceCurrency.CNY).code} / 每百万 token）"
        binding.usageRemovePrice.isEnabled = price != null
        shownModel = key
        shownPrice = price
    }

    private fun amountEdit(field: EditText, id: Field): AmountEdit =
        AmountEdit(field.text.toString(), refresh.original(id)).also {
            field.error = if (it.value == null) "请输入大于或等于 0 的有限数字" else null
        }

    private fun savePrice() {
        val model = binding.usagePriceModel.text?.toString()?.trim().orEmpty()
        if (model.isEmpty()) {
            report(binding.usagePriceStatus, "请先填写或选择模型名。", R.color.status_error)
            return
        }
        val input = amountEdit(binding.usagePriceInput, Field.INPUT)
        val output = amountEdit(binding.usagePriceOutput, Field.OUTPUT)
        if (input.value == null || output.value == null) return
        persist(binding.usagePriceStatus, "已保存 $model 的单价。") {
            storage.savePrice(model, input, output)
            refresh.saved(Field.INPUT, Field.OUTPUT)
        }
    }

    private fun confirmRemoval() {
        val model = shownPrice?.model ?: return
        LiquidGlassDialogBuilder(activity)
            .setTitle("移除 $model 的单价？")
            .setMessage("输入、输出、缓存单价和分时规则将一并移除。")
            .setNegativeButton("取消", null)
            .setPositiveButton("移除单价") { _, _ ->
                persist(binding.usagePriceStatus, "已移除 $model 的单价。") {
                    storage.removePrice(model)
                    shownModel = null
                    refresh.saved(Field.INPUT, Field.OUTPUT)
                }
            }.show()
    }

    private fun saveBudget() {
        if (shownBudget == null) return
        val daily = amountEdit(binding.usageBudgetDaily, Field.DAILY)
        val monthly = amountEdit(binding.usageBudgetMonthly, Field.MONTHLY)
        if (daily.value == null || monthly.value == null) return
        persist(binding.usageBudgetStatus, "预算已保存。") {
            storage.saveBudget(daily, monthly)
            refresh.saved(Field.DAILY, Field.MONTHLY)
        }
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
