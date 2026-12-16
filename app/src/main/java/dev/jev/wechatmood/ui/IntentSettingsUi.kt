package dev.jev.wechatmood.ui

import android.content.Context
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import dev.jev.wechatmood.R
import dev.jev.wechatmood.analysis.LlmEmotionProtocol
import dev.jev.wechatmood.core.AnalysisInput
import dev.jev.wechatmood.core.IntentProfiles
import dev.jev.wechatmood.core.IntentSettings
import dev.jev.wechatmood.core.ModulePrefs
import dev.jev.wechatmood.core.SettingsProvider
import dev.jev.wechatmood.core.ThinkingEffortControl
import dev.jev.wechatmood.core.ContextMessage
import dev.jev.wechatmood.databinding.AnalysisModelSettingsBinding
import dev.jev.wechatmood.databinding.IntentSettingsBinding
import dev.jev.wechatmood.reply.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/** Analysis options and connection are always the single analysis-model path. */
class IntentSettingsUi(private val activity: AppCompatActivity, private val binding: IntentSettingsBinding,
    private val modelBinding: AnalysisModelSettingsBinding, private val scope: CoroutineScope,
    openUrl: (String) -> Unit, private val openModels: () -> Unit) {
    private val prefs = activity.getSharedPreferences(ModulePrefs.FILE_NAME, Context.MODE_PRIVATE)
    private var reuseContext = prefs.getString(dev.jev.wechatmood.core.EmotionSettings.KEY_REUSE_CONTEXT, "false") == "true"
    private var busy = false
    private var testedFingerprint: String? = null
    private val effortControl = ThinkingEffortControl(ModulePrefs::analysisSettings,
        { ModulePrefs.saveEffort(ModulePrefs.EffortScope.ANALYSIS, it) },
        effortOf = { it?.intent?.llm?.effort ?: ThinkingEffort.MINIMAL }, labelPrefix = "分析思考")
    private val connection: ModelConnectionForm

    init {
        val endpoint = prefs.getString(IntentSettings.KEY_ENDPOINT, "").orEmpty()
        val provider = if (endpoint.isBlank()) ReplyProvider.DEEPSEEK else
            ReplyProvider.resolve(prefs.getString(IntentProfiles.KEY_PROVIDER, null), endpoint)
        connection = ModelConnectionForm(activity, modelBinding.connection, scope, provider,
            prefs.getBoolean(IntentProfiles.KEY_PRESET_SELECTED, false),
            { IntentProfiles.load(it) { key -> dev.jev.wechatmood.core.ApiCredentials.getString(prefs, key) } },
            { ModulePrefs.analysisSettings()?.intent?.llm?.effort ?: ReplySettings.readEffort { prefs.getString(it, null) } },
            openUrl, ::dirty, ::setBusy, { result(it, true) })
        binding.thinkingEffort.setSimpleItems(ThinkingEffort.entries.map { it.label }.toTypedArray())
        showEffort()
        binding.reuseContext.isChecked = reuseContext
        binding.reuseContext.setOnCheckedChangeListener { _, checked ->
            reuseContext = checked
            status("有未保存修改", R.color.status_warning)
        }
        binding.saveIntent.setOnClickListener {
            if (SettingsProvider.save(activity) {
                    putString(dev.jev.wechatmood.core.EmotionSettings.KEY_REUSE_CONTEXT, reuseContext.toString())
                }) {
                ModulePrefs.reload(force = true)
                status("分析选项已保存", R.color.status_success)
            } else status("保存失败，请重试", R.color.status_error)
        }
        binding.thinkingEffort.setOnItemClickListener { _, _, position, _ ->
            val picked = ThinkingEffort.entries[position]
            scope.launch {
                if (!effortControl.select(picked) { showEffort() }) {
                    android.widget.Toast.makeText(activity, "分析档位保存失败，请重试", android.widget.Toast.LENGTH_SHORT).show()
                }
                showEffort()
            }
        }
        modelBinding.testSelected.setOnClickListener { test() }
        binding.openModelSettings.setOnClickListener { openModels() }
        status("分析模型只用于意图与情绪分析", R.color.status_neutral)
        modelStatus("尚未检测", R.color.status_neutral)
        scope.launch {
            ModulePrefs.settingsSnapshots.collect { if (!effortControl.saving) showEffort() }
        }
    }

    private fun dirty() {
        testedFingerprint = null
        modelStatus("有未保存修改 · 保存后用于微信", R.color.status_warning)
        modelBinding.intentResult.visibility = View.GONE
    }

    private fun saveModel(): ReplySettings? {
        val settings = connection.read() ?: return null
        val values = IntentProfiles.valuesToSave(connection.provider, settings) {
            dev.jev.wechatmood.core.ApiCredentials.getString(prefs, it)
        }
        if (!SettingsProvider.save(activity) {
                values.forEach { (key, value) ->
                    if (key != ReplySettings.KEY_THINKING_EFFORT && key != IntentSettings.KEY_THINKING_EFFORT)
                        putString(key, value)
                }
                putBoolean(IntentProfiles.KEY_PRESET_SELECTED, connection.presetSelected)
                putString(dev.jev.wechatmood.core.EmotionSettings.KEY_REUSE_CONTEXT, reuseContext.toString())
            }) {
            result("保存失败，请重试", true); return null
        }
        ModulePrefs.reload(force = true)
        return IntentSettings.load { key ->
            if (key == IntentSettings.KEY_API_KEY) dev.jev.wechatmood.core.ApiCredentials.getString(prefs, key)
            else prefs.getString(key, null)
        }.llm
    }

    private fun savedModelFingerprint(): String {
        val saved = ModulePrefs.analysisSettings()?.intent?.llm ?: ReplySettings.empty()
        return dev.jev.wechatmood.core.AnalysisCacheKey.digest("analysis-connection", ModulePrefs.analysisSettings()?.generation.orEmpty(),
            saved.endpoint, saved.apiKey, saved.model, saved.effort.name)
    }

    private fun test() {
        if (busy) return
        val settings = saveModel() ?: return
        val fingerprint = savedModelFingerprint()
        setBusy(true)
        modelStatus("正在检测分析模型…", R.color.status_info)
        result("使用示例聊天检测，不读取微信消息。")
        scope.launch {
            try {
                val input = AnalysisInput("睡吧睡吧", "sample", listOf(ContextMessage("我", "累了一天，终于躺下了。")))
                val mood = ReplyHttpClient().request(settings, LlmEmotionProtocol.payload(input, settings), LlmEmotionProtocol::parse)
                if (savedModelFingerprint() != fingerprint) return@launch
                modelStatus("分析模型连接成功", R.color.status_success)
                result(mood.detail)
                testedFingerprint = fingerprint
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (savedModelFingerprint() != fingerprint) return@launch
                modelStatus("分析模型连接失败", R.color.status_error)
                result(e.message ?: "检测失败，请重试", true)
            } finally {
                setBusy(false)
                if (savedModelFingerprint() != fingerprint) {
                    testedFingerprint = null
                    modelStatus("配置已变化 · 请重新检测", R.color.status_warning)
                    modelBinding.intentResult.visibility = View.GONE
                }
            }
        }
    }

    fun onShown() {
        showEffort()
        if (testedFingerprint != null && testedFingerprint != savedModelFingerprint()) {
            testedFingerprint = null
            modelStatus("配置已变化 · 请重新检测", R.color.status_warning)
            modelBinding.intentResult.visibility = View.GONE
        }
    }

    private fun showEffort() {
        binding.thinkingEffort.setText(if (effortControl.saving) "正在保存…" else effortControl.effort.label, false)
        binding.thinkingEffort.isEnabled = !effortControl.saving
    }

    private fun setBusy(value: Boolean) {
        busy = value
        connection.setBusy(value)
        modelBinding.testSelected.isEnabled = !value
        modelBinding.progressIntent.visibility = if (value) View.VISIBLE else View.GONE
    }
    private fun status(text: String, color: Int) = SettingsStatus.show(binding.intentStatus, text, color)
    private fun modelStatus(text: String, color: Int) = SettingsStatus.show(modelBinding.modelStatus, text, color)
    private fun result(text: String, error: Boolean = false) {
        modelBinding.intentResult.text = text
        modelBinding.intentResult.visibility = View.VISIBLE
        SettingsStatus.show(modelBinding.intentResult, text,
            if (error) R.color.status_error else R.color.status_neutral)
    }
}
