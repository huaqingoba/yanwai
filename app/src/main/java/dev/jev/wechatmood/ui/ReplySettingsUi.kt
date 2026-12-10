package dev.jev.wechatmood.ui

import android.content.Context
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import dev.jev.wechatmood.R
import dev.jev.wechatmood.core.ModulePrefs
import dev.jev.wechatmood.core.SettingsProvider
import dev.jev.wechatmood.databinding.ReplySettingsBinding
import dev.jev.wechatmood.reply.*
import kotlinx.coroutines.*

class ReplySettingsUi(private val activity: AppCompatActivity, private val binding: ReplySettingsBinding,
    private val scope: CoroutineScope, openUrl: (String) -> Unit) {
    private val prefs = activity.getSharedPreferences(ModulePrefs.FILE_NAME, Context.MODE_PRIVATE)
    private var checking = false
    private val connection: ModelConnectionForm

    init {
        val endpoint = prefs.getString(ReplySettings.KEY_ENDPOINT, "").orEmpty()
        val provider = if (endpoint.isBlank()) ReplyProvider.DEEPSEEK else
            ReplyProvider.resolve(prefs.getString(ReplyProfiles.KEY_PROVIDER, null), endpoint)
        connection = ModelConnectionForm(activity, binding.connection, scope, provider,
            prefs.getBoolean(ReplyProfiles.KEY_PRESET_SELECTED, false),
            { ReplyProfiles.load(it) { key -> prefs.getString(key, null) } },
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
    }

    private fun markDirty() {
        status("有未保存修改", R.color.status_warning)
        binding.replyResult.visibility = View.GONE
    }

    private fun save(): ReplySettings? {
        val settings = connection.read() ?: return null
        val values = ReplyProfiles.valuesToSave(connection.provider, settings) { prefs.getString(it, null) }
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
        binding.testReply.text = "正在检测…"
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
        SettingsStatus.show(binding.testReply, when (color) {
            R.color.status_success -> "连接成功 · 重新检测"
            R.color.status_error -> "连接失败 · 点击重试"
            R.color.status_info -> "正在检测…"
            else -> "保存并检测回复"
        }, color)
    }
    private fun result(text: String, error: Boolean = false) {
        binding.replyResult.visibility = View.VISIBLE; binding.replyResult.text = text
        SettingsStatus.show(binding.replyResult, text, if (error) R.color.status_error else R.color.status_neutral)
    }
}
