package dev.jev.wechatmood.ui

import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.jev.wechatmood.R
import dev.jev.wechatmood.core.ModulePrefs
import dev.jev.wechatmood.core.SettingsProvider
import dev.jev.wechatmood.databinding.VoiceProfileBinding
import dev.jev.wechatmood.memory.ContactLearning
import dev.jev.wechatmood.memory.ConversationQueue
import dev.jev.wechatmood.memory.LearningTrack
import dev.jev.wechatmood.memory.MemoryStorage
import dev.jev.wechatmood.memory.VoiceGeneralStyle
import dev.jev.wechatmood.reply.VoiceStyleStudy
import kotlinx.coroutines.*

/**
 * 设置页「口吻与档案」：总开关 + 两个入口（口吻 / 用户档案）+ 联系人列表。
 *
 * 全部读写都在模块进程完成（[MemoryStorage]），报告里说明的「清空」「积累开关」「立即整理口吻」
 * 都在这里落地；宿主只通过 SettingsProvider 的只读通道拿口吻文本。
 */
class VoiceProfileUi(private val activity: AppCompatActivity, private val binding: VoiceProfileBinding,
    private val scope: CoroutineScope, private val reveal: (View) -> Unit) {
    private var mode = LearningTrack.STYLE
    private var records = emptyList<MemoryStorage.Contact>()
    private var busy = false
    private var syncingSwitch = false
    private var load: Job? = null

    init {
        binding.voiceLearningSwitch.setSaveEnabled(false)
        binding.voiceLearningSwitch.setOnCheckedChangeListener { _, value ->
            if (!syncingSwitch) setLearning(value)
        }
        binding.voiceStyleEntry.setOnClickListener {
            mode = LearningTrack.STYLE
            onShown()
            reveal(binding.voiceListTitle)
        }
        binding.voiceProfileEntry.setOnClickListener {
            mode = LearningTrack.PROFILE
            onShown()
            reveal(binding.voiceListTitle)
        }
        binding.voiceRefresh.setOnClickListener { onShown() }
        binding.voiceClearAll.setOnClickListener { confirmClearAll() }
        binding.voiceStyleThreshold.setOnClickListener { chooseThreshold(LearningTrack.STYLE) }
        binding.voiceProfileThreshold.setOnClickListener { chooseThreshold(LearningTrack.PROFILE) }
        binding.voiceGeneralStyle.setOnClickListener { editGeneralStyle() }
    }

    fun onShown() {
        if (busy) return
        load?.cancel()
        load = scope.launch {
            binding.voiceProgress.visibility = View.VISIBLE
            try {
                syncingSwitch = true
                try {
                    binding.voiceLearningSwitch.isChecked = withContext(Dispatchers.IO) { MemoryStorage.enabled(activity) }
                } finally {
                    syncingSwitch = false
                }
                records = withContext(Dispatchers.IO) { MemoryStorage.contacts(activity, mode) }
                applyThresholds(
                    style = withContext(Dispatchers.IO) { ContactLearning.threshold(activity, LearningTrack.STYLE) },
                    profile = withContext(Dispatchers.IO) { ContactLearning.threshold(activity, LearningTrack.PROFILE) },
                )
                render()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                syncingSwitch = false
                status("读取失败，点击「刷新列表」重试。", R.color.status_error)
            } finally {
                binding.voiceProgress.visibility = View.GONE
            }
        }
    }

    private fun setLearning(value: Boolean) {
        if (busy) return
        setBusy(true)
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    MemoryStorage.enable(activity, value)
                    // 快照里带 conversation_learning：立即推给微信，宿主不用重启就能停/开始采集。
                    SettingsProvider.save(activity) {}
                }
                ModulePrefs.reload(force = true)
                records = withContext(Dispatchers.IO) { MemoryStorage.contacts(activity, mode) }
                render()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                syncingSwitch = true
                try {
                    binding.voiceLearningSwitch.isChecked = withContext(Dispatchers.IO) { MemoryStorage.enabled(activity) }
                } finally {
                    syncingSwitch = false
                }
                status("开关保存失败，请重试。", R.color.status_error)
            } finally {
                setBusy(false)
                renderHint()
            }
        }
    }

    private fun renderHint() {
        val enabled = binding.voiceLearningSwitch.isChecked
        status(
            if (enabled) "已开启总开关。还需要在下面为具体聊天打开「积累」，只有这些聊天会进入待整理队列。"
            else "总开关已关闭：不会读取、保存或上传任何聊天内容。",
            if (enabled) R.color.status_success else R.color.status_neutral,
            binding.voiceLearningHint,
        )
    }

    private fun render() {
        renderHint()
        binding.voiceListTitle.text = if (mode == LearningTrack.STYLE) "各聊天的口吻" else "各聊天的用户档案"
        binding.voiceList.removeAllViews()
        val visible = records.sortedWith(compareByDescending<MemoryStorage.Contact> { it.captureEnabled }
            .thenByDescending { it.lastOrganized })
        val accumulating = visible.count { it.captureEnabled }
        status(
            when {
                !binding.voiceLearningSwitch.isChecked -> "总开关关闭，暂不积累。"
                visible.isEmpty() -> "还没有记录：打开开关后进入一个聊天，回到这里刷新即可看到。"
                else -> "共 ${visible.size} 个聊天 · $accumulating 个已开启积累"
            },
            if (binding.voiceLearningSwitch.isChecked && visible.isNotEmpty()) R.color.status_success else R.color.status_neutral,
        )
        visible.forEach(::addRow)
    }

    /**
     * 自动整理条数：两条轨道分开配置，键分别是 style_learn_threshold / profile_learn_threshold，
     * 都存在模块自己的 prefs 里。宿主面板只读口吻这条；档案这条就在本页读写，功能不删。
     */
    private fun chooseThreshold(track: LearningTrack) {
        if (busy) return
        scope.launch {
            val current = withContext(Dispatchers.IO) { ContactLearning.threshold(activity, track) }
            if (busy) return@launch
            val options = ConversationQueue.THRESHOLD_OPTIONS
            MaterialAlertDialogBuilder(activity)
                .setTitle(if (track == LearningTrack.STYLE) "口吻自动整理条数" else "档案自动整理条数")
                .setSingleChoiceItems(options.map { "$it 条" }.toTypedArray(), options.indexOf(current)) { dialog, which ->
                    dialog.dismiss()
                    saveThreshold(track, options[which])
                }
                .setNegativeButton("取消", null)
                .show()
        }
    }

    private fun saveThreshold(track: LearningTrack, value: Int) {
        if (busy) return
        setBusy(true)
        scope.launch {
            try {
                val saved = withContext(Dispatchers.IO) { ContactLearning.storeThreshold(activity, track, value) }
                applyThresholds(
                    style = withContext(Dispatchers.IO) { ContactLearning.threshold(activity, LearningTrack.STYLE) },
                    profile = withContext(Dispatchers.IO) { ContactLearning.threshold(activity, LearningTrack.PROFILE) },
                )
                status("已保存：每满 $saved 条自动整理。", R.color.status_success)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                status("条数保存失败，请重试。", R.color.status_error)
            } finally {
                setBusy(false)
            }
        }
    }

    private fun applyThresholds(style: Int, profile: Int) {
        binding.voiceStyleThreshold.text = "口吻自动整理：$style 条"
        binding.voiceProfileThreshold.text = "档案自动整理：$profile 条"
    }

    /**
     * 通用口吻：联系人没有专属口吻时，宿主生成用它兜底（voice_general_style，存模块 prefs）。
     * 入口从宿主面板搬到这一页，和两条轨道的自动整理条数放在一起。
     */
    private fun editGeneralStyle() {
        if (busy) return
        scope.launch {
            val current = withContext(Dispatchers.IO) { VoiceGeneralStyle.read(activity) }
            if (busy) return@launch
            val input = EditText(activity).apply {
                setText(current)
                hint = "例如：句子短，少用感叹号，收尾常带「哈」"
                textSize = 14f
                setTextColor(ContextCompat.getColor(activity, R.color.text_primary))
                setHintTextColor(ContextCompat.getColor(activity, R.color.text_secondary))
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                minLines = 4; maxLines = 8; gravity = Gravity.TOP or Gravity.START
                filters = arrayOf(InputFilter.LengthFilter(VoiceGeneralStyle.MAX_CHARS))
                isSaveEnabled = false
                setPadding(dp(12), dp(10), dp(12), dp(10))
            }
            MaterialAlertDialogBuilder(activity)
                .setTitle("通用口吻")
                .setMessage("联系人还没有专属口吻时用它兜底；专属口吻有内容时优先专属。留空保存即删除，最多 ${VoiceGeneralStyle.MAX_CHARS} 字。")
                .setView(input)
                .setNegativeButton("取消", null)
                .setNeutralButton("清空") { _, _ -> saveGeneralStyle("") }
                .setPositiveButton("保存") { _, _ -> saveGeneralStyle(input.text.toString()) }
                .show()
        }
    }

    private fun saveGeneralStyle(text: String) {
        if (busy) return
        setBusy(true)
        scope.launch {
            try {
                val stored = withContext(Dispatchers.IO) { VoiceGeneralStyle.write(activity, text) }
                status(if (stored.isEmpty()) "已清空通用口吻。" else "已保存通用口吻（${stored.length} 字）。",
                    R.color.status_success)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                status("通用口吻保存失败，请重试。", R.color.status_error)
            } finally {
                setBusy(false)
            }
        }
    }

    private fun addRow(contact: MemoryStorage.Contact) {
        val card = MaterialCardView(activity).apply {
            radius = dp(16).toFloat(); cardElevation = 0f
            setCardBackgroundColor(ContextCompat.getColor(activity, R.color.panel_surface))
            strokeWidth = dp(1); strokeColor = ContextCompat.getColor(activity, R.color.outline_subtle)
        }
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(14), dp(16), dp(6))
        }
        content.addView(label(contact.label + if (contact.group) " · 群聊" else "", 17f, R.color.text_primary))
        val detail = if (mode == LearningTrack.STYLE) {
            val style = contact.ownStyle.trim()
            if (style.isEmpty()) "还没有整理出口吻" else "口吻 ${style.length} 字：${style.take(48)}${if (style.length > 48) "…" else ""}"
        } else {
            "档案 ${contact.book.facts.size} 条"
        }
        content.addView(label(detail, 13f, R.color.text_secondary).apply {
            maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(0, dp(6), 0, dp(4))
        })
        val state = when {
            !contact.captureEnabled -> "未开启积累"
            contact.pending > 0 -> "已开启积累 · 待整理 ${contact.pending} 条"
            else -> "已开启积累"
        }
        content.addView(label("$state · 最近整理 ${time(contact.lastOrganized)}", 12f, R.color.text_secondary).apply {
            setPadding(0, 0, 0, dp(4))
        })
        val actions = LinearLayout(activity)
        actions.addView(button(if (contact.captureEnabled) "停止积累" else "开始积累") { toggleCapture(contact) },
            LinearLayout.LayoutParams(0, -2, 1f))
        if (mode == LearningTrack.STYLE) {
            actions.addView(button("整理口吻") { learn(contact) }, LinearLayout.LayoutParams(0, -2, 1f))
        } else {
            actions.addView(button("整理档案") { learnProfile(contact) }, LinearLayout.LayoutParams(0, -2, 1f))
        }
        actions.addView(button("查看") { show(contact) }, LinearLayout.LayoutParams(0, -2, 1f))
        actions.addView(button("清空") {
            MaterialAlertDialogBuilder(activity)
                .setTitle("清空这个聊天的" + if (mode == LearningTrack.STYLE) "口吻？" else "用户档案？")
                .setMessage("只清除本机保存的这份记录，不影响聊天本身，也不影响另一项。")
                .setNegativeButton("取消", null)
                .setPositiveButton("清空") { _, _ -> wipe(listOf(contact)) }
                .show()
        }.apply { setTextColor(ContextCompat.getColor(activity, R.color.status_error)) }, LinearLayout.LayoutParams(-2, -2))
        content.addView(actions)
        card.addView(content)
        binding.voiceList.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
    }

    private fun toggleCapture(contact: MemoryStorage.Contact) {
        if (busy) return
        if (!binding.voiceLearningSwitch.isChecked && !contact.captureEnabled) {
            status("请先打开上方的总开关。", R.color.status_warning)
            return
        }
        setBusy(true)
        scope.launch {
            try {
                withContext(Dispatchers.IO) { MemoryStorage.setCapture(activity, contact.key, !contact.captureEnabled) }
                records = withContext(Dispatchers.IO) { MemoryStorage.contacts(activity, mode) }
                render()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                status("保存失败，请重试。", R.color.status_error)
            } finally {
                setBusy(false)
            }
        }
    }

    private fun learn(contact: MemoryStorage.Contact) {
        if (busy) return
        setBusy(true)
        status("正在整理 ${contact.label} 的口吻…", R.color.status_info)
        scope.launch {
            try {
                val style = withContext(Dispatchers.IO) { VoiceStyleStudy.learn(activity, contact.key) }
                status("已更新口吻：${style.take(60)}${if (style.length > 60) "…" else ""}", R.color.status_success)
                records = withContext(Dispatchers.IO) { MemoryStorage.contacts(activity, mode) }
                render()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                status(e.message ?: "整理失败，请重试。", R.color.status_error)
            } finally {
                setBusy(false)
            }
        }
    }

    /** 档案的手动整理：与宿主面板「整理」同源；没待整理内容就不空跑。 */
    private fun learnProfile(contact: MemoryStorage.Contact) {
        if (busy) return
        setBusy(true)
        status("正在整理 ${contact.label} 的用户档案…", R.color.status_info)
        scope.launch {
            try {
                val queued = withContext(Dispatchers.IO) {
                    if (MemoryStorage.pendingDetails(activity, contact.key, LearningTrack.PROFILE).isEmpty()) false
                    else { ContactLearning.flush(activity, contact.key, LearningTrack.PROFILE); true }
                }
                status(if (queued) "已开始整理档案。" else "还没有待整理的对话。", R.color.status_info)
                records = withContext(Dispatchers.IO) { MemoryStorage.contacts(activity, mode) }
                render()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                status("整理失败，请重试。", R.color.status_error)
            } finally {
                setBusy(false)
            }
        }
    }

    private fun show(contact: MemoryStorage.Contact) {
        if (mode == LearningTrack.STYLE) {
            val style = contact.ownStyle.trim()
            MaterialAlertDialogBuilder(activity)
                .setTitle(contact.label + " 的口吻")
                .setMessage(style.ifEmpty { "还没有整理出口吻。进入这个聊天积累一些本人文字后，点「整理口吻」。" })
                .setPositiveButton("关闭", null)
                .show()
            return
        }
        val facts = contact.book.facts.values.sortedByDescending { it.time }
        val body = if (facts.isEmpty()) "还没有整理出档案。" else facts.joinToString("\n\n") { fact ->
            "${fact.topic}：${fact.text}"
        }.take(6000)
        MaterialAlertDialogBuilder(activity)
            .setTitle(contact.label + " 的用户档案（${facts.size} 条）")
            .setMessage(body)
            .setPositiveButton("关闭", null)
            .show()
    }

    private fun confirmClearAll() {
        if (busy || records.isEmpty()) return
        val label = if (mode == LearningTrack.STYLE) "全部口吻" else "全部用户档案"
        MaterialAlertDialogBuilder(activity)
            .setTitle("清空$label？")
            .setMessage("会清空这 ${records.size} 个聊天在本机保存的$label，聊天本身不受影响。")
            .setNegativeButton("取消", null)
            .setPositiveButton("清空") { _, _ -> wipe(records) }
            .show()
    }

    private fun wipe(targets: List<MemoryStorage.Contact>) {
        if (busy) return
        setBusy(true)
        scope.launch {
            try {
                withContext(Dispatchers.IO) { targets.forEach { MemoryStorage.clear(activity, it.key, mode) } }
                records = withContext(Dispatchers.IO) { MemoryStorage.contacts(activity, mode) }
                render()
                status("已清空。", R.color.status_success)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                status("清空失败，请重试。", R.color.status_error)
            } finally {
                setBusy(false)
            }
        }
    }

    private fun setBusy(value: Boolean) {
        busy = value
        listOf(binding.voiceLearningSwitch, binding.voiceStyleEntry, binding.voiceProfileEntry,
            binding.voiceRefresh, binding.voiceClearAll, binding.voiceStyleThreshold,
            binding.voiceProfileThreshold, binding.voiceGeneralStyle).forEach { it.isEnabled = !value }
        binding.voiceProgress.visibility = if (value) View.VISIBLE else View.GONE
    }

    private fun status(text: String, color: Int, view: TextView = binding.voiceListStatus) =
        SettingsStatus.show(view, text, color)

    private fun time(value: Long): String = if (value <= 0) "尚未整理" else
        java.text.DateFormat.getDateTimeInstance().format(java.util.Date(value))

    private fun button(text: String, click: () -> Unit) =
        MaterialButton(activity, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
            this.text = text; isAllCaps = false; minHeight = dp(44)
            setOnClickListener { if (!busy) click() }
        }

    private fun label(text: String, size: Float, color: Int) = TextView(activity).apply {
        this.text = text; textSize = size; setTextColor(ContextCompat.getColor(activity, color)); isSaveEnabled = false
    }

    private fun dp(value: Int) = (value * activity.resources.displayMetrics.density).toInt()
}
