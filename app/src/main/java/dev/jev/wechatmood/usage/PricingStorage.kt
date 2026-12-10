package dev.jev.wechatmood.usage

import android.content.Context
import dev.jev.wechatmood.core.JsonSource
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

/** Compare with the value actually shown in the form, before re-reading the latest record. */
internal class AmountEdit(text: String, val original: Double?) {
    val value = text.trim().toBigDecimalOrNull()?.let { decimal ->
        decimal.toDouble().takeIf { decimal.signum() >= 0 && it.isFinite() && (it != 0.0 || decimal.signum() == 0) }
    }
    val changed = value?.takeUnless { it == original }
}

internal class PricingStorage(
    private val read: (String) -> String?,
    private val write: (String, String) -> Unit,
) {
    companion object {
        private const val FILE = "yanwai_model_pricing"
        private const val KEY_PRICES = "prices_json"
        private const val KEY_BUDGET = "budget_json"
        private const val KEY_DAILY_ALERT = "budget_alert_day"
        private const val KEY_MONTHLY_ALERT = "budget_alert_month"
        private val editLock = Any()
        private val revision = MutableStateFlow(0L)
        val changes = revision.asStateFlow()

        operator fun invoke(context: Context): PricingStorage {
            val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            return PricingStorage({ prefs.getString(it, null) }) { key, value ->
                val editor = prefs.edit().putString(key, value)
                if (key == KEY_BUDGET) editor.remove(KEY_DAILY_ALERT).remove(KEY_MONTHLY_ALERT)
                editor.apply()
            }
        }
    }

    private fun price(raw: String): ModelPrice? = try {
        ModelPrice.fromJson(JSONObject(raw))
    } catch (_: JSONException) { null }

    fun prices(): Map<String, ModelPrice> {
        val raw = read(KEY_PRICES) ?: return emptyMap()
        return try {
            JsonSource(raw).arrayValues().mapNotNull(::price).associateBy { ModelPrice.normalizeKey(it.model) }
        } catch (_: JSONException) { emptyMap() }
    }

    fun savePrice(model: String, input: AmountEdit, output: AmountEdit) {
        require(input.value != null && output.value != null) { "请输入有效的输入和输出单价" }
        changePrice(model) { original ->
            if (original == null) {
                check(input.original == null && output.original == null) { "单价已移除，请刷新后重试" }
                ModelPrice(model.trim(), inputPerMillion = input.value, outputPerMillion = output.value).toJson().toString()
            } else if (input.changed == null && output.changed == null) original
            else {
                val fields = JsonSource(original).objectFields()
                input.changed?.let { fields["input"] = it.toString() }
                output.changed?.let { fields["output"] = it.toString() }
                encode(fields)
            }
        }
    }

    fun removePrice(model: String) = changePrice(model) { null }

    private fun changePrice(model: String, change: (String?) -> String?) {
        val key = ModelPrice.normalizeKey(model)
        require(key.isNotEmpty()) { "请先填写或选择模型名" }
        update(KEY_PRICES) { raw ->
            val rows = JsonSource(raw ?: "[]").arrayValues().toMutableList()
            // Locate even a damaged record by its raw model field, so it cannot be replaced or duplicated.
            val matches = rows.indices.filter { index ->
                val row = rows[index]
                if (!row.startsWith('{')) return@filter false
                val name = JsonSource(row).objectFields()["model"] ?: return@filter false
                name.startsWith('"') && ModelPrice.normalizeKey(JSONTokener(name).nextValue() as String) == key
            }
            if (matches.size > 1) throw JSONException("模型记录重复")
            val index = matches.singleOrNull()
            val original = index?.let { rows[it] }
            if (original != null && price(original) == null) throw JSONException("模型单价记录不完整")
            val updated = change(original)
            if (updated == original) return@update raw
            when {
                updated == null -> rows.removeAt(requireNotNull(index))
                index == null -> rows.add(updated)
                else -> rows[index] = updated
            }
            rows.joinToString(",", "[", "]")
        }
    }

    fun budget(): BudgetConfig {
        val raw = read(KEY_BUDGET) ?: return BudgetConfig()
        return try {
            JsonSource(raw).objectFields()
            BudgetConfig.fromJson(JSONObject(raw)) ?: BudgetConfig()
        } catch (_: JSONException) { BudgetConfig() }
    }

    fun saveBudget(daily: AmountEdit, monthly: AmountEdit) {
        require(daily.value != null && monthly.value != null) { "请输入有效的日预算和月预算" }
        update(KEY_BUDGET) { raw ->
            val original = raw ?: BudgetConfig().toJson().toString()
            val fields = JsonSource(original).objectFields()
            if (BudgetConfig.fromJson(JSONObject(original)) == null) throw JSONException("预算记录不完整")
            if (daily.changed == null && monthly.changed == null) return@update raw
            fun limit(key: String, edit: AmountEdit) {
                val value = edit.changed ?: return
                if (value == 0.0) fields.remove(key) else fields[key] = value.toString()
            }
            limit("dailyLimit", daily)
            limit("monthlyLimit", monthly)
            encode(fields)
        }
    }

    private fun encode(fields: Map<String, String>) = fields.entries.joinToString(",", "{", "}") {
        JSONObject.quote(it.key) + ":" + it.value
    }

    // Shared by all forms and all storage instances. apply() updates SharedPreferences memory before it returns.
    private fun update(key: String, edit: (String?) -> String?) = synchronized(editLock) {
        val latest = read(key)
        val result = edit(latest)
        if (result != null && result != latest) {
            write(key, result)
            revision.update { it + 1 }
        }
    }

    fun alertedDay(): String? = read(KEY_DAILY_ALERT)
    fun markDayAlerted(day: String) = write(KEY_DAILY_ALERT, day)
    fun alertedMonth(): String? = read(KEY_MONTHLY_ALERT)
    fun markMonthAlerted(month: String) = write(KEY_MONTHLY_ALERT, month)
}
