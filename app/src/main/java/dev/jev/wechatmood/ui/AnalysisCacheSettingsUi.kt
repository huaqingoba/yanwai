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
    private var limits = AnalysisCacheLimits.DEFAULT

    init {
        binding.analysisCacheCapacity.setOnClickListener { chooseCapacity() }
        binding.analysisCacheClearOlder.setOnClickListener { chooseAge() }
        binding.analysisCacheKeepNewest.setOnClickListener { chooseKeepCount() }
        binding.analysisCacheClearNewest.setOnClickListener { chooseClearNewest() }
    }

    fun onShown() {
        if (!busy) request("analysis_cache_stats") { render(it) }
    }

    private fun chooseCapacity() {
        if (busy) return
        val options = AnalysisCacheLimits.PRESETS
        MaterialAlertDialogBuilder(activity).setTitle("分析缓存容量上限")
            .setSingleChoiceItems(options.map { it.label }.toTypedArray(), options.indexOf(limits)) { dialog, which ->
                dialog.dismiss()
                val selected = options[which]
                request("analysis_cache_settings_put", Bundle().apply {
                    putInt("capacity", selected.capacity); putInt("max_mb", selected.maxMb)
                }) { response ->
                    check(response.getBoolean("saved")) { "保存未完成" }
                    render(response)
                    status("已保存，缓存上限：${limits.summary}")
                }
            }.setNegativeButton("取消", null).show()
    }

    private fun chooseAge() {
        if (busy) return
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
        if (busy) return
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
        if (busy) return
        val counts = listOf(100, 500, 1000, 5000)
        val labels = counts.map { String.format(Locale.US, "%,d 条", it) } + "自定义…"
        MaterialAlertDialogBuilder(activity).setTitle("清除最近多少条")
            .setItems(labels.toTypedArray()) { _, which ->
                val count = counts.getOrNull(which)
                if (count == null) chooseCustomClearNewestCount() else confirmClearNewest(count)
            }.setNegativeButton("取消", null).show()
    }

    private fun chooseCustomClearNewestCount() {
        if (busy) return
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
        if (busy) return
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
        if (busy) return
        busy = true
        enableActions(false)
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    runCatching { requireNotNull(SettingsTransport.call(activity, method, null, extras)) { "缓存服务无响应" } }
                }
                if (activity.isFinishing || activity.isDestroyed) return@launch
                result.mapCatching(onSuccess).onFailure { error ->
                    MoodLog.e("ANALYSIS_CACHE_MANAGEMENT_FAILED method=$method", error)
                    val message = "缓存操作失败，请重试"
                    SettingsStatus.show(binding.analysisCacheActionStatus, message, R.color.status_error)
                    Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
                }
            } finally {
                busy = false
                enableActions(true)
            }
        }
    }

    private fun render(response: Bundle) {
        check(response.containsKey("count") && response.containsKey("bytes")) { "缓存统计不完整" }
        limits = AnalysisCacheLimits(response.getInt("capacity"), response.getInt("max_mb"))
        binding.analysisCacheStats.text = "当前缓存：${current(response).removePrefix("当前 ")}"
        binding.analysisCacheCapacity.text = "容量上限：${limits.summary}"
    }

    private fun current(response: Bundle): String = String.format(Locale.US, "当前 %d 条 / %.1f MB",
        response.getInt("count"), response.getLong("bytes") / (1024.0 * 1024.0))

    private fun status(message: String) {
        SettingsStatus.show(binding.analysisCacheActionStatus, message, R.color.status_success)
        Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
    }

    private fun enableActions(enabled: Boolean) {
        binding.analysisCacheCapacity.isEnabled = enabled
        binding.analysisCacheClearOlder.isEnabled = enabled
        binding.analysisCacheKeepNewest.isEnabled = enabled
        binding.analysisCacheClearNewest.isEnabled = enabled
    }
}

internal fun analysisCacheClearCount(value: String): Int? =
    value.trim().toIntOrNull()?.takeIf { it in 1..1_000_000 }
