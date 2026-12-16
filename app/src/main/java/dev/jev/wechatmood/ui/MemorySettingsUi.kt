package dev.jev.wechatmood.ui

import android.content.Context
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.doAfterTextChanged
import dev.jev.wechatmood.R
import dev.jev.wechatmood.core.ApiCredentials
import dev.jev.wechatmood.core.ModulePrefs
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.core.SettingsProvider
import dev.jev.wechatmood.core.ThinkingEffortControl
import dev.jev.wechatmood.databinding.MemoryModelSettingsBinding
import dev.jev.wechatmood.memory.MemoryModelProbe
import dev.jev.wechatmood.memory.MemorySettings
import dev.jev.wechatmood.reply.ReplySettings
import dev.jev.wechatmood.reply.ThinkingEffort
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collect

internal class MemorySettingsUi(private val activity: AppCompatActivity,
    private val binding: MemoryModelSettingsBinding, private val scope: CoroutineScope) {
    private val prefs = activity.getSharedPreferences(ModulePrefs.FILE_NAME, Context.MODE_PRIVATE)
    private var checking = false
    private var rendering = false
    private val effortControl = ThinkingEffortControl(ModulePrefs::analysisSettings,
        { ModulePrefs.saveEffort(ModulePrefs.EffortScope.MEMORY, it) },
        effortOf = { it?.memoryEffort ?: ThinkingEffort.MINIMAL }, labelPrefix = "整理思考")

    init {
        binding.endpoint.setText(prefs.getString(MemorySettings.KEY_ENDPOINT, ""))
        binding.apiKey.setText(ApiCredentials.getString(prefs, MemorySettings.KEY_API_KEY, ""))
        binding.model.setText(prefs.getString(MemorySettings.KEY_MODEL, ""))
        binding.effort.setSimpleItems(ThinkingEffort.entries.map { it.label }.toTypedArray())
        showEffort()
        binding.effort.setOnItemClickListener { _, _, position, _ ->
            scope.launch {
                if (!effortControl.select(ThinkingEffort.entries[position]) { showEffort() })
                    result("整理档位保存失败，请重试", true)
                showEffort()
            }
        }
        binding.reuseReply.isChecked = prefs.getBoolean(MemorySettings.KEY_REUSE_REPLY, MemorySettings.DEFAULT_REUSE_REPLY)
        renderSelection()
        binding.reuseReply.setOnCheckedChangeListener { _, reuse ->
            if (rendering) return@setOnCheckedChangeListener
            val previous = !reuse
            val migrateEffort = !prefs.contains(MemorySettings.KEY_THINKING_EFFORT)
            val selectedLegacyEffort = MemorySettings.effort(reuse) { key ->
                if (key == MemorySettings.KEY_API_KEY || key == ReplySettings.KEY_API_KEY)
                    ApiCredentials.getString(prefs, key, "")
                else prefs.getString(key, null)
            }
            if (!SettingsProvider.save(activity) {
                putBoolean(MemorySettings.KEY_REUSE_REPLY, reuse)
                if (migrateEffort) putString(MemorySettings.KEY_THINKING_EFFORT, selectedLegacyEffort.name)
            }) {
                rendering = true
                binding.reuseReply.isChecked = previous
                rendering = false
                renderSelection()
                result("开关保存失败，请重试", true)
                return@setOnCheckedChangeListener
            }
            binding.memoryResult.visibility = View.GONE
            renderSelection()
        }
        listOf(binding.endpoint, binding.apiKey, binding.model).forEach { field ->
            field.doAfterTextChanged { if (!rendering) markDirty() }
        }
        binding.saveMemory.setOnClickListener { save() }
        binding.testMemory.setOnClickListener { test() }
        scope.launch { ModulePrefs.settingsSnapshots.collect { if (!effortControl.saving) showEffort() } }
    }

    private fun renderSelection() {
        val reuse = binding.reuseReply.isChecked
        binding.independentConfig.visibility = if (reuse) View.GONE else View.VISIBLE
        val configured = listOf(MemorySettings.KEY_ENDPOINT, MemorySettings.KEY_API_KEY, MemorySettings.KEY_MODEL)
            .all { !ApiCredentials.getString(prefs, it).isNullOrBlank() }
        status(when {
            reuse -> "已保存 · 沿用回复模型"
            configured -> "独立配置已保存 · 尚未检测"
            else -> "独立配置未填齐 · 当前沿用回复模型"
        }, R.color.status_neutral)
    }

    private fun markDirty() {
        status("有未保存修改", R.color.status_warning)
        binding.memoryResult.visibility = View.GONE
    }

    private fun save(): ReplySettings? {
        binding.endpointLayout.error = null
        binding.keyLayout.error = null
        binding.modelLayout.error = null
        val endpoint = binding.endpoint.text?.toString().orEmpty()
        val key = binding.apiKey.text?.toString().orEmpty()
        val model = binding.model.text?.toString().orEmpty()
        val missing = when {
            endpoint.isBlank() -> binding.endpointLayout to "请填写 API 地址"
            key.isBlank() -> binding.keyLayout to "请填写 API Key"
            model.isBlank() -> binding.modelLayout to "请填写模型 ID"
            else -> null
        }
        if (missing != null) {
            missing.first.error = missing.second
            missing.first.editText?.requestFocus()
            return null
        }
        MoodLog.protect(key)
        val settings = try { ReplySettings.fromInput(endpoint, key, model, effortControl.effort) }
        catch (e: IllegalArgumentException) { result(e.message ?: "配置无效，请检查填写内容", true); return null }
        if (!SettingsProvider.save(activity) {
            putBoolean(MemorySettings.KEY_REUSE_REPLY, false)
            putString(MemorySettings.KEY_ENDPOINT, settings.endpoint)
            putString(MemorySettings.KEY_API_KEY, settings.apiKey)
            putString(MemorySettings.KEY_MODEL, settings.model)
            putString(MemorySettings.KEY_THINKING_EFFORT, effortControl.effort.name)
        }) {
            result("配置保存失败，请重试", true)
            return null
        }
        rendering = true
        binding.endpoint.setText(settings.endpoint)
        rendering = false
        binding.memoryResult.visibility = View.GONE
        status("独立配置已保存 · 尚未检测", R.color.status_neutral)
        return settings
    }

    private fun test() {
        if (checking) return
        val settings = save() ?: return
        setBusy(true)
        status("正在检测整理与报告模型", R.color.status_info)
        result("正在发送示例文字，不读取微信消息。")
        scope.launch {
            try {
                val preview = MemoryModelProbe.test(settings)
                status("整理与报告模型连接成功", R.color.status_success)
                result("示例口吻整理：\n$preview\n\n接口和整理格式可用；未修改现有口吻、档案或报告。")
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                status("检测失败", R.color.status_error)
                result(e.message ?: "检测失败，请重试", true)
            } finally { setBusy(false) }
        }
    }

    private fun setBusy(busy: Boolean) {
        checking = busy
        binding.reuseReply.isEnabled = !busy
        listOf(binding.endpointLayout, binding.keyLayout, binding.modelLayout,
            binding.saveMemory, binding.testMemory).forEach { it.isEnabled = !busy }
        binding.effortLayout.isEnabled = !busy && !effortControl.saving
        binding.progressMemory.visibility = if (busy) View.VISIBLE else View.GONE
        showEffort()
    }

    private fun showEffort() {
        binding.effort.setSimpleItems(ThinkingEffort.entries.map { it.label }.toTypedArray())
        binding.effort.setText(if (effortControl.saving) "正在保存…" else effortControl.effort.label, false)
        binding.effort.isEnabled = !checking && !effortControl.saving
    }

    private fun status(text: String, color: Int) = SettingsStatus.show(binding.memoryStatus, text, color)

    private fun result(text: String, error: Boolean = false) {
        binding.memoryResult.visibility = View.VISIBLE
        SettingsStatus.show(binding.memoryResult, MoodLog.sanitize(text), if (error) R.color.status_error else R.color.status_neutral)
    }
}
