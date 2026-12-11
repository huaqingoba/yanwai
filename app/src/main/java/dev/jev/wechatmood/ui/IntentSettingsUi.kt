package dev.jev.wechatmood.ui

import android.content.Context
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import dev.jev.wechatmood.R
import dev.jev.wechatmood.core.*
import dev.jev.wechatmood.databinding.IntentSettingsBinding
import dev.jev.wechatmood.databinding.AnalysisModelSettingsBinding
import dev.jev.wechatmood.reply.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect

class IntentSettingsUi(private val activity: AppCompatActivity, private val binding: IntentSettingsBinding,
    private val modelBinding: AnalysisModelSettingsBinding,
    private val scope: CoroutineScope, openUrl: (String) -> Unit, openReplySettings: () -> Unit, openModels: () -> Unit,
    private val routeChanged: (EmotionSource) -> Unit) {
    private val prefs = activity.getSharedPreferences(ModulePrefs.FILE_NAME, Context.MODE_PRIVATE)
    private var route = IntentRoute.resolve(prefs.getString(IntentSettings.KEY_ROUTE, null))
    private var emotion = EmotionSettings.load { prefs.getString(it, null) }
    private var effort = ReplySettings.readEffort { prefs.getString(it, null) }
    private var effortDirty = false
    private var busy = false
    private var testedFingerprint: String? = null
    private val connection: ModelConnectionForm

    init {
        val endpoint = prefs.getString(IntentSettings.KEY_ENDPOINT, "").orEmpty()
        val provider = if (endpoint.isBlank()) ReplyProvider.DEEPSEEK else
            ReplyProvider.resolve(prefs.getString(IntentProfiles.KEY_PROVIDER, null), endpoint)
        connection = ModelConnectionForm(activity, modelBinding.connection, scope, provider,
            prefs.getBoolean(IntentProfiles.KEY_PRESET_SELECTED, false),
            { IntentProfiles.load(it) { key -> ApiCredentials.getString(prefs, key) } },
            { effort }, openUrl, ::dirty, ::setBusy, { result(it, true) })
        binding.emotionSource.setSimpleItems(arrayOf("决策模型（JEV）", "智能模型（LLM）"))
        binding.configSource.setSimpleItems(arrayOf("独立分析模型", "复用回复模型"))
        binding.intentRoute.setSimpleItems(arrayOf("决策模型（JEV）", "智能模型（LLM）"))
        binding.thinkingEffort.setSimpleItems(ThinkingEffort.entries.map {
            if (it == ThinkingEffort.MINIMAL) "最低（默认）" else it.label
        }.toTypedArray())
        showEffort()
        scope.launch {
            ModulePrefs.settingsSnapshots.collect { snapshot ->
                if (!effortDirty && snapshot != null) { effort = snapshot.reply.effort; showEffort() }
            }
        }
        binding.reuseContext.isChecked = emotion.reuseContext
        binding.reuseContext.setOnCheckedChangeListener { _, checked ->
            emotion = emotion.copy(reuseContext = checked)
            status("有未保存修改", R.color.status_warning)
        }
        binding.emotionSource.setText(if (emotion.source == EmotionSource.LLM) "智能模型（LLM）" else "决策模型（JEV）", false)
        binding.configSource.setText(if (emotion.reuseReply) "复用回复模型" else "独立分析模型", false)
        binding.intentRoute.setText(if (route == IntentRoute.LLM) "智能模型（LLM）" else "决策模型（JEV）", false)
        showRoute()
        status("已保存的分析方式", R.color.status_neutral)
        modelStatus("尚未检测", R.color.status_neutral)
        binding.emotionSource.setOnItemClickListener { _, _, position, _ ->
            emotion = emotion.copy(source = if (position == 1) EmotionSource.LLM else EmotionSource.JEV)
            showRoute(); status("有未保存修改", R.color.status_warning)
        }
        binding.configSource.setOnItemClickListener { _, _, position, _ ->
            emotion = emotion.copy(reuseReply = position == 1)
            showRoute(); status("有未保存修改", R.color.status_warning)
        }
        binding.intentRoute.setOnItemClickListener { _, _, position, _ ->
            route = if (position == 1) IntentRoute.LLM else IntentRoute.JEV
            showRoute(); status("有未保存修改", R.color.status_warning)
        }
        binding.thinkingEffort.setOnItemClickListener { _, _, position, _ ->
            effort = ThinkingEffort.entries[position]
            effortDirty = true
            dirty(); status("有未保存修改", R.color.status_warning)
        }
        binding.saveIntent.setOnClickListener {
            if (save()) {
                android.widget.Toast.makeText(activity, "分析设置已保存", android.widget.Toast.LENGTH_SHORT).show()
            }
        }
        modelBinding.testSelected.setOnClickListener { test() }
        binding.editReplyConfig.setOnClickListener { openReplySettings() }
        binding.openModelSettings.setOnClickListener { openModels() }
    }

    private fun showRoute() {
        val pure = emotion.source == EmotionSource.LLM
        binding.configSourceLayout.visibility = if (pure) View.VISIBLE else View.GONE
        binding.reusedConfigPanel.visibility = if (pure && emotion.reuseReply) View.VISIBLE else View.GONE
        renderSharedConfig()
        binding.intentRouteLayout.visibility = if (pure) View.GONE else View.VISIBLE
        binding.reuseContext.visibility = if (pure || route == IntentRoute.LLM) View.VISIBLE else View.GONE
        binding.routeHint.visibility = if (pure) View.GONE else View.VISIBLE
        binding.emotionHint.text = if (pure) "判断文字表达的情绪，仅供参考。" else "给出情绪概率，仅供参考。"
        binding.routeHint.text = if (route == IntentRoute.JEV) "从内置选项快速判断，只需要 JEV。" else "JEV 判断情绪，LLM 结合前文补充解读。"
        routeChanged(emotion.source)
    }

    private fun dirty() {
        testedFingerprint = null
        modelStatus("有未保存修改 · 保存后用于微信", R.color.status_warning)
        modelBinding.intentResult.visibility = View.GONE
    }

    private fun save(): Boolean {
        if (!SettingsProvider.save(activity) {
            putString(IntentSettings.KEY_ROUTE, route.id)
            putString(EmotionSettings.KEY_SOURCE, emotion.source.id)
            putString(EmotionSettings.KEY_REUSE_REPLY, emotion.reuseReply.toString())
            putString(EmotionSettings.KEY_REUSE_CONTEXT, emotion.reuseContext.toString())
            // An untouched page must not overwrite a newer drawer selection with its old field.
            if (effortDirty) ReplySettings.saveEffort(effort) { key, value -> putString(key, value) }
        }) { status("保存失败，请重试", R.color.status_error); return false }
        ModulePrefs.reload(force = true)
        effortDirty = false
        effort = ReplySettings.readEffort { prefs.getString(it, null) }
        showEffort()
        status("分析方式已保存", R.color.status_success)
        renderSharedConfig()
        routeChanged(emotion.source)
        return true
    }

    private fun saveModel(): ReplySettings? {
        val settings = connection.read() ?: return null
        val values = IntentProfiles.valuesToSave(connection.provider, settings) { ApiCredentials.getString(prefs, it) }
        if (!SettingsProvider.save(activity) {
            values.forEach { (key, value) ->
                if (key != ReplySettings.KEY_THINKING_EFFORT || effortDirty) putString(key, value)
            }
            putBoolean(IntentProfiles.KEY_PRESET_SELECTED, connection.presetSelected)
        }) {
            result("保存失败，请重试", true); return null
        }
        ModulePrefs.reload(force = true)
        effortDirty = false
        effort = ReplySettings.readEffort { prefs.getString(it, null) }
        showEffort()
        renderSharedConfig()
        return ReplySettings.fromStoredInput(settings.endpoint, settings.apiKey, settings.model, effort, settings.variants)
    }

    private fun savedModelFingerprint(): String {
        val saved = IntentSettings.load { ApiCredentials.getString(prefs, it) }.llm
        return AnalysisCacheKey.digest("analysis-connection", ModulePrefs.analysisSettings()?.generation.orEmpty(), saved.endpoint, saved.apiKey, saved.model, saved.effort.name)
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
                val mood = ReplyHttpClient().request(settings,
                    dev.jev.wechatmood.analysis.LlmEmotionProtocol.payload(input, settings),
                    dev.jev.wechatmood.analysis.LlmEmotionProtocol::parse)
                if (savedModelFingerprint() != fingerprint) return@launch
                testedFingerprint = fingerprint
                modelStatus("分析模型连接成功", R.color.status_success)
                result(mood.detail)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (savedModelFingerprint() != fingerprint) return@launch
                testedFingerprint = fingerprint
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
        if (!effortDirty) {
            effort = ReplySettings.readEffort { prefs.getString(it, null) }
            showEffort()
        }
        renderSharedConfig()
        if (testedFingerprint != null && testedFingerprint != savedModelFingerprint()) {
            testedFingerprint = null
            modelStatus("配置已变化 · 请重新检测", R.color.status_warning)
            modelBinding.intentResult.visibility = View.GONE
        }
    }

    private fun showEffort() {
        binding.thinkingEffort.setText(if (effort == ThinkingEffort.MINIMAL) "最低（默认）" else effort.label, false)
    }

    private fun renderSharedConfig() {
        val shared = ModulePrefs.replySettings()
        val saved = ModulePrefs.analysisSettings()
        val llmNeeded = emotion.source == EmotionSource.LLM || route == IntentRoute.LLM
        val llm = if (emotion.source == EmotionSource.LLM && emotion.reuseReply) shared else saved?.intent?.llm
        val missing = buildList {
            if (emotion.source == EmotionSource.JEV && saved?.api?.isConfigured != true) add("JEV")
            if (llmNeeded && llm?.isConfigured != true) add("LLM")
        }
        binding.connectionSummary.text = if (missing.isEmpty()) "所需连接已配置，可进入模型页查看或检测。" else "还需配置：" + missing.joinToString("、")
        binding.connectionSummary.setTextColor(androidx.core.content.ContextCompat.getColor(activity, if (missing.isEmpty()) R.color.text_secondary else R.color.status_warning))
        SettingsStatus.show(binding.reusedConfigStatus,
            if (shared.isConfigured) "当前复用：${shared.model}" else "回复模型尚未配置",
            if (shared.isConfigured) R.color.status_neutral else R.color.status_warning)
    }

    private fun setBusy(value: Boolean) {
        busy = value
        connection.setBusy(value)
        modelBinding.testSelected.isEnabled = !value
        modelBinding.progressIntent.visibility = if (value) View.VISIBLE else View.GONE
    }
    private fun modelStatus(text: String, color: Int) {
        SettingsStatus.show(modelBinding.modelStatus, text, color)
    }
    private fun status(text: String, color: Int) {
        SettingsStatus.show(binding.intentStatus, text, color)
    }
    private fun result(text: String, error: Boolean = false) {
        modelBinding.intentResult.text = text; modelBinding.intentResult.visibility = View.VISIBLE
        SettingsStatus.show(modelBinding.intentResult, text, if (error) R.color.status_error else R.color.status_neutral)
    }
}
