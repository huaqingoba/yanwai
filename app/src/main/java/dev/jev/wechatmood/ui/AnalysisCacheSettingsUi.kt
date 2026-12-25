package dev.jev.wechatmood.ui

import android.content.DialogInterface
import android.os.Bundle
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.jev.wechatmood.R
import dev.jev.wechatmood.core.AnalysisCacheLimits
import dev.jev.wechatmood.core.AnalysisHistoryLimits
import dev.jev.wechatmood.core.RetentionPickerOptions
import dev.jev.wechatmood.core.RetentionSizes
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.core.SettingsTransport
import dev.jev.wechatmood.databinding.ActivityMainBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/** Module-app UI only; all cache operations share the host's authorized settings transport. */
class AnalysisCacheSettingsUi(private val activity: AppCompatActivity, private val binding: ActivityMainBinding,
    private val scope: CoroutineScope) {
    private var busy = false
    private var historyBusy = false
    private var limits = AnalysisCacheLimits.DEFAULT
    private var historyLimits = AnalysisHistoryLimits.DEFAULT

    init {
        binding.analysisCacheCapacity.setOnClickListener { chooseCapacity() }
        binding.analysisHistoryCapacity.setOnClickListener { chooseHistoryCapacity() }
        binding.analysisCacheClearOlder.setOnClickListener { chooseAge() }
        binding.analysisCacheKeepNewest.setOnClickListener { chooseKeepCount() }
        binding.analysisCacheClearNewest.setOnClickListener { chooseClearNewest() }
    }

    fun onShown() {
        if (!busy) request("analysis_cache_stats") { render(it) }
        if (!historyBusy) request("analysis_history_settings_get") { renderHistory(it) }
    }

    private fun chooseCapacity() = chooseRetentionCapacity(RetentionPickerOptions.Kind.CACHE, limits.maxMb)

    private fun chooseHistoryCapacity() = chooseRetentionCapacity(RetentionPickerOptions.Kind.HISTORY, historyLimits.maxMb)

    private fun chooseRetentionCapacity(kind: RetentionPickerOptions.Kind, maxMb: Long) {
        if (busy || historyBusy) return
        val options = RetentionPickerOptions(kind, maxMb)
        MaterialAlertDialogBuilder(activity).setTitle(kind.title)
            .setSingleChoiceItems(options.labels.toTypedArray(), options.selectedIndex) { dialog, which ->
                dialog.dismiss()
                val selected = options.maxMbAt(which)
                if (selected == null) chooseCustomCapacity(kind, maxMb) else saveCapacity(kind, selected)
            }.setNegativeButton("取消", null).show()
    }

    private fun chooseCustomCapacity(kind: RetentionPickerOptions.Kind, maxMb: Long) {
        if (busy || historyBusy) return
        val input = EditText(activity).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            isSingleLine = true
            hint = RetentionPickerOptions.INPUT_HINT
            contentDescription = hint
            isSaveEnabled = false
            setText(RetentionSizes.gbInput(maxMb))
            selectAll()
        }
        val padding = (24 * activity.resources.displayMetrics.density).toInt()
        val content = LinearLayout(activity).apply {
            setPadding(padding, 0, padding, 0)
            addView(input, LinearLayout.LayoutParams(-1, -2))
        }
        val dialog = MaterialAlertDialogBuilder(activity).setTitle(kind.customTitle)
            .setMessage(RetentionPickerOptions.INPUT_DESCRIPTION).setView(content)
            .setNegativeButton("取消", null).setPositiveButton("保存", null).show()
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
            val selected = RetentionSizes.parseGb(input.text.toString())
            if (selected == null) {
                input.error = RetentionPickerOptions.INPUT_ERROR
                Toast.makeText(activity, RetentionPickerOptions.INPUT_ERROR, Toast.LENGTH_SHORT).show()
            } else {
                dialog.dismiss()
                saveCapacity(kind, selected)
            }
        }
    }

    private fun saveCapacity(kind: RetentionPickerOptions.Kind, maxMb: Long) {
        val method = if (kind == RetentionPickerOptions.Kind.CACHE) "analysis_cache_settings_put" else "analysis_history_settings_put"
        request(method, Bundle().apply { putLong("max_mb", maxMb) }) { response ->
            check(response.getBoolean("saved")) { "保存未完成" }
            if (kind == RetentionPickerOptions.Kind.CACHE) {
                render(response)
                status("已保存，缓存上限：${limits.summary}")
            } else {
                renderHistory(response)
                status("已保存，历史保留上限：${historyLimits.summary}")
            }
        }
    }

    private fun chooseAge() {
        if (busy || historyBusy) return
        val days = listOf(1, 7, 30, 90, 0)
        val labels = days.map { if (it == 0) "全部" else "$it 天" }
        MaterialAlertDialogBuilder(activity).setTitle("清除早于…")
            .setItems(labels.toTypedArray()) { _, which ->
                val selected = days[which]
                val target = if (selected == 0) "全部分析缓存" else "早于 $selected 天的分析缓存"
                confirm("清除${target}？", "将删除${target}。清空不影响聊天记忆、口吻、档案或话术库。",
                    "analysis_cache_clear_older", Bundle().apply { putInt("days", selected) })
            }.setNegativeButton("取消", null).show()
    }

    private fun chooseKeepCount() {
        if (busy || historyBusy) return
        val counts = listOf(500, 1000, 2000, 5000)
        val labels = counts.map { String.format(Locale.US, "%,d 条", it) }
        MaterialAlertDialogBuilder(activity).setTitle("只保留最近…")
            .setItems(labels.toTypedArray()) { _, which ->
                confirm("只保留最近 ${labels[which]}？",
                    "按最近使用时间保留 ${labels[which]}分析缓存，清除其余分析缓存；不影响聊天记忆、口吻、档案或话术库。",
                    "analysis_cache_clear_keep_newest", Bundle().apply { putInt("keep", counts[which]) })
            }.setNegativeButton("取消", null).show()
    }

    private fun chooseClearNewest() {
        if (busy || historyBusy) return
        val counts = listOf(100, 500, 1000, 5000)
        val labels = counts.map { String.format(Locale.US, "%,d 条", it) } + "自定义…"
        MaterialAlertDialogBuilder(activity).setTitle("清除最近多少条")
            .setItems(labels.toTypedArray()) { _, which ->
                val count = counts.getOrNull(which)
                if (count == null) chooseCustomClearNewestCount() else confirmClearNewest(count)
            }.setNegativeButton("取消", null).show()
    }

    private fun chooseCustomClearNewestCount() {
        if (busy || historyBusy) return
        val input = EditText(activity).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            isSingleLine = true
            hint = "要清除的条数"
            contentDescription = hint
            isSaveEnabled = false
        }
        val padding = (24 * activity.resources.displayMetrics.density).toInt()
        val content = LinearLayout(activity).apply {
            setPadding(padding, 0, padding, 0)
            addView(input, LinearLayout.LayoutParams(-1, -2))
        }
        val dialog = MaterialAlertDialogBuilder(activity).setTitle("清除最近多少条")
            .setView(content).setNegativeButton("取消", null).setPositiveButton("继续", null).show()
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
            val count = analysisCacheClearCount(input.text.toString())
            if (count == null) {
                val message = "请输入 1～1,000,000 的整数"
                input.error = message
                SettingsStatus.show(binding.analysisCacheActionStatus, message, R.color.status_error)
                Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
            } else {
                dialog.dismiss()
                confirmClearNewest(count)
            }
        }
    }

    private fun confirmClearNewest(count: Int) {
        confirm("清除最近 $count 条分析缓存？",
            "按最近使用时间删除最近的 $count 条分析缓存，其余保留；不影响聊天记忆、口吻、档案或话术库。",
            "analysis_cache_clear_newest", Bundle().apply { putInt("count", count) })
    }

    private fun confirm(title: String, message: String, method: String, extras: Bundle) {
        if (busy || historyBusy) return
        val dialog = MaterialAlertDialogBuilder(activity).setTitle(title).setMessage(message)
            .setNegativeButton("取消", null).setPositiveButton("清除") { _, _ ->
                request(method, extras) { response ->
                    check(response.getBoolean("cleared") && response.containsKey("deleted")) { "清理未完成" }
                    render(response)
                    status("已清除 ${response.getInt("deleted")} 条 · ${current(response)}")
                }
            }.show()
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).setTextColor(ContextCompat.getColor(activity, R.color.status_error))
    }

    private fun request(method: String, extras: Bundle? = null, onSuccess: (Bundle) -> Unit) {
        val history = method.startsWith("analysis_history_")
        if (if (history) historyBusy else busy) return
        if (history) historyBusy = true else busy = true
        enableActions(false)
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    runCatching { requireNotNull(SettingsTransport.call(activity, method, null, extras)) { "设置服务无响应" } }
                }
                if (activity.isFinishing || activity.isDestroyed) return@launch
                result.mapCatching(onSuccess).onFailure { error ->
                    MoodLog.e("ANALYSIS_CACHE_MANAGEMENT_FAILED method=$method", error)
                    val message = if (history) "历史容量操作失败，请重试" else "缓存操作失败，请重试"
                    SettingsStatus.show(binding.analysisCacheActionStatus, message, R.color.status_error)
                    Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
                }
            } finally {
                if (history) historyBusy = false else busy = false
                enableActions(!busy && !historyBusy)
            }
        }
    }

    private fun render(response: Bundle) {
        check(response.containsKey("count") && response.containsKey("bytes")) { "缓存统计不完整" }
        limits = AnalysisCacheLimits(response.getInt("capacity"),
            requireNotNull(RetentionSizes.readMaxMb(response.get("max_mb"))) { "缓存容量不完整" })
        binding.analysisCacheStats.text = "当前缓存：${current(response).removePrefix("当前 ")}"
        binding.analysisCacheCapacity.text = "容量上限：${limits.summary}"
    }

    private fun renderHistory(response: Bundle) {
        historyLimits = AnalysisHistoryLimits.fromMaxMb(
            requireNotNull(RetentionSizes.readMaxMb(response.get("max_mb"))) { "历史容量不完整" })
        binding.analysisHistoryCapacity.text = "历史保留上限：${historyLimits.short}"
    }

    private fun current(response: Bundle): String = String.format(Locale.US, "当前 %d 条 / %.1f MB",
        response.getInt("count"), response.getLong("bytes") / (1024.0 * 1024.0))

    private fun status(message: String) {
        SettingsStatus.show(binding.analysisCacheActionStatus, message, R.color.status_success)
        Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
    }

    private fun enableActions(enabled: Boolean) {
        binding.analysisCacheCapacity.isEnabled = enabled
        binding.analysisHistoryCapacity.isEnabled = enabled
        binding.analysisCacheClearOlder.isEnabled = enabled
        binding.analysisCacheKeepNewest.isEnabled = enabled
        binding.analysisCacheClearNewest.isEnabled = enabled
    }
}

internal fun analysisCacheClearCount(value: String): Int? =
    value.trim().toIntOrNull()?.takeIf { it in 1..1_000_000 }
