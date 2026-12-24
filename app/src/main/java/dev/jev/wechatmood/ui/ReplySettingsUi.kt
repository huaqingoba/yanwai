package dev.jev.wechatmood.ui

import android.content.Context
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import dev.jev.wechatmood.R
import dev.jev.wechatmood.core.ModulePrefs
import dev.jev.wechatmood.core.ApiCredentials
import dev.jev.wechatmood.core.SettingsProvider
import dev.jev.wechatmood.databinding.ReplySettingsBinding
import dev.jev.wechatmood.reply.*
import kotlinx.coroutines.*

class ReplySettingsUi(private val activity: AppCompatActivity, private val binding: ReplySettingsBinding,
    private val scope: CoroutineScope, openUrl: (String) -> Unit) {
    private val prefs = activity.getSharedPreferences(ModulePrefs.FILE_NAME, Context.MODE_PRIVATE)
    private var checking = false
    private var checkingPolish = false
    private val connection: ModelConnectionForm

    init {
        val endpoint = prefs.getString(ReplySettings.KEY_ENDPOINT, "").orEmpty()
        val provider = if (endpoint.isBlank()) ReplyProvider.DEEPSEEK else
            ReplyProvider.resolve(prefs.getString(ReplyProfiles.KEY_PROVIDER, null), endpoint)
        connection = ModelConnectionForm(activity, binding.connection, scope, provider,
            prefs.getBoolean(ReplyProfiles.KEY_PRESET_SELECTED, false),
            { ReplyProfiles.load(it) { key -> ApiCredentials.getString(prefs, key) } },
            { ReplySettings.readEffort { prefs.getString(it, null) } }, openUrl, ::markDirty, ::setBusy,
            { result(it, true) })
        status(if (prefs.getString(ReplySettings.KEY_MODEL, "").isNullOrBlank()) "尚未配置" else "已保存 · 尚未检测", R.color.status_neutral)
        binding.saveReply.setOnClickListener {
            save()?.let {
                binding.replyResult.visibility = View.GONE
                android.widget.Toast.makeText(activity, "回复配置已保存", android.widget.Toast.LENGTH_SHORT).show()
            }
        }
        binding.testReply.setOnClickListener { test() }
        bindPolishSettings()
    }

    private fun markDirty() {
        status("有未保存修改", R.color.status_warning)
        binding.replyResult.visibility = View.GONE
    }

    private fun save(): ReplySettings? {
        val settings = connection.read() ?: return null
        val values = ReplyProfiles.valuesToSave(connection.provider, settings) { ApiCredentials.getString(prefs, it) }
        val saved = SettingsProvider.save(activity) {
            values.forEach { (key, value) -> putString(key, value) }
            putBoolean(ReplyProfiles.KEY_PRESET_SELECTED, connection.presetSelected)
            putBoolean(ReplySettings.KEY_CONSENT, true) // Compatibility with older running host processes.
        }
        if (!saved) { result("保存失败，请重试", true); return null }
        ModulePrefs.reload(force = true)
        status("已保存 · 可在微信中手动生成", R.color.status_neutral)
        return settings
    }

    private fun test() {
        if (checking) return
        val settings = save() ?: return
        setBusy(true)
        status("正在检测回复", R.color.status_info)
        result("使用示例聊天和相关知识资料检测，不读取微信消息。")
        scope.launch {
            try {
                val example = ReplyContext("sample", listOf(
                    ReplyMessage(1, "我", System.currentTimeMillis() - 60000, "最近忙完了，周末想出去走走。"),
                    ReplyMessage(2, "对方", System.currentTimeMillis(), "好呀，你有什么想去的地方吗？")))
                val knowledge = withContext(Dispatchers.IO) { ReplyKnowledge.forChat(activity, example) }
                val suggestion = ReplyHttpClient().generate(settings, example, "想去公园", "自然简短", knowledge)
                status("回复连接成功 · 可手动生成", R.color.status_success)
                val preview = suggestion.parts.mapIndexed { index, text -> "${index + 1}. $text" }.joinToString("\n\n")
                result("示例回复（${suggestion.parts.size} 条）：\n$preview\n\n${suggestion.reason}\n\n接口和回复格式可用，聊天入口请在微信中体验。")
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { status("检测失败", R.color.status_error); result(e.message ?: "检测失败，请重试", true) }
            finally { setBusy(false) }
        }
    }
    private fun setBusy(busy: Boolean) {
        checking = busy
        connection.setBusy(busy)
        binding.saveReply.isEnabled = !busy
        binding.testReply.isEnabled = !busy
        binding.progressReply.visibility = if (busy) View.VISIBLE else View.GONE
    }
    private fun status(text: String, color: Int) {
        SettingsStatus.show(binding.replyStatus, text, color)
    }
    private fun result(text: String, error: Boolean = false) {
        binding.replyResult.visibility = View.VISIBLE; binding.replyResult.text = text
        SettingsStatus.show(binding.replyResult, text, if (error) R.color.status_error else R.color.status_neutral)
    }

    private fun bindPolishSettings() {
        val fields = binding.polishSettings
        val config = PolishConfig.load(
            read = { key -> if (key == PolishConfig.KEY_JEV_KEY) ApiCredentials.getString(prefs, key, "")
                else prefs.getString(key, null) },
            readBoolean = { key, default -> runCatching { prefs.getBoolean(key, default) }.getOrDefault(default) },
            readInt = { key, default -> runCatching { prefs.getInt(key, default) }.getOrDefault(default) },
        )
        fields.polishVariantCount.setAdapter(android.widget.ArrayAdapter(activity,
            android.R.layout.simple_list_item_1, (PolishConfig.MIN_VARIANTS..PolishConfig.MAX_VARIANTS).map(Int::toString)))
        fields.polishPreset.setAdapter(android.widget.ArrayAdapter(activity,
            android.R.layout.simple_list_item_1, PolishConfig.PRESETS.keys.toList()))
        fields.polishEnabled.isChecked = config.enabled
        fields.polishDirectSend.isChecked = config.directSend
        fields.polishVariantCount.setText(config.variantCount.toString(), false)
        fields.polishPreset.setText(config.preset, false)
        fields.polishPrompt.setText(config.prompt)
        fields.polishJevEnabled.isChecked = config.jevEnabled
        fields.polishJevEndpoint.setText(config.jevEndpoint)
        fields.polishJevModel.setText(config.jevModel)
        fields.polishJevKey.setText(config.jevKey)
        fields.polishSave.setOnClickListener {
            if (savePolish() != null) android.widget.Toast.makeText(activity,
                "发送前润色配置已保存", android.widget.Toast.LENGTH_SHORT).show()
        }
        fields.polishTest.setOnClickListener { testPolish() }
    }

    private fun readPolishConfig(): PolishConfig {
        val fields = binding.polishSettings
        return PolishConfig(
            enabled = fields.polishEnabled.isChecked,
            directSend = fields.polishDirectSend.isChecked,
            variantCount = fields.polishVariantCount.text?.toString()?.toIntOrNull() ?: PolishConfig.DEFAULT_VARIANTS,
            prompt = fields.polishPrompt.text?.toString().orEmpty(),
            preset = fields.polishPreset.text?.toString().orEmpty(),
            jevEnabled = fields.polishJevEnabled.isChecked,
            jevEndpoint = fields.polishJevEndpoint.text?.toString().orEmpty(),
            jevKey = fields.polishJevKey.text?.toString().orEmpty(),
            jevModel = fields.polishJevModel.text?.toString().orEmpty(),
        ).normalized()
    }

    private fun savePolish(): PolishConfig? {
        val config = readPolishConfig()
        val saved = SettingsProvider.save(activity) {
            putBoolean(PolishConfig.KEY_ENABLED, config.enabled)
            putBoolean(PolishConfig.KEY_DIRECT_SEND, config.directSend)
            putInt(PolishConfig.KEY_VARIANT_COUNT, config.variantCount)
            putString(PolishConfig.KEY_PROMPT, config.prompt)
            putString(PolishConfig.KEY_PRESET, config.preset)
            putBoolean(PolishConfig.KEY_JEV_ENABLED, config.jevEnabled)
            putString(PolishConfig.KEY_JEV_ENDPOINT, config.jevEndpoint)
            putString(PolishConfig.KEY_JEV_KEY, config.jevKey)
            putString(PolishConfig.KEY_JEV_MODEL, config.jevModel)
        }
        if (!saved) {
            polishResult("润色配置保存失败，请重试", true)
            return null
        }
        ModulePrefs.reload(force = true)
        return config
    }

    private fun testPolish() {
        val fields = binding.polishSettings
        if (checkingPolish) return
        val config = savePolish() ?: return
        checkingPolish = true
        fields.polishTest.isEnabled = false
        fields.polishSave.isEnabled = false
        fields.polishProgress.visibility = View.VISIBLE
        SettingsStatus.show(fields.polishStatus, "正在发送固定示例测试 JEV", R.color.status_info)
        polishResult("测试只发送固定示例，不读取或发送微信消息。", false)
        scope.launch {
            try {
                val message = ReplyPolish().testJev(config)
                SettingsStatus.show(fields.polishStatus, "JEV 测试完成", R.color.status_success)
                polishResult(message)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                SettingsStatus.show(fields.polishStatus, "JEV 测试失败", R.color.status_error)
                polishResult(error.message ?: "JEV 测试失败，请检查地址、模型 ID 和 Key", true)
            } finally {
                checkingPolish = false
                fields.polishTest.isEnabled = true
                fields.polishSave.isEnabled = true
                fields.polishProgress.visibility = View.GONE
            }
        }
    }

    private fun polishResult(text: String, error: Boolean = false) {
        val view = binding.polishSettings.polishResult
        view.visibility = View.VISIBLE
        view.text = text
        SettingsStatus.show(view, text, if (error) R.color.status_error else R.color.status_neutral)
    }
}
