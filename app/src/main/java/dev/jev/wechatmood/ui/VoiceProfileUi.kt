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
import dev.jev.wechatmood.R
import dev.jev.wechatmood.core.ModulePrefs
import dev.jev.wechatmood.core.ReplyContextSwitches
import dev.jev.wechatmood.core.SettingsProvider
import dev.jev.wechatmood.databinding.VoiceProfileBinding
import dev.jev.wechatmood.memory.ContactLearning
import dev.jev.wechatmood.memory.ConversationQueue
import dev.jev.wechatmood.memory.LearningTrack
import dev.jev.wechatmood.memory.MemoryStorage
import dev.jev.wechatmood.memory.MemoryContactSummary
import dev.jev.wechatmood.memory.VoiceGeneralStyle
import dev.jev.wechatmood.memory.SettingsTidyHistory
import dev.jev.wechatmood.memory.MemorySettings
import dev.jev.wechatmood.reply.VoiceStyleStudy
import kotlinx.coroutines.*

/**
 * 设置页「口吻与档案」：总开关 + 两个入口（口吻 / 用户档案）+ 联系人列表。
 *
 * 联系人记录在模块进程读写。手动整理历史时由宿主核对联系人后提供可用消息。
 */
class VoiceProfileUi(private val activity: AppCompatActivity, private val binding: VoiceProfileBinding,
    private val scope: CoroutineScope, private val reveal: (View) -> Unit) {
    private var mode = LearningTrack.STYLE
    private var records = emptyList<MemoryContactSummary>()
    private var searchQuery = ""
    private var styleUsage = ReplyContextSwitches.DEFAULT_STYLE
    private var profileUsage = ReplyContextSwitches.DEFAULT_PROFILE
    private var recordsLoaded = false
    private var busy = false
    private var syncingSwitch = false
    private var load: Job? = null
    private var contactEditor: ContactEditorUi? = null
    private var tidyMenu: ManualTidyMenu? = null
    private val tidyAnchors = mutableMapOf<String, TextView>()
    private val shownPreviews = mutableSetOf<String>()

    init {
        binding.voiceLearningSwitch.setSaveEnabled(false)
        binding.voiceLearningSwitch.setOnCheckedChangeListener { _, value ->
            if (!syncingSwitch) setLearning(value)
        }
        binding.voiceStyleEntry.setOnClickListener { showMode(LearningTrack.STYLE) }
        binding.voiceProfileEntry.setOnClickListener { showMode(LearningTrack.PROFILE) }
        binding.voiceRefresh.setOnClickListener { onShown() }
        binding.voiceClearAll.setOnClickListener { confirmClearAll() }
        binding.voiceThreshold.setOnClickListener { chooseThreshold() }
        binding.voicePreviewSwitch.setOnCheckedChangeListener { _, value ->
            if (!syncingSwitch) savePreviewSetting(value)
        }
        binding.voiceGeneralStyle.setOnClickListener { editGeneralStyle() }
    }

    private fun showMode(track: LearningTrack) {
        if (mode != track) {
            mode = track
            records = emptyList()
            recordsLoaded = false
            binding.voiceList.removeAllViews()
        }
        onShown()
        reveal(binding.voiceListTitle)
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
                    binding.voicePreviewSwitch.isChecked = withContext(Dispatchers.IO) { MemoryStorage.previewAfterTidy(activity) }
                    binding.voiceModelDisclosure.text = withContext(Dispatchers.IO) {
                        VoiceStyleStudy.disclosure(MemorySettings.settings(activity))
                    }
                } finally {
                    syncingSwitch = false
                }
                val usage = withContext(Dispatchers.IO) {
                    ModulePrefs.reload(force = true)
                    ModulePrefs.styleUsage to ModulePrefs.profileUsage
                }
                styleUsage = usage.first
                profileUsage = usage.second
                records = withContext(Dispatchers.IO) { MemoryStorage.contactSummaries(activity, mode) }
                recordsLoaded = true
                showThreshold(withContext(Dispatchers.IO) { ContactLearning.threshold(activity, mode) })
                render()
                if (mode == LearningTrack.PROFILE) records.firstOrNull {
                    it.previewId.isNotEmpty() && it.previewId !in shownPreviews
                }?.let { contact ->
                    tidyAnchors[contact.key]?.let { anchor ->
                        shownPreviews.add(contact.previewId)
                        openTidy(contact, anchor, "档案", observe = true)
                    }
                }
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

    /** Keeps the shared archive search applied across reloads, mode changes, and edits. */
    fun setSearchQuery(query: String) {
        if (searchQuery == query) return
        searchQuery = query
        if (recordsLoaded) render()
    }

    private fun setLearning(value: Boolean) {
        if (busy) return
        if (!value) tidyMenu?.dismiss()
        setBusy(true)
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    MemoryStorage.enable(activity, value)
                    // 快照里带 conversation_learning：立即推给微信，宿主不用重启就能停/开始采集。
                    SettingsProvider.save(activity) {}
                }
                ModulePrefs.reload(force = true)
                records = withContext(Dispatchers.IO) { MemoryStorage.contactSummaries(activity, mode) }
                recordsLoaded = true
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

    private fun savePreviewSetting(value: Boolean) {
        if (busy) return
        setBusy(true)
        scope.launch {
            try {
                withContext(Dispatchers.IO) { MemoryStorage.setPreviewAfterTidy(activity, value) }
                status(if (value) "档案整理后将先预览。" else "档案整理后将自动写入；已有预览仍需处理。", R.color.status_success)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                syncingSwitch = true
                try { binding.voicePreviewSwitch.isChecked = withContext(Dispatchers.IO) { MemoryStorage.previewAfterTidy(activity) } }
                finally { syncingSwitch = false }
                status("预览设置保存失败，请重试。", R.color.status_error)
            } finally { setBusy(false) }
        }
    }

    private fun renderHint() {
        val enabled = binding.voiceLearningSwitch.isChecked
        status(
            if (enabled) "已开启总开关。每个聊天的口吻和档案可以分别开启积累。"
            else "总开关已关闭：停止积累与模型整理。${VoiceStyleStudy.RETAINED}。",
            if (enabled) R.color.status_success else R.color.status_neutral,
            binding.voiceLearningHint,
        )
    }

    private fun render() {
        renderHint()
        binding.voiceListTitle.text = if (mode == LearningTrack.STYLE) "各聊天的口吻" else "各聊天的用户档案"
        binding.voiceList.removeAllViews()
        tidyAnchors.clear()
        addUsageSummary()
        val all = records.sortedWith(compareByDescending<MemoryContactSummary> { it.captureEnabled }
            .thenByDescending { it.lastOrganized })
        val visible = VoiceProfilePresentation.filter(all, searchQuery)
        val accumulating = all.count { it.captureEnabled }
        val totalStatus = "共 ${all.size} 个聊天 · $accumulating 个已开启积累"
        val listLabel = if (mode == LearningTrack.STYLE) "口吻" else "档案"
        status(
            when {
                searchQuery.isNotBlank() && visible.isEmpty() -> "没有匹配的$listLabel · $totalStatus"
                searchQuery.isNotBlank() -> "显示 ${visible.size} / ${all.size} 个聊天 · $accumulating 个已开启积累"
                !binding.voiceLearningSwitch.isChecked -> "总开关关闭，暂不积累。"
                all.isEmpty() -> "还没有记录：打开开关后进入一个聊天，回到这里刷新即可看到。"
                else -> totalStatus
            },
            if (binding.voiceLearningSwitch.isChecked && visible.isNotEmpty()) R.color.status_success else R.color.status_neutral,
        )
        visible.forEach(::addRow)
    }

    private fun chooseThreshold() {
        if (busy) return
        val track = mode
        scope.launch {
            val current = withContext(Dispatchers.IO) { ContactLearning.threshold(activity, track) }
            if (busy || mode != track) return@launch
            val options = ConversationQueue.THRESHOLD_OPTIONS
            com.google.android.material.dialog.MaterialAlertDialogBuilder(activity)
                .setTitle("${trackLabel(track)}自动整理条数")
                .setSingleChoiceItems(options.map(ConversationQueue::thresholdOption).toTypedArray(), options.indexOf(current)) { dialog, which ->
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
                if (track == mode) showThreshold(saved)
                status("已保存，" + ConversationQueue.thresholdLabel(saved), R.color.status_success)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                status("条数保存失败，请重试。", R.color.status_error)
            } finally {
                setBusy(false)
            }
        }
    }

    private fun trackLabel(track: LearningTrack) = if (track == LearningTrack.STYLE) "口吻" else "档案"

    private fun showThreshold(value: Int) {
        binding.voiceThreshold.text = "${trackLabel(mode)} · ${ConversationQueue.thresholdLabel(value)}"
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
            com.google.android.material.dialog.MaterialAlertDialogBuilder(activity)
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

    private fun addRow(contact: MemoryContactSummary) {
        val card = com.google.android.material.card.MaterialCardView(activity).apply {
            radius = dp(16).toFloat(); cardElevation = 0f
            setCardBackgroundColor(ContextCompat.getColor(activity, R.color.panel_surface))
            strokeWidth = dp(1); strokeColor = ContextCompat.getColor(activity, R.color.outline_subtle)
        }
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(14), dp(16), dp(6))
        }
        content.addView(label(contact.label + if (contact.group) " · 群聊" else "", 17f, R.color.text_primary))
        val detail = if (mode == LearningTrack.STYLE) {
            if (contact.styleChars == 0) "还没有整理出口吻"
            else "口吻 ${contact.styleChars} 字：${contact.stylePreview}${if (contact.styleChars > 48) "…" else ""}"
        } else {
            "档案 ${contact.factCount} 条"
        }
        content.addView(label(detail, 13f, R.color.text_secondary).apply {
            maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(0, dp(6), 0, dp(4))
        })
        content.addView(label("当前全局用途（所有联系人共享）：${globalUsageSummary(styleUsage, profileUsage)}",
            12f, R.color.text_secondary).apply { setPadding(0, 0, 0, dp(4)) })
        val state = when {
            !contact.captureEnabled -> "未开启积累"
            contact.pending > 0 -> "已开启积累 · 待整理 ${contact.pending} 条"
            else -> "已开启积累"
        }
        content.addView(label("$state · 最近整理 ${time(contact.lastOrganized)}", 12f, R.color.text_secondary).apply {
            setPadding(0, 0, 0, dp(4))
        })
        if (contact.status.isNotBlank() || contact.notice.isNotBlank()) {
            content.addView(label(listOf(contact.status, contact.notice).filter { it.isNotBlank() }.joinToString("\n"),
                12f, R.color.text_secondary))
        }
        val actions = LinearLayout(activity)
        actions.addView(button(if (contact.captureEnabled) "停止积累" else "开始积累") { toggleCapture(contact) },
            LinearLayout.LayoutParams(0, -2, 1f))
        val track = mode
        val label = if (track == LearningTrack.STYLE) "口吻" else "档案"
        val tidy = button("整理$label") { anchor ->
            openTidy(contact, anchor, label)
        }
        if (!binding.voiceLearningSwitch.isChecked) {
            tidy.isEnabled = false
            tidy.contentDescription = VoiceStyleStudy.DISABLED
            content.addView(label(VoiceStyleStudy.DISABLED, 12f, R.color.text_secondary))
        }
        tidyAnchors[contact.key] = tidy
        actions.addView(tidy, LinearLayout.LayoutParams(0, -2, 1f))
        actions.addView(button("查看") { show(contact) }, LinearLayout.LayoutParams(0, -2, 1f))
        actions.addView(button("清空") {
            com.google.android.material.dialog.MaterialAlertDialogBuilder(activity)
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

    private fun addUsageSummary() {
        val card = com.google.android.material.card.MaterialCardView(activity).apply {
            radius = dp(14).toFloat(); cardElevation = 0f
            setCardBackgroundColor(ContextCompat.getColor(activity, R.color.panel_surface))
            strokeWidth = dp(1); strokeColor = ContextCompat.getColor(activity, R.color.outline_subtle)
        }
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(10))
        }
        content.addView(label("当前用途为全局设置", 14f, R.color.text_primary))
        content.addView(label("所有联系人共享：${globalUsageSummary(styleUsage, profileUsage)}",
            12f, R.color.text_secondary).apply { setPadding(0, dp(3), 0, 0) })
        card.addView(content)
        binding.voiceList.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
    }

    private fun openTidy(contact: MemoryContactSummary, anchor: TextView, label: String, observe: Boolean = false) {
        if (busy) return
        if (!binding.voiceLearningSwitch.isChecked) {
            status(VoiceStyleStudy.DISABLED, R.color.status_warning)
            return
        }
        val track = mode
        tidyMenu?.dismiss()
        tidyMenu = ManualTidyMenu(activity, scope, { mode == track && !activity.isDestroyed && binding.voiceLearningSwitch.isChecked }, track,
            dispatch = { args, rows -> ContactLearning.flushSelection(activity, contact.key, track, args) { rows } },
            read = { limit, reserved, through ->
                SettingsTidyHistory.read(activity, contact.key, contact.talker, track, limit, reserved, 0, through)
            },
            historySizes = { reserved, through -> SettingsTidyHistory.sizes(activity, contact.key, contact.talker, track, reserved, through) },
            onStarted = ::onShown).also { if (observe) it.observe(anchor, label) else it.show(anchor, label) }
    }

    private fun toggleCapture(contact: MemoryContactSummary) {
        if (busy) return
        if (!binding.voiceLearningSwitch.isChecked) {
            status("请先打开上方的总开关。", R.color.status_warning)
            return
        }
        val track = mode
        setBusy(true)
        scope.launch {
            try {
                records = withContext(Dispatchers.IO) {
                    MemoryStorage.setCapture(activity, track, contact.key, !contact.captureEnabled)
                    MemoryStorage.contactSummaries(activity, track)
                }
                recordsLoaded = true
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

    private fun show(contact: MemoryContactSummary) {
        val track = mode
        val title = contact.label + if (track == LearningTrack.STYLE) " 的口吻" else " 的用户档案"
        contactEditor?.dismiss()
        contactEditor = ContactEditorUi(activity, scope, { mode == track && !activity.isDestroyed }, store = { method, args ->
            withContext(Dispatchers.IO) { MemoryStorage.edit(activity, contact.key, method, args) }
        }, onSaved = ::onShown, readSources = { ids ->
            if (ids.isEmpty()) emptyList() else withContext(Dispatchers.IO) {
                SettingsTidyHistory.read(activity, contact.key, contact.talker, LearningTrack.PROFILE,
                    dev.jev.wechatmood.memory.ManualTidy.MAX_MESSAGES, emptySet(), 0, Long.MAX_VALUE)
                    .rows.asSequence().map { it.sent }.filter { it.id in ids }.toList()
            }
        }).also { it.show(track, title) }
    }

    private fun confirmClearAll() {
        if (busy || records.isEmpty()) return
        val label = if (mode == LearningTrack.STYLE) "全部口吻" else "全部用户档案"
        com.google.android.material.dialog.MaterialAlertDialogBuilder(activity)
            .setTitle("清空$label？")
            .setMessage("会清空这 ${records.size} 个聊天在本机保存的$label，聊天本身不受影响。")
            .setNegativeButton("取消", null)
            .setPositiveButton("清空") { _, _ -> wipe(records) }
            .show()
    }

    private fun wipe(targets: List<MemoryContactSummary>) {
        if (busy) return
        setBusy(true)
        scope.launch {
            try {
                withContext(Dispatchers.IO) { targets.forEach { MemoryStorage.clear(activity, it.key, mode) } }
                records = withContext(Dispatchers.IO) { MemoryStorage.contactSummaries(activity, mode) }
                recordsLoaded = true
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
            binding.voiceRefresh, binding.voiceClearAll, binding.voiceThreshold,
            binding.voiceGeneralStyle, binding.voicePreviewSwitch).forEach { it.isEnabled = !value }
        binding.voiceProgress.visibility = if (value) View.VISIBLE else View.GONE
    }

    private fun status(text: String, color: Int, view: TextView = binding.voiceListStatus) =
        SettingsStatus.show(view, text, color)

    private fun time(value: Long): String = if (value <= 0) "尚未整理" else
        java.text.DateFormat.getDateTimeInstance().format(java.util.Date(value))

    private fun button(text: String, click: (TextView) -> Unit) =
        MaterialButton(activity, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
            this.text = text; isAllCaps = false; minHeight = dp(44)
            setOnClickListener { if (!busy) click(this) }
        }

    private fun label(text: String, size: Float, color: Int) = TextView(activity).apply {
        this.text = text; textSize = size; setTextColor(ContextCompat.getColor(activity, color)); isSaveEnabled = false
    }

    private fun dp(value: Int) = (value * activity.resources.displayMetrics.density).toInt()
}
