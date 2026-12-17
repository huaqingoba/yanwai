package dev.jev.wechatmood.ui

import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.jev.wechatmood.glass.LiquidGlassDialogBuilder
import dev.jev.wechatmood.R
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.databinding.ModelConnectionFieldsBinding
import dev.jev.wechatmood.reply.ReplyModelsClient
import dev.jev.wechatmood.reply.ReplyProvider
import dev.jev.wechatmood.reply.ReplySettings
import dev.jev.wechatmood.reply.ThinkingEffort
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

internal class ModelConnectionForm(
    private val activity: AppCompatActivity,
    private val binding: ModelConnectionFieldsBinding,
    private val scope: CoroutineScope,
    initialProvider: ReplyProvider,
    savedAsPreset: Boolean,
    load: (ReplyProvider) -> ReplySettings,
    private val effort: () -> ThinkingEffort,
    openUrl: (String) -> Unit,
    private val onDirty: () -> Unit,
    private val onBusy: (Boolean) -> Unit,
    private val reportError: (String) -> Unit,
) {
    private val draft = ModelConnectionDraft(initialProvider, savedAsPreset, load)
    val provider get() = draft.input.provider
    val presetSelected get() = !draft.editable
    private var accountModels = emptyList<ModelPreset>()
    private var busy = false
    private var rendering = false

    init {
        render()
        binding.preset.setOnClickListener {
            binding.preset.selectAll()
            binding.preset.showDropDown()
        }
        val menuFocus = binding.preset.onFocusChangeListener
        binding.preset.setOnFocusChangeListener { view, focused ->
            menuFocus?.onFocusChange(view, focused)
            if (!focused && binding.preset.text.toString() != draft.input.label) refreshMenu()
        }
        binding.editPreset.setOnClickListener {
            draft.unlock()
            updateControls()
            binding.endpoint.requestFocus()
        }
        binding.providerConsole.setOnClickListener { openUrl(provider.consoleUrl) }
        binding.fetchModels.setOnClickListener { fetchModels() }
        listOf(binding.endpoint, binding.model).forEach { field ->
            field.doAfterTextChanged {
                if (!rendering) {
                    draft.edit(binding.endpoint.text.toString(), binding.model.text.toString())
                    if (field == binding.endpoint) {
                        clearAccountModels()
                        if (binding.apiKey.text.toString() != draft.apiKey) binding.apiKey.setText(draft.apiKey)
                        showProviderHint()
                    }
                    binding.preset.setText(draft.input.label, false)
                    onDirty()
                }
            }
        }
        binding.apiKey.doAfterTextChanged {
            val key = it?.toString().orEmpty()
            if (!rendering && draft.apiKey != key) {
                draft.apiKey = key
                clearAccountModels()
                onDirty()
            }
        }
    }

    private fun refreshMenu() {
        val options = draft.options(accountModels).associateBy { it.label }
        binding.preset.setSimpleItems(options.keys.toTypedArray())
        binding.preset.setText(draft.input.label, false)
        binding.preset.setOnItemClickListener { parent, _, position, _ ->
            val label = parent.getItemAtPosition(position) as? String
            options[label]?.let(::choose)
        }
    }

    private fun choose(option: ModelPreset) {
        if (!draft.editable && draft.input == option) {
            refreshMenu()
            return
        }
        val target = draft.target(option)
        fun applySelection() {
            if (target.endpoint != draft.input.endpoint || target.provider != provider) clearAccountModels()
            draft.select(option)
            render()
            onDirty()
        }
        if (draft.needsConfirmation(target)) {
            // Material has already replaced the menu text. Restore it before any cancel/dismiss path.
            refreshMenu()
            LiquidGlassDialogBuilder(activity).setTitle("覆盖手动填写的配置？")
                .setMessage("切换到「${target.label}」会替换已填写的地址或模型。")
                .setNegativeButton("取消", null)
                .setPositiveButton("切换") { _, _ -> applySelection() }.show()
        } else applySelection()
    }

    private fun render() {
        rendering = true
        refreshMenu()
        binding.endpoint.setText(draft.input.endpoint)
        binding.model.setText(draft.input.model)
        binding.apiKey.setText(draft.apiKey)
        showProviderHint()
        clearErrors()
        updateControls()
        rendering = false
    }

    private fun showProviderHint() {
        binding.providerHint.text = provider.hint
        binding.providerConsole.visibility = if (provider.consoleUrl.isBlank()) View.GONE else View.VISIBLE
    }

    fun setBusy(value: Boolean) {
        busy = value
        updateControls()
    }

    private fun updateControls() {
        binding.presetLayout.isEnabled = !busy
        binding.keyLayout.isEnabled = !busy
        binding.fetchModels.isEnabled = !busy
        binding.endpointLayout.isEnabled = !busy && draft.editable
        binding.modelLayout.isEnabled = !busy && draft.editable
        binding.editPreset.visibility = if (draft.editable) View.GONE else View.VISIBLE
        binding.editPreset.isEnabled = !busy
    }

    private fun clearErrors() {
        binding.endpointLayout.error = null
        binding.keyLayout.error = null
        binding.modelLayout.error = null
    }

    fun read(requireModel: Boolean = true): ReplySettings? {
        clearErrors()
        if (binding.preset.text.toString() != draft.input.label) refreshMenu()
        val input = draft.input
        val missing = when {
            input.endpoint.isBlank() -> binding.endpointLayout to "请填写 API 地址"
            draft.apiKey.isBlank() -> binding.keyLayout to "请填写 API Key"
            requireModel && input.model.isBlank() -> binding.modelLayout to "请选择或填写模型 ID"
            else -> null
        }
        if (missing != null) {
            missing.first.error = missing.second
            missing.first.editText?.requestFocus()
            return null
        }
        return try {
            ReplySettings.fromInput(input.endpoint, draft.apiKey, if (requireModel) input.model else "", effort())
                .also { MoodLog.protect(it.apiKey) }
        } catch (e: IllegalArgumentException) {
            reportError(e.message.orEmpty())
            null
        }
    }

    private fun clearAccountModels() {
        binding.modelsStatus.visibility = View.GONE
        if (accountModels.isNotEmpty()) {
            accountModels = emptyList()
            refreshMenu()
        }
    }

    private fun fetchModels() {
        if (busy) return
        val settings = read(requireModel = false) ?: return
        onBusy(true)
        binding.modelsStatus.visibility = View.VISIBLE
        SettingsStatus.show(binding.modelsStatus, "正在获取账户模型列表…", R.color.status_info)
        scope.launch {
            try {
                val models = ReplyModelsClient().list(settings)
                accountModels = models.map { draft.input.copy(model = it) }
                refreshMenu()
                SettingsStatus.show(binding.modelsStatus, "已获取 ${models.size} 个账户模型，可在上方搜索或选择。", R.color.status_success)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                SettingsStatus.show(binding.modelsStatus, e.message ?: "获取失败，可重试或手动填写模型 ID", R.color.status_error)
                return@launch
            } finally {
                onBusy(false)
            }
            if (binding.root.isShown && !activity.isFinishing && !activity.isDestroyed) {
                binding.preset.requestFocus()
                binding.preset.showDropDown()
            }
        }
    }
}
