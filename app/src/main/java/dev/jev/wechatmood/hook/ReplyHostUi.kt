package dev.jev.wechatmood.hook

import dev.jev.wechatmood.voice.VoicePreparation
import dev.jev.wechatmood.voice.VoiceState

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.*
import dev.jev.wechatmood.BuildConfig
import dev.jev.wechatmood.core.KnowledgeModeProvider
import dev.jev.wechatmood.core.ModulePrefs
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.core.ReplyIdentityBridge
import dev.jev.wechatmood.core.ReplyLimitBridge
import dev.jev.wechatmood.core.SettingsTransport
import dev.jev.wechatmood.memory.ConversationQueue
import dev.jev.wechatmood.memory.LearningTrack
import dev.jev.wechatmood.memory.TidySize
import dev.jev.wechatmood.memory.TidyHistoryReader
import dev.jev.wechatmood.memory.TidyHistoryTransfer
import dev.jev.wechatmood.memory.VisibleChatCapture
import dev.jev.wechatmood.reply.*
import dev.jev.wechatmood.ui.ContactEditorUi
import dev.jev.wechatmood.ui.ManualTidyMenu
import dev.jev.wechatmood.ui.messageCountDialog
import dev.jev.wechatmood.report.ReportHistoryDialog
import dev.jev.wechatmood.report.ReportRange
import dev.jev.wechatmood.report.ReportPanel
import dev.jev.wechatmood.report.ReportRangeDialog
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect

/** Native widgets only: module resource IDs are not valid inside the host's resource table. */
class ReplyHostUi(private val activity: Activity, createAnalysisControl: () -> View) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val session = ReplySession()
    private val history = ReplyHistory.process
    private val plusEntry = ReplyPlusRow(activity, createAnalysisControl) { open() }
    private var job: Job? = null
    private var historyJob: Job? = null
    private var openingJob: Job? = null
    private var ownerEpoch: String? = null
    private var drawerRolesRevision: Long? = null
    private var savingRoleWindow: Dialog? = null
    private var talker: String? = null
    private var dialog: Dialog? = null
    private var snapshot: ReplyContext? = null
    private var newMessageNotice: TextView? = null
    private var invalidateRequest: (() -> Unit)? = null
    private var removeDraftWatcher: (() -> Unit)? = null

    fun update(currentTalker: String?) {
        if (dialog?.isShowing == true && savingRoleWindow !== dialog && drawerRolesRevision != ModulePrefs.analysisSettings()?.rolesRevision) hide()
        if (talker != currentTalker || ownerEpoch?.let { it != ReplyDatabaseHistory.pendingAccountScope() } == true) {
            hide(); talker = currentTalker
        }
        if (currentTalker == null) return
        plusEntry.update(footer())
        if (dialog?.isShowing == true) {
            if (!ModulePrefs.canGenerateReply &&
                (job?.isActive == true || historyJob?.isActive == true)) {
                job?.cancel(); historyJob?.cancel(); session.cancel(); invalidateRequest?.invoke()
            }
            updateNotice()
        }
    }
    private fun updateNotice() {
        val captured = snapshot ?: return
        val latest = MessageSniffer.replyBoundary() ?: return
        newMessageNotice?.visibility = if (latest != captured.latestLoadedId && captured.messages.none { it.id == latest }) View.VISIBLE else View.GONE
    }
    private fun footer(): View? = views(activity.window.decorView).singleOrNull {
        it.javaClass.name == "com.tencent.mm.pluginsdk.ui.chat.ChatFooter" && it.isShown
    }
    private fun editor(): EditText? = footer()?.let { root ->
        views(root).filterIsInstance<EditText>().filter { it.isShown && it.isEnabled }.singleOrNull()
    }

    fun open(focusMessageId: Long? = null, captureImage: (suspend () -> ReplyImage)? = null): Boolean {
        val selectedTalker = talker ?: return false
        if (MessageSniffer.currentReplyTalker() != selectedTalker) return false
        if (dialog?.isShowing == true || openingJob?.isActive == true) return true
        val epoch = ReplyDatabaseHistory.pendingAccountScope()
        ownerEpoch = epoch
        val page = runCatching { MessageSniffer.replyContext(requireBottom = false) }.getOrElse {
            toast(it.message ?: "读取聊天失败"); return true
        }
        if (page.talker != selectedTalker) return false
        openingJob = scope.launch {
            try {
                val image = try { captureImage?.invoke() }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { toast("未能读取这条消息的图片，请在图片显示后重新长按"); return@launch }
                val live = page.copy(targetImage = image)
                // A cold host may not have finished connecting yet. Load before capturing ownership.
                if (!ModulePrefs.bridgeAvailable) withContext(Dispatchers.IO) { ModulePrefs.reload(force = true) }
                ensureActive()
                val generation = ModulePrefs.analysisSettings()?.generation
                val rolesRevision = ModulePrefs.analysisSettings()?.rolesRevision
                check(generation != null) { "设置尚未连接" }
                val account = withContext(Dispatchers.IO) { ReplyDatabaseHistory.replyAccount(live) }
                val owner = ReplyIdentityOwner(epoch, account, selectedTalker)
                val identity = owner.key?.let { ReplyIdentityBridge.load(activity, it) } ?: ReplyIdentitySetting()
                val background = owner.key?.let { ReplyIdentityBridge.loadBackground(activity, it) } ?: ContactBackground()
                val preferredLimit = ReplyLimitBridge.load(activity, account)
                ensureActive()
                if (generation != ModulePrefs.analysisSettings()?.generation || rolesRevision != ModulePrefs.analysisSettings()?.rolesRevision) return@launch
                if (!owner.isCurrent(ReplyDatabaseHistory.pendingAccountScope(), MessageSniffer.currentReplyTalker())) return@launch
                val latestPage = MessageSniffer.replyContext(requireBottom = false)
                val latestAccount = withContext(Dispatchers.IO) { ReplyDatabaseHistory.replyAccount(latestPage) }
                if (generation != ModulePrefs.analysisSettings()?.generation || rolesRevision != ModulePrefs.analysisSettings()?.rolesRevision ||
                    !owner.isCurrent(ReplyDatabaseHistory.pendingAccountScope(), MessageSniffer.currentReplyTalker()) ||
                    !owner.acceptsAccount(latestAccount)) return@launch
                // All reads finish before the editor is created, so a late load cannot erase typed text.
                openResolved(focusMessageId, live, owner, identity, preferredLimit, background)
            } catch (e: CancellationException) { throw e }
            catch (error: Exception) {
                MoodLog.e("REPLY_SETTINGS_READ_FAILED", error)
                if (epoch == ReplyDatabaseHistory.pendingAccountScope() && talker == selectedTalker) {
                    if (error is dev.jev.wechatmood.core.SettingsConnectionUnavailableException || !ModulePrefs.bridgeAvailable)
                        dev.jev.wechatmood.core.Diagnostics.showSettingsConnectionHelp(activity)
                    else toast("回复设置读取失败，请重试；长按分析开关可导出日志")
                }
            }
        }
        return true
    }

    private fun openResolved(focusMessageId: Long?, live: ReplyContext, owner: ReplyIdentityOwner,
        identity: ReplyIdentitySetting, preferredLimit: Int, contactBackground: ContactBackground): Boolean {
        val selectedTalker = owner.talker
        val generation = ModulePrefs.analysisSettings()?.generation
        var rolesRevision = ModulePrefs.analysisSettings()?.rolesRevision
        val remembered = history.recall(selectedTalker, focusMessageId, owner.historyScope)
        val group = selectedTalker.endsWith("@chatroom")
        val composition = ReplyComposition(remembered, if (group) ReplyIdentitySetting(
            remembered?.relationship ?: ReplyRelationship.UNSPECIFIED, remembered?.customRelationship.orEmpty()) else identity,
            preferredLimit, contactBackground)
        var selectedIdentity = identity
        val targetImage = live.targetImage ?: remembered?.context?.targetImage
        val reference = ReplyHistorySelection(selectedTalker, remembered?.context?.takeIf { it.requestedMessages == preferredLimit }
            ?.copy(targetImage = targetImage))
        // Reopening saved content must not depend on scrolling to the latest message or text input mode.
        val captured = remembered?.context ?: live
        if (captured.talker != selectedTalker) return false
        val initialEditor = editor()
        if (remembered == null && initialEditor == null && targetImage == null) { toast("请先切换到文字输入"); return true }
        val focusId = remembered?.focusMessageId ?: focusMessageId
        snapshot = reference.context
        initialEditor?.let { (activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
            ?.hideSoftInputFromWindow(it.windowToken, 0) }
        val style = AppDialog(activity)
        val theme = style.theme
        fun dp(value: Int) = theme.dp(value)
        fun pickerLabel(text: String, expanded: Boolean = false) = "$text ${if (expanded) "▴" else "▾"}"
        fun action(text: String, primary: Boolean = false, destructive: Boolean = false,
            quiet: Boolean = false, chevron: Boolean = false, click: () -> Unit = {}) =
            theme.action(if (chevron) pickerLabel(text) else text, primary, quiet) {
                runCatching(click).onFailure { MoodLog.w("REPLY_UI_FAILED ${it.javaClass.simpleName}"); toast("操作失败，请重试") }
            }.apply {
                if (destructive) setTextColor(theme.error)
                if (primary) setTypeface(typeface, Typeface.BOLD)
            }
        fun line() = View(activity).apply { setBackgroundColor(theme.border) }
        var pageBack: () -> Boolean = { false }
        val window = object : Dialog(activity, style.platformTheme) {
            @Deprecated("Handled by the drawer's page navigation")
            override fun onBackPressed() { if (!pageBack()) super.onBackPressed() }
        }.apply { requestWindowFeature(Window.FEATURE_NO_TITLE) }
        dialog = window
        drawerRolesRevision = rolesRevision
        fun ownsDrawer() = window === dialog && generation == ModulePrefs.analysisSettings()?.generation &&
            rolesRevision == ModulePrefs.analysisSettings()?.rolesRevision &&
            owner.isCurrent(ReplyDatabaseHistory.pendingAccountScope(), MessageSniffer.currentReplyTalker())
        suspend fun verifyAccount(): Boolean {
            if (!ownsDrawer()) return false
            val currentPage = runCatching { MessageSniffer.replyContext(requireBottom = false) }.getOrNull() ?: return false
            val account = withContext(Dispatchers.IO) { ReplyDatabaseHistory.replyAccount(currentPage) }
            return ownsDrawer() && owner.acceptsAccount(account)
        }
        fun fitWindow() {
            window.window?.setLayout(-1, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        val body = object : LinearLayout(activity) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val available = activity.window.decorView.height.takeIf { it > 0 } ?: activity.resources.displayMetrics.heightPixels
                val windowLimit = if (View.MeasureSpec.getMode(heightMeasureSpec) == View.MeasureSpec.UNSPECIFIED)
                    available else View.MeasureSpec.getSize(heightMeasureSpec)
                // AT_MOST lets short content shrink. A wrap-content weighted scroll region absorbs
                // overflow while the heading and copy action remain outside the scrolling area.
                val limit = ReplyDrawerSizing.height(available, windowLimit)
                super.onMeasure(widthMeasureSpec, View.MeasureSpec.makeMeasureSpec(limit, View.MeasureSpec.AT_MOST))
            }
        }.apply {
            orientation = LinearLayout.VERTICAL
            style.padContent(this)
            background = style.background()
            clipToOutline = true
            elevation = dp(12).toFloat()
            isFocusableInTouchMode = true
        }
        body.addView(View(activity).apply { background = theme.shape(theme.border, 2) },
            LinearLayout.LayoutParams(dp(32), dp(4)).apply { gravity = Gravity.CENTER_HORIZONTAL; bottomMargin = dp(6) })
        val prefs = activity.getSharedPreferences(ModulePrefs.FILE_NAME, Context.MODE_PRIVATE)
        val drawerScope = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
        val pageHost = ReplyPageHost(activity)
        val home = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        fun showPage(page: ReplyPage) {
            if (!ownsDrawer()) return
            body.requestFocus()
            (activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
                ?.hideSoftInputFromWindow(body.windowToken, 0)
            if (page == ReplyPage.HOME) pageHost.back() else pageHost.show(page)
        }
        pageBack = {
            if (pageHost.navigation.current == ReplyPage.HOME) false
            else { showPage(ReplyPage.HOME); true }
        }
        fun secondaryPage(title: String, content: View, scrolling: Boolean = true) = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val heading = LinearLayout(activity).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(action("‹ 返回", quiet = true) { showPage(ReplyPage.HOME) }.apply {
                    textSize = 13f; minHeight = dp(38); contentDescription = "返回主页"
                }, LinearLayout.LayoutParams(-2, dp(38)))
                addView(theme.label(title, 14f, bold = true), LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(6) })
            }
            addView(heading)
            val region = if (scrolling) ScrollView(activity).apply { addView(content); isFillViewport = false } else content
            addView(region, LinearLayout.LayoutParams(-1, -2, 1f).apply { topMargin = dp(6) })
        }
        var reportDialog: AlertDialog? = null
        val reportPanel = ReportPanel(activity, selectedTalker, owner.account, drawerScope) { window.isShowing && ownsDrawer() }
        fun reportRange(range: ReportRange, onSelected: (ReportRange) -> Unit) {
            if (!ownsDrawer() || reportDialog?.isShowing == true) return
            reportDialog = ReportRangeDialog(activity, selectedTalker, drawerScope).show(range, onSelected)
        }
        val reportHistory = ReportHistoryDialog(activity, selectedTalker, drawerScope,
            onDetail = { showPage(ReplyPage.DETAIL) }, latestId = { reportPanel.latestId },
            onRegenerate = { message -> reportPanel.readFailed(message); showPage(ReplyPage.REPORT) }) { window.isShowing && ownsDrawer() }
        pageHost.addPage(ReplyPage.HOME, home)
        pageHost.addPage(ReplyPage.REPORT, secondaryPage("报告", reportPanel.content(
            ReportRangeDialog.savedRange(prefs), ::reportRange, reportHistory::openLatest)))
        pageHost.addPage(ReplyPage.HISTORY, secondaryPage("历史", reportHistory.content, scrolling = false))
        pageHost.addPage(ReplyPage.DETAIL, secondaryPage("详情", reportHistory.detail, scrolling = false))
        fun openReportHistory() {
            if (!ownsDrawer()) return
            reportHistory.show()
            showPage(ReplyPage.HISTORY)
        }
        var openLearning: (LearningTrack) -> Unit = {}
        val reportHeading = ReplyReportHeading(activity, theme,
            onStyle = { openLearning(LearningTrack.STYLE) }, onProfile = { openLearning(LearningTrack.PROFILE) },
            onReport = { showPage(ReplyPage.REPORT) }, onHistory = ::openReportHistory, onClose = window::dismiss)
        body.addView(reportHeading)
        body.addView(theme.label("言外 ${BuildConfig.VERSION_NAME} · 狗头军师 · 关系攻略师", 11f, theme.muted).apply {
            setSingleLine(true)
            includeFontPadding = false
        }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(4) })
        body.addView(ReplyWeatherRow(activity, theme, drawerScope) { openSettings() }, LinearLayout.LayoutParams(-1, dp(44)))
        body.addView(line(), LinearLayout.LayoutParams(-1, dp(1).coerceAtLeast(1)).apply { topMargin = dp(6); bottomMargin = dp(6) })
        body.addView(pageHost, LinearLayout.LayoutParams(-1, -2, 1f))
        val progress = ReplyLoadingView(activity, theme)
        home.addView(progress, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) })
        val scroll = ScrollView(activity).apply { isFillViewport = false; clipToPadding = false }
        val results = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; setPadding(0, 0, 0, dp(8)) }
        val gap = dp(6)
        fun spacedRow(margin: Int = gap) = LinearLayout.LayoutParams(-1, -2).apply { topMargin = margin }
        fun buttonRow(vararg buttons: TextView) = LinearLayout(activity).apply {
            isBaselineAligned = false
            buttons.forEachIndexed { index, button ->
                button.textSize = 12.5f
                button.minHeight = dp(38)
                button.setSingleLine(true)
                button.setPadding(dp(3), 0, dp(3), 0)
                addView(button, LinearLayout.LayoutParams(0, dp(38), 1f).apply {
                    if (index > 0) marginStart = dp(4)
                })
            }
        }
        fun roleLabel() = if (composition.relationship == ReplyRelationship.UNSPECIFIED) "选择对方身份"
            else "对方身份 · ${composition.relationship.displayLabel(composition.customRelationship)}"
        val rolePicker = action(roleLabel(), chevron = true).apply {
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
        }
        fun historyLabel() = "最近 ${composition.historyLimit} 条"
        val historyPicker = action(historyLabel(), chevron = true)
        val effortControl = dev.jev.wechatmood.core.ThinkingEffortControl(ModulePrefs::analysisSettings, ModulePrefs::saveThinkingEffort)
        fun effortLabel() = effortControl.label
        val effortButton = action(effortLabel(), chevron = true)
        fun showEffort() {
            effortButton.text = if (effortControl.saving) effortLabel() else pickerLabel(effortLabel())
            effortButton.isEnabled = !effortControl.saving
        }
        // Broadcasts and module-page saves update the mounted drawer from the same adopted state.
        drawerScope.launch { ModulePrefs.settingsSnapshots.collect { if (ownsDrawer()) showEffort() } }
        fun variantCount() = ReplySettings.variantsOf(prefs.getInt(ReplySettings.KEY_VARIANT_COUNT, ReplySettings.DEFAULT_VARIANTS))
        fun variantsLabel() = "回复 ${variantCount()} 条"
        val variantButton = action(variantsLabel(), chevron = true)
        results.addView(buttonRow(rolePicker, historyPicker), spacedRow())
        val knowledgePicker = ReplyKnowledgePicker(activity, theme) {}
        val generationOptions = LinearLayout(activity).apply {
            isBaselineAligned = false
            listOf(effortButton, variantButton).forEachIndexed { index, picker ->
                picker.textSize = 11.5f
                picker.minHeight = dp(38)
                picker.setSingleLine(true)
                picker.setPadding(dp(3), 0, dp(3), 0)
                addView(picker, LinearLayout.LayoutParams(0, dp(38), 1f).apply {
                    if (index > 0) marginStart = dp(4)
                })
            }
            addView(knowledgePicker, LinearLayout.LayoutParams(0, dp(38), 1f).apply { marginStart = dp(4) })
        }
        results.addView(generationOptions, spacedRow())
        var knowledgeMode: ReplyKnowledgeMode? = null
        fun loadKnowledge(picked: ReplyKnowledgeMode? = null) {
            knowledgePicker.button.isEnabled = false
            drawerScope.launch {
                try {
                    val mode = withContext(Dispatchers.IO) {
                        if (picked == null) KnowledgeModeProvider.getGlobal(activity)
                        else KnowledgeModeProvider.putGlobal(activity, picked)
                    }
                    if (!ownsDrawer()) return@launch
                    knowledgeMode = mode
                    knowledgePicker.showMode(mode)
                    if (picked != null) toast("知识库已设为${mode.label}，所有聊天生效")
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) {
                    if (ownsDrawer()) { knowledgePicker.showMode(knowledgeMode); toast("知识库档位读取或保存失败，请重试") }
                }
            }
        }
        knowledgePicker.button.setOnClickListener {
            if (!ownsDrawer()) return@setOnClickListener
            if (knowledgeMode == null) { loadKnowledge(); return@setOnClickListener }
            PopupMenu(activity, knowledgePicker.button).apply {
                ReplyKnowledgeMode.entries.forEach { mode ->
                    menu.add(0, mode.id, mode.id, mode.option).isChecked = mode == knowledgeMode
                }
                menu.setGroupCheckable(0, true, true)
                setOnMenuItemClickListener { item ->
                    if (ownsDrawer()) ReplyKnowledgeMode.parse(item.itemId)?.let(::loadKnowledge)
                    true
                }
            }.show()
        }

        val captureEnabled = mutableMapOf<LearningTrack, Boolean>()
        val captureReady = mutableSetOf<LearningTrack>()
        val learningBusy = mutableSetOf<LearningTrack>()
        val thresholdReady = mutableSetOf<LearningTrack>()
        val styleCapture = action("读取中…").apply { isEnabled = false }
        val styleTidy = action("整理", chevron = true)
        val styleButton = action("查看")
        val styleClear = action("清空")
        fun thresholdButton(label: String) = action("读取中…", quiet = true).apply {
            isEnabled = false
            textSize = 13f
            minHeight = dp(38)
            setSingleLine(true)
            setPadding(dp(3), 0, dp(3), 0)
            contentDescription = "设置${label}的自动整理条数"
        }
        val styleThreshold = thresholdButton("口吻")
        val profileThreshold = thresholdButton("档案")
        val profileCapture = action("读取中…").apply { isEnabled = false }
        val profileTidy = action("整理", chevron = true)
        val profileButton = action("查看")
        val profileClear = action("清空")
        styleCapture.tag = "reply_style_capture"
        styleTidy.tag = "reply_style_tidy"
        styleButton.tag = "reply_style_view"
        styleClear.tag = "reply_style_clear"
        styleThreshold.tag = "reply_tidy_threshold"
        profileThreshold.tag = "reply_profile_tidy_threshold"
        profileCapture.tag = "reply_profile_capture"
        profileTidy.tag = "reply_profile_tidy"
        profileButton.tag = "reply_profile_view"
        profileClear.tag = "reply_profile_clear"

        fun learningSection(label: String, accent: Int, fill: Int, capture: TextView, tidy: TextView,
            view: TextView, clear: TextView, threshold: TextView) = LinearLayout(activity).apply {
            isBaselineAligned = false
            setPadding(dp(4), dp(4), dp(4), dp(4))
            background = theme.shape(fill, 12, theme.border)
            addView(theme.label(label, 12f, accent, bold = true).apply {
                gravity = Gravity.CENTER
            }, LinearLayout.LayoutParams(dp(30), dp(80)))
            val column = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            column.addView(buttonRow(capture, tidy, view, clear))
            column.addView(threshold, LinearLayout.LayoutParams(-1, dp(38)).apply { topMargin = dp(4) })
            addView(column, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(4) })
            tidy.contentDescription = "整理${label}，选择对话条数"
            view.contentDescription = "查看${label}"
            clear.contentDescription = "清空${label}"
        }
        val learningBodies = LearningTrack.entries.associateWith {
            LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        }
        val learningStatus = LearningTrack.entries.associateWith {
            theme.label("尚未开始整理", 12f, theme.muted).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        }
        val learningCancel = LearningTrack.entries.associateWith { action("取消整理", quiet = true).apply { visibility = View.GONE } }
        val learningRetry = LearningTrack.entries.associateWith { action("重试未完成部分", primary = true).apply { visibility = View.GONE } }
        fun learningPage(track: LearningTrack, title: String, section: View): View {
            val content = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                addView(section)
                addView(learningStatus.getValue(track), spacedRow())
                addView(learningCancel.getValue(track))
                addView(learningRetry.getValue(track))
                addView(learningBodies.getValue(track), spacedRow())
            }
            return secondaryPage(title, content)
        }
        pageHost.addPage(ReplyPage.STYLE, learningPage(LearningTrack.STYLE, "口吻",
            learningSection("口吻", theme.accent, theme.soft, styleCapture, styleTidy, styleButton, styleClear, styleThreshold)))
        pageHost.addPage(ReplyPage.PROFILE, learningPage(LearningTrack.PROFILE, "档案",
            learningSection("档案", theme.muted, theme.card, profileCapture, profileTidy, profileButton, profileClear, profileThreshold)))

        // 跨进程读写都走 SettingsProvider：面板在微信进程里，碰不到模块自己的 prefs 与文件。
        fun memoryCall(method: String, extras: Bundle?): Bundle? =
            SettingsTransport.call(activity, method, owner.account, extras)
        fun memoryArgs(track: LearningTrack) = Bundle().apply {
            putString("talker", owner.talker); putString("track", track.name)
        }
        var limitDialog: AlertDialog? = null
        val tidyMenus = mutableMapOf<LearningTrack, ManualTidyMenu>()
        val contactEditors = mutableMapOf<LearningTrack, ContactEditorUi>()
        var refreshLearning: (LearningTrack) -> Unit = {}
        fun tidyController(track: LearningTrack): ManualTidyMenu? {
            if (!ownsDrawer()) return null
            val account = owner.account ?: return null
            return tidyMenus.getOrPut(track) {
                suspend fun history(limit: Int, reserved: Set<Long>, through: Long, sizesOnly: Boolean = false): TidyHistoryReader.Result {
                    val page = MessageSniffer.replyPage(requireBottom = false)
                    check(ownsDrawer() && page.context.talker == owner.talker) { "当前聊天已变化" }
                    return ReplyDatabaseHistory.loadForTidy(activity, page, account, track, limit, reserved, through, sizesOnly)
                }
                var wasBusy = false
                ManualTidyMenu(activity, drawerScope, ::ownsDrawer, track, dispatch = { args, rows ->
                    args.putAll(memoryArgs(track))
                    TidyHistoryTransfer.send(rows, args) { memoryCall("memory_flush", it) }
                }, read = { limit, reserved, through -> history(limit, reserved, through) },
                    historySizes = { reserved, through -> history(TidySize.PAGE, reserved, through, sizesOnly = true).sizes(track) },
                    verify = ::verifyAccount, onStatus = { status ->
                        if (ownsDrawer()) {
                            val running = status.getBoolean("busy")
                            if (running) learningBusy.add(track) else learningBusy.remove(track)
                            val capture = if (track == LearningTrack.STYLE) styleCapture else profileCapture
                            val view = if (track == LearningTrack.STYLE) styleButton else profileButton
                            val clear = if (track == LearningTrack.STYLE) styleClear else profileClear
                            val threshold = if (track == LearningTrack.STYLE) styleThreshold else profileThreshold
                            capture.isEnabled = !running && track in captureReady
                            view.isEnabled = !running
                            clear.isEnabled = !running
                            threshold.isEnabled = !running && track in thresholdReady
                            learningStatus.getValue(track).text = listOfNotNull(status.getString("status"), status.getString("notice"),
                                status.getString("reason")).filter(String::isNotBlank).distinct().joinToString("\n").ifBlank { "尚未开始整理" }
                            learningCancel.getValue(track).visibility = if (running && status.getBoolean("canCancel")) View.VISIBLE else View.GONE
                            learningRetry.getValue(track).visibility = if (status.getBoolean("canRetry")) View.VISIBLE else View.GONE
                            if (wasBusy && !running) refreshLearning(track)
                            wasBusy = running
                        }
                    }, queryProgress = { memoryCall("memory_tidy_progress", memoryArgs(track)) })
            }
        }
        fun chooseTidy(track: LearningTrack, label: String, button: TextView) {
            val controller = tidyController(track) ?: run { toast("账号尚未确认，请重新打开面板"); return }
            controller.show(button, label)
        }
        fun wipe(track: LearningTrack, label: String) {
            if (!ownsDrawer()) return
            AppDialog.builder(activity, destructive = true)
                .setTitle("清空${label}？")
                .setMessage("只清除本机保存的这份${label}，不影响聊天本身，也不影响另一项。")
                .setNegativeButton("取消", null)
                .setPositiveButton("清空") { _, _ ->
                    if (!ownsDrawer()) return@setPositiveButton
                    scope.launch {
                        val result = withContext(Dispatchers.IO) {
                            runCatching { memoryCall("memory_clear", memoryArgs(track)) }.getOrNull()
                        }
                        if (!ownsDrawer()) return@launch
                        when {
                            result == null -> toast("清空失败：设置服务暂时不可用，请稍后重试")
                            result.getBoolean("cleared") -> {
                                toast("已清空${label}")
                                contactEditors.remove(track)?.dismiss()
                                refreshLearning(track)
                            }
                            else -> toast("清空失败：" + result.getString("reason").orEmpty().ifBlank { "请重试" })
                        }
                    }
                }.show()
        }
        fun bindThreshold(track: LearningTrack, button: TextView) {
            var value: Int? = null
            fun request(picked: Int?) {
                thresholdReady.remove(track)
                button.isEnabled = false
                val requestScope = if (picked == null) drawerScope else scope
                requestScope.launch {
                    val result = withContext(Dispatchers.IO) {
                        runCatching {
                            val args = memoryArgs(track)
                            if (picked == null) memoryCall("memory_threshold_get", args)
                            else memoryCall("memory_threshold_put", args.apply { putInt("value", picked) })
                        }.getOrNull()
                    }
                    if (!ownsDrawer()) return@launch
                    val field = if (picked == null) "value" else "saved"
                    if (result?.containsKey(field) == true) value = result.getInt(field)
                    else if (picked != null) toast("条数保存失败，请重试")
                    button.text = value?.let { pickerLabel(ConversationQueue.thresholdLabel(it)) } ?: "重试读取自动整理条数"
                    thresholdReady.add(track)
                    button.isEnabled = track !in learningBusy
                }
            }
            button.setOnClickListener {
                if (!ownsDrawer()) return@setOnClickListener
                if (value == null) { request(null); return@setOnClickListener }
                PopupMenu(activity, button).apply {
                    ConversationQueue.THRESHOLD_OPTIONS.forEachIndexed { order, option ->
                        menu.add(0, option, order, ConversationQueue.thresholdOption(option)).isChecked = option == value
                    }
                    menu.setGroupCheckable(0, true, true)
                    setOnMenuItemClickListener { item -> if (ownsDrawer()) request(item.itemId); true }
                }.show()
            }
            request(null)
        }

        fun editContact(track: LearningTrack, title: String, button: TextView) {
            if (!ownsDrawer()) return
            if (owner.account.isNullOrBlank()) { toast("账号尚未确认，请重新打开面板"); return }
            val content = learningBodies.getValue(track)
            if (content.childCount == 0) content.addView(theme.label("正在读取…", 13f, theme.muted))
            val editor = contactEditors.getOrPut(track) {
                ContactEditorUi(activity, drawerScope, { window.isShowing && ownsDrawer() && track !in learningBusy }, store = { method, args ->
                    check(verifyAccount()) { "聊天账号已变化，请重新打开面板" }
                    args.putAll(memoryArgs(track))
                    withContext(Dispatchers.IO) { memoryCall(method, args) }
                })
            }
            editor.show(track, title, button, embedded = content)
        }
        refreshLearning = { track ->
            editContact(track, if (track == LearningTrack.STYLE) "我的口吻" else "用户档案",
                if (track == LearningTrack.STYLE) styleButton else profileButton)
        }
        styleButton.setOnClickListener { refreshLearning(LearningTrack.STYLE) }
        profileButton.setOnClickListener { refreshLearning(LearningTrack.PROFILE) }
        val learningOpened = mutableSetOf<LearningTrack>()
        openLearning = { track ->
            showPage(if (track == LearningTrack.STYLE) ReplyPage.STYLE else ReplyPage.PROFILE)
            if (learningOpened.add(track)) {
                refreshLearning(track)
                val button = if (track == LearningTrack.STYLE) styleTidy else profileTidy
                val label = if (track == LearningTrack.STYLE) "口吻" else "档案"
                tidyController(track)?.observe(button, label)
                learningCancel.getValue(track).setOnClickListener { tidyController(track)?.cancelFullRun() }
                learningRetry.getValue(track).setOnClickListener { tidyController(track)?.retryUnfinished(button, label) }
            }
        }
        fun bindCapture(track: LearningTrack, label: String, button: TextView) {
            fun request(target: Boolean?) {
                captureReady.remove(track)
                button.isEnabled = false
                drawerScope.launch {
                    val result = withContext(Dispatchers.IO) {
                        runCatching {
                            val args = memoryArgs(track)
                            if (target == null) memoryCall("capture_get", args)
                            else memoryCall("capture_put", args.apply { putBoolean("enabled", target) })
                        }.getOrNull()
                    }
                    if (!ownsDrawer()) return@launch
                    captureReady.add(track)
                    button.isEnabled = track !in learningBusy
                    if (result == null || !result.containsKey("enabled")) {
                        captureEnabled.remove(track)
                        button.text = "重试读取"
                        button.contentDescription = "重新读取${label}积累状态"
                        if (target != null) toast("切换${label}积累失败，请重试读取")
                        return@launch
                    }
                    val enabled = result.getBoolean("enabled")
                    captureEnabled[track] = enabled
                    button.text = if (enabled) "累计中 ✓" else pickerLabel("累计")
                    button.contentDescription = if (enabled) "${label}正在积累，点按停止" else "${label}未积累，点按开始"
                    if (target != null) {
                        val message = when {
                            !result.getBoolean("available") -> "「口吻与档案」总开关还没打开"
                            enabled != target -> "切换积累失败，请重试"
                            enabled -> "已开始积累${label}"
                            else -> "已停止积累${label}"
                        }
                        toast(result.getString("reason").orEmpty().ifBlank { message })
                    }
                }
            }
            button.setOnClickListener {
                if (ownsDrawer()) request(captureEnabled[track]?.not())
            }
            request(null)
        }
        styleTidy.setOnClickListener { chooseTidy(LearningTrack.STYLE, "口吻", styleTidy) }
        styleClear.setOnClickListener { wipe(LearningTrack.STYLE, "口吻") }
        profileTidy.setOnClickListener { chooseTidy(LearningTrack.PROFILE, "档案", profileTidy) }
        profileClear.setOnClickListener { wipe(LearningTrack.PROFILE, "档案") }

        effortButton.setOnClickListener {
            if (!ownsDrawer() || effortControl.saving) return@setOnClickListener
            val current = effortControl.effort
            PopupMenu(activity, effortButton).apply {
                dev.jev.wechatmood.reply.ThinkingEffort.entries.forEach { effort ->
                    menu.add(0, effort.ordinal, effort.ordinal, effort.label).isChecked = effort == current
                }
                menu.setGroupCheckable(0, true, true)
                setOnMenuItemClickListener { item ->
                    val picked = dev.jev.wechatmood.reply.ThinkingEffort.entries.getOrNull(item.itemId)
                        ?: return@setOnMenuItemClickListener false
                    if (!ownsDrawer() || effortControl.saving) return@setOnMenuItemClickListener true
                    drawerScope.launch {
                        val saved = effortControl.select(picked) { if (ownsDrawer()) showEffort() }
                        if (ownsDrawer() && !saved) toast("思考强度保存失败，请重新选择后重试")
                    }
                    true
                }
                show()
            }
        }
        variantButton.setOnClickListener {
            PopupMenu(activity, variantButton).apply {
                listOf(1, 2, 3, 5).forEach { count ->
                    menu.add(0, count, count, count.toString() + " 条").isChecked = count == variantCount()
                }
                menu.setGroupCheckable(0, true, true)
                setOnMenuItemClickListener { item ->
                    prefs.edit().putInt(ReplySettings.KEY_VARIANT_COUNT, item.itemId).apply()
                    dev.jev.wechatmood.core.ModulePrefs.reload(force = true)
                    variantButton.text = pickerLabel(variantsLabel())
                    true
                }
                show()
            }
        }
        var roleExpanded = composition.relationship == ReplyRelationship.OTHER && composition.customRelationship.isBlank()
        var instructionExpanded = false
        val roleToggle = action("角色背景", quiet = true, chevron = true)
        val instructionToggle = action("本次补充", quiet = true, chevron = true)
        val disclosureRow = LinearLayout(activity)
        listOf(roleToggle, instructionToggle).forEachIndexed { index, toggle ->
            toggle.textSize = 12f; toggle.gravity = Gravity.START or Gravity.CENTER_VERTICAL
            toggle.maxLines = 2; toggle.ellipsize = android.text.TextUtils.TruncateAt.END
            toggle.setPadding(dp(4), dp(4), dp(4), dp(4))
            disclosureRow.addView(toggle, LinearLayout.LayoutParams(0, -2, 1f).apply { if (index > 0) marginStart = gap })
        }
        results.addView(disclosureRow, spacedRow())
        val roleEditor = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        results.addView(roleEditor, LinearLayout.LayoutParams(-1, -2))
        val customRole = EditText(activity).apply {
            hint = "填写对方名称或身份，如：小林、前同事"
            contentDescription = "自定义对方身份，最多 ${ReplyRelationship.MAX_CUSTOM_LENGTH} 字"
            textSize = 14f; setTextColor(theme.ink); setHintTextColor(theme.muted)
            inputType = InputType.TYPE_CLASS_TEXT; setSingleLine(true); minHeight = dp(48)
            filters = arrayOf(InputFilter.LengthFilter(ReplyRelationship.MAX_CUSTOM_LENGTH)); isSaveEnabled = false
            setPadding(dp(10), dp(10), dp(10), dp(10)); background = theme.shape(theme.card, 12, theme.border)
            setText(composition.customRelationship)
            visibility = if (composition.relationship == ReplyRelationship.OTHER) View.VISIBLE else View.GONE
            setOnFocusChangeListener { _, focused -> background = theme.shape(theme.card, 12, if (focused) theme.accent else theme.border) }
        }
        roleEditor.addView(customRole, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) })
        val identityBackground = EditText(activity).apply {
            hint = "这个角色的经历、偏好或相处方式（选填）"
            textSize = 14f; setTextColor(theme.ink); setHintTextColor(theme.muted)
            gravity = Gravity.TOP or Gravity.START; minLines = 2; maxLines = 4
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            filters = arrayOf(InputFilter.LengthFilter(2000)); isSaveEnabled = false
            setPadding(dp(10), dp(10), dp(10), dp(10)); background = theme.shape(theme.card, 12, theme.border)
            setText(composition.background.text)
        }
        roleEditor.addView(identityBackground, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) })
        val saveIdentityButton = action("保存角色")
        fun styleEditorAction(button: TextView) {
            button.textSize = 13f; button.setPadding(dp(4), dp(6), dp(4), dp(6))
        }
        val instructionDraft = ReplyInstructionDraft(owner.account, selectedTalker,
            read = { prefs.getString(it, null) }, write = { key, value ->
                val edit = prefs.edit()
                if (value == null) edit.remove(key) else edit.putString(key, value)
                edit.commit()
            })
        val instructionEditor = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val instruction = EditText(activity).apply {
            hint = "这次想怎么回？如：委婉拒绝、别太正式（选填）"
            textSize = 14f; setTextColor(theme.ink); setHintTextColor(theme.muted)
            gravity = Gravity.TOP or Gravity.START; minLines = 2; maxLines = 4; minHeight = dp(48)
            setPadding(dp(10), dp(10), dp(10), dp(10)); background = theme.shape(theme.card, 12, theme.border)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            filters = arrayOf(InputFilter.LengthFilter(ReplyInstructionDraft.MAX_LENGTH)); isSaveEnabled = false
            setText(instructionDraft.text)
            setOnFocusChangeListener { _, focused -> background = theme.shape(theme.card, 12, if (focused) theme.accent else theme.border) }
        }
        instructionEditor.addView(instruction, LinearLayout.LayoutParams(-1, -2))
        val saveInstructionButton = action("保存")
        val clearInstructionButton = action("清空")
        val instructionActions = LinearLayout(activity).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            isBaselineAligned = false
            // Match the role action's one-third width and spacing; keep both actions on the right.
            addView(Space(activity), LinearLayout.LayoutParams(0, -1, 1f).apply { rightMargin = dp(6) })
            listOf(saveInstructionButton, clearInstructionButton).forEachIndexed { index, button ->
                styleEditorAction(button)
                addView(button, LinearLayout.LayoutParams(0, -1, 1f).apply { if (index == 0) rightMargin = dp(6) })
            }
        }
        instructionEditor.addView(instructionActions, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        results.addView(instructionEditor, LinearLayout.LayoutParams(-1, -2))
        val generateButton = action("生成回复", primary = true)
        val topicButton = action("找找话题")
        val shorter = action("更简短", quiet = true)
        val generationActions = LinearLayout(activity)
        listOf(saveIdentityButton, generateButton, topicButton).forEachIndexed { index, button ->
            styleEditorAction(button)
            // Let large system fonts wrap instead of clipping an action or shrinking the touch target.
            generationActions.addView(button, LinearLayout.LayoutParams(0, -1, 1f).apply { if (index < 2) rightMargin = dp(6) })
        }
        results.addView(generationActions, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        val state = theme.label("", 12f, theme.muted).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            setPadding(0, dp(6), 0, dp(6))
        }
        results.addView(state)
        val stale = action("有新消息 · 重新读取", quiet = true)
        stale.visibility = View.GONE; newMessageNotice = stale
        results.addView(stale, LinearLayout.LayoutParams(-1, dp(48)).apply { bottomMargin = dp(8) })
        val replyTitle = action("", quiet = true) { composition.result?.context?.let(::showEvidence) }.apply {
            textSize = 12f; gravity = Gravity.START or Gravity.CENTER_VERTICAL; setPadding(0, 0, 0, 0)
        }
        val clearResults = action("清空结果")
        val resultHeader = LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(replyTitle, LinearLayout.LayoutParams(0, -2, 1f))
            addView(clearResults, LinearLayout.LayoutParams(-2, -2).apply { marginStart = gap })
        }
        results.addView(resultHeader)
        val topicTitle = theme.label("", 14f, bold = true)
        results.addView(topicTitle)
        val parts = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; style.spaceItems(this) }
        results.addView(parts)
        val topicHint = theme.label("", 12f, theme.muted).apply { setPadding(0, dp(6), 0, dp(4)) }
        results.addView(topicHint)
        val reasonToggle = action("为什么这样回", quiet = true, chevron = true)
        val reason = theme.label("", 12f, theme.muted).apply { visibility = View.GONE }
        fun reasonLabel() = pickerLabel(when {
            reason.visibility == View.VISIBLE -> "收起理由"
            composition.result?.topics != null -> "为什么聊这个"
            else -> "为什么这样回"
        }, expanded = reason.visibility == View.VISIBLE)
        reasonToggle.setOnClickListener {
            val expanded = reason.visibility != View.VISIBLE
            reason.visibility = if (expanded) View.VISIBLE else View.GONE
            reasonToggle.text = reasonLabel()
        }
        val resultActions = LinearLayout(activity)
        resultActions.addView(reasonToggle, LinearLayout.LayoutParams(0, -2, 1f))
        resultActions.addView(shorter, LinearLayout.LayoutParams(0, -2, 1f))
        results.addView(resultActions); results.addView(reason)
        scroll.addView(results); home.addView(scroll, LinearLayout.LayoutParams(-1, -2, 1f))
        home.addView(line(), LinearLayout.LayoutParams(-1, dp(1).coerceAtLeast(1)))
        fun registerCandidates(result: RememberedReply?) = runCatching {
            val account = owner.account ?: return@runCatching null
            if (result == null) return@runCatching null
            val texts = result.topics?.items?.flatMap { it.parts } ?: result.suggestion.parts
            FilledReplyEvidence.Candidates(texts) { candidate, filledAt, finalText ->
                // Paste and send happen after the drawer closes. Verify the original chat at both events.
                if (captureEnabled[LearningTrack.STYLE] == true && ModulePrefs.conversationLearning &&
                    owner.isCurrent(ReplyDatabaseHistory.pendingAccountScope(), MessageSniffer.currentReplyTalker())) {
                    VisibleChatCapture.recordDraft(activity, account, owner.talker, candidate, filledAt, finalText)
                }
            }
        }.getOrNull()
        var candidates = registerCandidates(remembered)
        val copy = action("复制这条", primary = true) {
            composition.selectedText?.let { text ->
                (activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                    .setPrimaryClip(ClipData.newPlainText("言外回复建议", text))
                runCatching {
                    clearDraftWatcher()
                    if (captureEnabled[LearningTrack.STYLE] != true || !ModulePrefs.conversationLearning || !ownsDrawer()) return@runCatching
                    val watcher = candidates?.watchCopy(text) ?: return@runCatching
                    val input = editor() ?: return@runCatching
                    input.addTextChangedListener(watcher)
                    removeDraftWatcher = { input.removeTextChangedListener(watcher) }
                }
                toast("已复制第 ${composition.selectedPart + 1} 条，请自行粘贴发送")
            }
        }
        val footerActions = LinearLayout(activity).apply { setPadding(0, dp(10), 0, 0) }
        footerActions.addView(copy, LinearLayout.LayoutParams(-1, -2)); home.addView(footerActions)
        val footerHint = theme.label("复制后，请自行粘贴到聊天框发送", 12f, theme.muted).apply {
            gravity = Gravity.CENTER; setPadding(0, dp(4), 0, 0)
        }
        home.addView(footerHint)
        var busy = false
        var failed = false
        var findingTopics = false
        var applyingRole = false
        var identitySaving = false
        var instructionAction: String? = null
        fun hasUnsavedIdentityBackground() = !group && composition.relationship != ReplyRelationship.UNSPECIFIED &&
            (identityBackground.text.toString() != composition.background.text ||
                composition.relationship != selectedIdentity.relationship ||
                composition.activeCustomRelationship != selectedIdentity.relationship.customValue(selectedIdentity.customText))
        fun topicKey(current: ReplyContext, draft: String, date: String) = TopicKey(current.fingerprint, current.requestedMessages,
            composition.relationship, instruction.text.toString(), draft, date, composition.activeCustomRelationship)
        fun preview(text: CharSequence, empty: String) = text.toString().trim().replace(Regex("\\s+"), " ").take(22).ifBlank { empty }
        fun collapseEditors() {
            roleExpanded = false; instructionExpanded = false
            if (customRole.hasFocus() || identityBackground.hasFocus() || instruction.hasFocus()) {
                body.requestFocus()
                (activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
                    ?.hideSoftInputFromWindow(body.windowToken, 0)
            }
        }
        fun controls(generatingRequest: Boolean) {
            val generating = generatingRequest || applyingRole || identitySaving || instructionAction != null
            val reading = reference.loading
            val ready = reference.context
            busy = generating
            progress.showLoading(when {
                instructionAction != null -> "正在${instructionAction}本次补充…"
                identitySaving -> "正在保存角色…"
                applyingRole -> "正在应用角色…"
                generating && findingTopics -> "正在准备 5 个新话题…"
                generating -> "正在根据 ${ready?.messages?.size ?: 0} 条消息生成回复…"
                reading -> "正在读取最近 ${composition.historyLimit} 条消息…"
                else -> null
            })
            generateButton.isEnabled = !generating && !reading && composition.hasValidRelationship && !hasUnsavedIdentityBackground()
            generateButton.text = when {
                hasUnsavedIdentityBackground() && !generating -> "先保存"
                generating -> if (findingTopics) "生成回复" else "生成中…"
                reading -> "读取中…"
                !composition.hasValidRelationship -> "先填身份"
                ready == null -> "重新读取"
                failed -> "重试生成"
                ready.source == ReplyContextSource.LOADED_PAGE -> "生成回复"
                composition.result == null || composition.result?.topics != null -> "生成回复"
                !composition.canUse -> "重新生成"
                else -> "重新生成"
            }
            shorter.isEnabled = !generating && !reading && ready != null && composition.canUse && !hasUnsavedIdentityBackground()
            shorter.visibility = if (composition.result == null || composition.result?.topics != null) View.GONE else View.VISIBLE
            val batch = composition.result?.topics
            val currentTopicKey = ready?.let { topicKey(it.copy(background = composition.background), editor()?.text?.toString().orEmpty(), java.time.LocalDate.now().toString()) }
            val sameTopicInputs = composition.canUse && batch != null && batch.key == currentTopicKey
            topicButton.isEnabled = !generating && !reading && composition.hasValidRelationship && !hasUnsavedIdentityBackground()
            topicButton.text = when {
                generating && findingTopics -> "寻找中…"
                sameTopicInputs -> "换个话题"
                else -> "找找话题"
            }
            topicHint.visibility = if (batch == null) View.GONE else View.VISIBLE
            topicHint.text = when {
                !sameTopicInputs -> "参考内容、对方背景或本次要求已变化，请生成新的一组"
                batch?.hasNext == true -> "本组还有 ${batch.items.size - batch.shownCount} 个，点「换个话题」立即切换"
                else -> "本组已看完，再点「换个话题」生成新的一组"
            }
            instruction.isEnabled = !generating; rolePicker.isEnabled = !generating; stale.isEnabled = !generating
            customRole.isEnabled = !generating
            customRole.visibility = if (composition.relationship == ReplyRelationship.OTHER) View.VISIBLE else View.GONE
            val editingIdentity = composition.relationship != ReplyRelationship.UNSPECIFIED && !group
            val hasRoleDetails = editingIdentity || composition.relationship == ReplyRelationship.OTHER
            roleToggle.visibility = if (hasRoleDetails) View.VISIBLE else View.GONE
            roleEditor.visibility = if (hasRoleDetails && roleExpanded) View.VISIBLE else View.GONE
            instructionEditor.visibility = if (instructionExpanded) View.VISIBLE else View.GONE
            saveInstructionButton.isEnabled = !generating && instructionDraft.hasChanges
            clearInstructionButton.isEnabled = !generating
            saveInstructionButton.text = if (instructionAction == "保存") "保存中…" else "保存"
            clearInstructionButton.text = if (instructionAction == "清空") "清空中…" else "清空"
            roleToggle.isEnabled = !generating; instructionToggle.isEnabled = !generating
            val roleSectionTitle = if (group) "角色名称" else "角色背景"
            roleToggle.text = pickerLabel(roleSectionTitle + if (hasUnsavedIdentityBackground()) " · 未保存" else "", roleExpanded) + "\n" +
                preview(if (group) customRole.text else identityBackground.text, "未填写，点此编辑")
            instructionToggle.text = pickerLabel("本次补充", instructionExpanded) + "\n" + preview(instruction.text, "可选，点此填写")
            roleToggle.contentDescription = "$roleSectionTitle，${if (roleExpanded) "已展开，点击收起" else "已收起，点击展开"}"
            instructionToggle.contentDescription = "本次补充，${if (instructionExpanded) "已展开，点击收起" else "已收起，点击展开"}"
            generateButton.contentDescription = "${generateButton.text}，已读取 ${ready?.messages?.size ?: 0} 条消息"
            identityBackground.visibility = if (editingIdentity) View.VISIBLE else View.GONE
            saveIdentityButton.visibility = if (!group && composition.relationship != ReplyRelationship.UNSPECIFIED) View.VISIBLE else View.GONE
            identityBackground.isEnabled = !generating
            saveIdentityButton.isEnabled = !generating && composition.hasValidRelationship
            saveIdentityButton.text = if (identitySaving) "保存中…" else "保存角色"
            rolePicker.text = pickerLabel(roleLabel())
            rolePicker.contentDescription = "选择对方身份，当前${composition.relationship.displayLabel(composition.customRelationship)}"
            historyPicker.isEnabled = !generating
            historyPicker.text = pickerLabel(historyLabel())
            historyPicker.contentDescription = "选择参考聊天消息条数，当前最近 ${composition.historyLimit} 条"
            copy.isEnabled = !generating && !reading && composition.canUse
            clearResults.isEnabled = !applyingRole && !identitySaving
            copy.text = "复制这条"
            footerActions.visibility = if (composition.result == null) View.GONE else View.VISIBLE
            footerHint.visibility = footerActions.visibility
            footerHint.text = if (!composition.canUse) "身份、背景或参考范围已改变，请重新生成"
                else "复制后，请自行粘贴到聊天框发送"
            state.visibility = if (state.text.isBlank()) View.GONE else View.VISIBLE
            if (window.isShowing) fitWindow()
        }
        roleToggle.setOnClickListener {
            if (!ownsDrawer() || busy) return@setOnClickListener
            val expand = !roleExpanded
            collapseEditors(); roleExpanded = expand; controls(false)
        }
        instructionToggle.setOnClickListener {
            if (!ownsDrawer() || busy) return@setOnClickListener
            val expand = !instructionExpanded
            collapseEditors(); instructionExpanded = expand; controls(false)
        }
        fun revealReply() {
            collapseEditors(); controls(false)
            scroll.post { if (ownsDrawer() && composition.result != null) scroll.smoothScrollTo(0, resultHeader.top) }
        }
        fun renderParts() {
            parts.removeAllViews()
            val result = composition.result
            resultHeader.visibility = if (result == null) View.GONE else View.VISIBLE
            val batch = result?.topics
            topicTitle.text = batch?.current?.title.orEmpty()
            topicTitle.visibility = if (batch == null) View.GONE else View.VISIBLE
            val kind = if (batch == null) "${result?.suggestion?.parts?.size ?: 0} 条建议" else "话题 ${batch.shownCount} / ${batch.items.size}"
            replyTitle.text = result?.let { "${it.relationship.displayLabel(it.customRelationship)} · $kind${if (!composition.canUse) "（上次结果）" else ""} · 查看依据" }.orEmpty()
            result?.suggestion?.parts?.forEachIndexed { index, text ->
                val selected = composition.selectedPart == index
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(8), dp(12), dp(8)); minimumHeight = dp(48)
                    background = theme.shape(if (selected) theme.soft else theme.card, 12, if (selected) theme.accent else theme.border)
                    addView(theme.label("${index + 1} / ${result.suggestion.parts.size}${if (selected) " · 已选" else " · 点选"}", 12f, theme.muted))
                    addView(theme.label(text, 14f).apply { setPadding(0, dp(3), 0, 0) })
                    isClickable = true; isFocusable = true
                    contentDescription = "第 ${index + 1} 条，共 ${result.suggestion.parts.size} 条${if (selected) "，已选" else ""}，$text"
                    setOnClickListener { composition.select(index); renderParts(); controls(busy) }
                }
                parts.addView(row, LinearLayout.LayoutParams(-1, -2))
            }
            reason.text = result?.suggestion?.reason.orEmpty()
            reasonToggle.visibility = if (reason.text.isBlank()) View.GONE else View.VISIBLE
            if (reason.text.isBlank()) reason.visibility = View.GONE
            reasonToggle.text = reasonLabel()
        }
        clearResults.setOnClickListener {
            if (!ownsDrawer() || applyingRole || identitySaving) return@setOnClickListener
            session.cancel()
            job?.cancel()
            composition.clearResult()
            candidates = null
            history.forget(selectedTalker, owner.historyScope)
            failed = false
            findingTopics = false
            state.text = ""
            state.setTextColor(theme.muted)
            renderParts()
            controls(false)
            scroll.smoothScrollTo(0, 0)
        }
        var saveRevision = 0L
        fun saveIdentity() {
            if (group || !ownsDrawer()) return
            if (owner.key == null) { toast("账号或联系人尚未确认，本次身份不会保存"); return }
            val revision = ++saveRevision
            val value = ReplyIdentitySetting(composition.relationship, composition.customRelationship)
            // The immutable owner and original verified page remain attached even after closing/switching.
            ReplyIdentityBridge.save(activity, owner, value, { ReplyDatabaseHistory.replyAccount(live) }) { saved ->
                activity.runOnUiThread {
                    if (ownsDrawer() && revision == saveRevision && !saved) toast("身份保存失败，请重新选择后重试")
                }
            }
        }
        saveIdentityButton.setOnClickListener {
            if (!ownsDrawer() || busy || group) return@setOnClickListener
            if (!composition.hasValidRelationship) { customRole.requestFocus(); toast("请先填写对方身份"); return@setOnClickListener }
            if (owner.key == null) { toast("账号或联系人尚未确认，请重新打开后保存"); return@setOnClickListener }
            val identityValue = ReplyIdentitySetting(composition.relationship, composition.customRelationship,
                selectedIdentity.roleId, selectedIdentity.roleRevision)
            val backgroundText = identityBackground.text.toString()
            ++saveRevision
            savingRoleWindow = window
            identitySaving = true; controls(false)
            scope.launch {
                try {
                    check(verifyAccount()) { "当前聊天或账号已变化" }
                    val saved = ReplyIdentityBridge.saveRole(activity, owner, identityValue, backgroundText,
                        { ReplyDatabaseHistory.replyAccount(live) })
                    if (window === dialog && generation == ModulePrefs.analysisSettings()?.generation &&
                        owner.isCurrent(ReplyDatabaseHistory.pendingAccountScope(), MessageSniffer.currentReplyTalker())) {
                        rolesRevision = saved.catalogRevision
                        drawerRolesRevision = rolesRevision
                    }
                    if (ownsDrawer()) {
                        selectedIdentity = saved.identity
                        composition.background = saved.background
                        collapseEditors()
                        renderParts(); toast("角色和背景已保存")
                    }
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { if (ownsDrawer()) toast("身份或背景保存失败，请重试") }
                finally {
                    if (savingRoleWindow === window) savingRoleWindow = null
                    identitySaving = false
                    if (ownsDrawer()) controls(false) else if (window === dialog) hide()
                }
            }
        }
        var instructionClearDialog: AlertDialog? = null
        fun persistInstruction(clear: Boolean) {
            if (!ownsDrawer() || busy) return
            instructionAction = if (clear) "清空" else "保存"
            controls(false)
            scope.launch {
                try {
                    check(verifyAccount()) { "当前聊天或账号已变化" }
                    withContext(Dispatchers.IO) {
                        if (clear) instructionDraft.clear() else instructionDraft.save()
                    }
                    if (ownsDrawer()) {
                        if (clear) instruction.setText(instructionDraft.text) else collapseEditors()
                        toast(if (clear) "已清空" else "本次补充已保存")
                    }
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    if (ownsDrawer()) toast("本次补充${if (clear) "清空" else "保存"}失败：" + (e.message ?: "请重试"))
                } finally {
                    instructionAction = null
                    if (ownsDrawer()) controls(false)
                }
            }
        }
        saveInstructionButton.setOnClickListener { persistInstruction(clear = false) }
        clearInstructionButton.setOnClickListener {
            if (!ownsDrawer() || busy || instructionClearDialog?.isShowing == true) return@setOnClickListener
            if (instructionDraft.hasContent) {
                instructionClearDialog = AppDialog.builder(activity, destructive = true)
                    .setTitle("清空本次补充？")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("清空") { _, _ -> persistInstruction(clear = true) }
                    .show()
            } else persistInstruction(clear = true)
        }
        identityBackground.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) { if (ownsDrawer()) controls(busy) }
        })
        customRole.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (applyingRole || !ownsDrawer()) return
                composition.customRelationship = s?.toString().orEmpty()
                failed = false; renderParts(); controls(busy)
            }
        })
        fun showRoleMenu(savedRoles: List<ReplyRole>, libraryAvailable: Boolean = true) {
            PopupMenu(activity, rolePicker).apply {
                // Persisted presets and custom roles share the app's catalog; never resurrect deleted presets.
                val choices = if (libraryAvailable) listOf(ReplyRelationship.UNSPECIFIED, ReplyRelationship.OTHER)
                    else ReplyRelationship.entries
                choices.forEach { relationship ->
                    menu.add(0, relationship.ordinal, relationship.ordinal, relationship.label).isChecked = relationship == composition.relationship
                }
                savedRoles.forEachIndexed { index, role -> menu.add(1, 1000 + index, 1000 + index, "角色库 · " + role.name) }
                menu.setGroupCheckable(0, true, true)
                setOnMenuItemClickListener { item ->
                    if (item.groupId == 1) {
                        if (!busy && ownsDrawer() && !group) {
                            val selected = savedRoles[item.itemId - 1000]
                            applyingRole = true
                            job?.cancel(); session.cancel(); controls(true)
                            scope.launch {
                                try {
                                    if (!verifyAccount()) return@launch
                                    val applied = ReplyIdentityBridge.applyRole(activity, owner, selected, { ReplyDatabaseHistory.replyAccount(live) })
                                    if (!ownsDrawer()) return@launch
                                    selectedIdentity = applied.identity
                                    composition.relationship = applied.identity.relationship
                                    composition.customRelationship = applied.identity.customText
                                    composition.background = applied.background
                                    identityBackground.setText(applied.background.text)
                                    customRole.setText(applied.identity.customText)
                                    failed = false; renderParts()
                                } catch (e: CancellationException) { throw e }
                                catch (_: Exception) { if (ownsDrawer()) toast("角色应用失败，请重新选择") }
                                finally { applyingRole = false; if (ownsDrawer()) controls(false) }
                            }
                        }
                        return@setOnMenuItemClickListener true
                    }
                    if (!busy && ownsDrawer()) {
                        val wasEditingCustomRole = customRole.hasFocus()
                        composition.relationship = ReplyRelationship.entries[item.itemId]
                        selectedIdentity = ReplyIdentitySetting(composition.relationship)
                        composition.customRelationship = ""
                        composition.background = ContactBackground()
                        customRole.setText("")
                        identityBackground.setText("")
                        roleExpanded = composition.relationship == ReplyRelationship.OTHER
                        instructionExpanded = false
                        saveIdentity()
                        failed = false
                        renderParts(); controls(false)
                        val keyboard = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                        if (composition.relationship == ReplyRelationship.OTHER) {
                            customRole.requestFocus(); customRole.setSelection(customRole.text.length)
                            customRole.post { if (window === dialog && customRole.isShown && customRole.hasFocus())
                                keyboard?.showSoftInput(customRole, InputMethodManager.SHOW_IMPLICIT) }
                        } else if (wasEditingCustomRole) {
                            customRole.clearFocus(); body.requestFocus(); keyboard?.hideSoftInputFromWindow(customRole.windowToken, 0)
                        }
                    }
                    true
                }
            }.show()
        }
        var roleMenuLoading = false
        rolePicker.setOnClickListener {
            if (!roleMenuLoading && !busy && ownsDrawer()) {
                roleMenuLoading = true
                scope.launch {
                    try {
                        val saved = if (group || owner.key == null) emptyList() else ReplyIdentityBridge.roles(activity)
                        if (ownsDrawer() && !busy) showRoleMenu(saved, libraryAvailable = !group && owner.key != null)
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { if (ownsDrawer()) { toast("角色库暂时不可用，请稍后重试"); showRoleMenu(emptyList()) } }
                    finally { roleMenuLoading = false }
                }
            }
        }
        invalidateRequest = { reference.cancel(); state.text = "请重新配置回复模型"; failed = true; controls(false) }
        fun remember() {
            if (ownsDrawer()) composition.result?.let { history.remember(it, owner.historyScope) }
        }
        fun prepareHistory(limit: Int) {
            if (busy) return
            if (!ownsDrawer()) { window.dismiss(); return }
            if (!canGenerate()) { configure(); return }
            historyJob?.cancel()
            NativeVoiceBridge.retryFailures()
            composition.historyLimit = limit
            val ticket = reference.begin(limit)
            snapshot = null; stale.visibility = View.GONE
            failed = false
            state.text = ""; state.setTextColor(theme.muted)
            renderParts(); controls(false)
            val loaded = runCatching { MessageSniffer.replyContext(requireBottom = false, targetImage = targetImage) }.getOrElse {
                reference.fail(ticket); state.text = it.message ?: "读取聊天失败，请重试"; controls(false); return
            }
            if (loaded.talker != selectedTalker) { reference.cancel(); window.dismiss(); return }
            historyJob = scope.launch {
                try {
                    if (!verifyAccount()) { window.dismiss(); return@launch }
                    val pending = ReplyDatabaseHistory.load(loaded, limit)
                    val voiceCount = pending.messages.count { it.voice != null }
                    var voiceIndex = 0
                    val current = VoicePreparation.reply(pending) { source ->
                        ensureActive()
                        state.text = "正在转写语音 ${++voiceIndex}/$voiceCount…"
                        NativeVoiceBridge.transcribe(source) {
                            ownsDrawer() && ModulePrefs.canGenerateReply && reference.isCurrent(ticket)
                        }
                    }
                    ensureActive()
                    if (!ownsDrawer() || !ModulePrefs.canGenerateReply) return@launch
                    if (!verifyAccount()) { window.dismiss(); return@launch }
                    if (current.targetImage == null && current.messages.all { it.voiceState == VoiceState.FAILED }) {
                        reference.fail(ticket)
                        state.text = "尚无可用正文，语音可能未能转写，请在条数菜单中重试"
                        return@launch
                    }
                    if (!reference.complete(ticket, current, MessageSniffer.currentReplyTalker())) return@launch
                    snapshot = current
                    state.text = when {
                        current.targetImage != null -> "已附上所选消息的图片" +
                            if (current.messages.isEmpty()) "。" else "，参考上下文含 ${current.messages.size} 条文字或语音。"
                        current.messages.any { it.voiceState == VoiceState.FAILED } ->
                            "${current.messages.count { it.voiceState == VoiceState.FAILED }} 条语音未能转写，将明确标注缺失；可在条数菜单中重试。"
                        current.historyFailure != null -> "仅读取到页面 ${current.messages.size} 条。历史暂不可用，可切换条数重试。"
                        current.messages.size < limit -> "本次读取到 ${current.messages.size} 条消息（含语音转写），将按实际内容回复。"
                        else -> ""
                    }
                    updateNotice()
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) {
                    if (reference.isCurrent(ticket) && ownsDrawer()) state.text = "历史读取失败，请重试"
                } finally {
                    if (reference.isCurrent(ticket) && ownsDrawer()) { reference.fail(ticket); controls(busy) }
                }
            }
        }
        var limitSaveRevision = 0L
        fun selectHistory(limit: Int) {
            if (busy || !ownsDrawer()) return
            composition.historyLimit = limit
            historyJob?.cancel()
            reference.cancel(); snapshot = null; stale.visibility = View.GONE
            failed = false; state.text = ""; renderParts(); controls(false)
            val revision = ++limitSaveRevision
            if (owner.account == null) toast("账号尚未确认，本次条数不会保存")
            else ReplyLimitBridge.save(activity, owner, limit, { ReplyDatabaseHistory.replyAccount(live) }) { saved ->
                activity.runOnUiThread {
                    if (ownsDrawer() && revision == limitSaveRevision && !saved) toast("条数保存失败，请重新选择后重试")
                }
            }
            prepareHistory(limit)
        }
        historyPicker.setOnClickListener {
            PopupMenu(activity, historyPicker).apply {
                ReplyHistorySelection.OPTIONS.forEach { limit ->
                    menu.add(0, limit, limit, "最近 $limit 条消息").isChecked = limit == composition.historyLimit
                }
                menu.add(0, -1, 101, "自定义…").isChecked = composition.historyLimit !in ReplyHistorySelection.OPTIONS
                menu.setGroupCheckable(0, true, true)
                reference.context?.let { menu.add(1, 1, 102, "查看已读取的 ${it.messages.size} 条消息") }
                menu.add(1, 2, 103, "重新读取")
                setOnMenuItemClickListener { item ->
                    if (ownsDrawer() && !busy) when {
                        item.groupId == 1 && item.itemId == 1 -> reference.context?.let(::showEvidence)
                        item.groupId == 1 && item.itemId == 2 -> prepareHistory(composition.historyLimit)
                        item.itemId == -1 -> {
                            limitDialog?.dismiss()
                            limitDialog = messageCountDialog(activity, "自定义参考条数", ReplyContext.MAX_MESSAGES,
                                composition.historyLimit) { if (ownsDrawer()) selectHistory(it) }
                        }
                        else -> selectHistory(item.itemId)
                    }
                    true
                }
            }.show()
        }
        fun generate(direction: String = "", findTopics: Boolean = false) {
            if (effortControl.saving) { toast("思考强度正在保存，请稍候"); return }
            if (busy || reference.loading) return
            if (hasUnsavedIdentityBackground()) { toast("请先保存身份和背景"); return }
            if (!composition.hasValidRelationship) { customRole.requestFocus(); toast("请先填写对方身份"); return }
            if (!ownsDrawer()) { window.dismiss(); return }
            if (!canGenerate()) { configure(); return }
            val current = reference.context?.copy(background = composition.background) ?: run { prepareHistory(composition.historyLimit); return }
            val latest = MessageSniffer.replyBoundary()
            if (latest != null && latest != current.latestLoadedId && current.messages.none { it.id == latest }) {
                prepareHistory(composition.historyLimit); toast("聊天有更新，读取完成后再点生成"); return
            }
            val input = editor()
            if (input == null && current.targetImage == null) { toast("请先切换到文字输入"); return }
            // Read existing draft for context only. Never write to the host's chat editor.
            val baselineDraft = input?.text?.toString().orEmpty()
            val relationship = composition.relationship
            val customRelationship = composition.activeCustomRelationship
            val notes = instruction.text.toString()
            val time = if (findTopics) TopicCalendar.current() else null
            val requestedTopicKey = time?.let { topicKey(current, baselineDraft, it.date) }
            if (requestedTopicKey != null && composition.nextTopic(requestedTopicKey)) {
                failed = false; state.text = ""; reason.visibility = View.GONE
                renderParts(); revealReply(); remember(); return
            }
            job?.cancel()
            val config = ModulePrefs.replySettings()
            val ticket = session.begin(current.talker, current.fingerprint)
            val previous = if (composition.result?.topics == null) composition.previousText else ""
            val previousTopics = composition.result?.takeIf { composition.canUse }?.topics?.items.orEmpty()
            state.text = ""; state.setTextColor(theme.muted)
            failed = false; findingTopics = findTopics
            collapseEditors()
            (activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
                ?.hideSoftInputFromWindow(instruction.windowToken, 0)
            body.requestFocus()
            controls(true)
            job = scope.launch {
                try {
                    if (!verifyAccount()) { window.dismiss(); return@launch }
                    val knowledge = withContext(Dispatchers.IO) { ReplyKnowledge.forChat(activity, current) }
                    // Upload only the prepared evidence, after rechecking configuration, conversation and settings.
                    ensureActive()
                    if (!session.accepts(ticket, MessageSniffer.currentReplyTalker()) || !ownsDrawer() || !ModulePrefs.canGenerateReply || current.background != composition.background) return@launch
                    val beforeSend = ModulePrefs.replySettings()
                    if (beforeSend.endpoint != config.endpoint || beforeSend.model != config.model || beforeSend.apiKey != config.apiKey || beforeSend.effort != config.effort) {
                        state.text = "配置已改变，请重试"; return@launch
                    }
                    // 口吻只在这里接一次：没有数据时 personalStyle 为空串，请求体与本改动之前逐字节相同。
                    // 通用口吻（面板手写）作为兜底一起读；联系人专属口吻非空时它不参与请求。
                    // 用量记账同样只接数据：动作名区分「生成」与「找话题」，联系人标签在微信进程里解析。
                    // 这三件事都要读设置，统一放到 IO 线程，避免生成前的最后一次主线程读盘。
                    val (styled, generalStyle, usageRecorder) = withContext(Dispatchers.IO) {
                        Triple(
                            current.copy(personalStyle = dev.jev.wechatmood.memory.HostVoiceStyle.read(activity,
                                owner.account, current.talker)),
                            dev.jev.wechatmood.memory.HostVoiceStyle.readGeneral(activity),
                            dev.jev.wechatmood.usage.UsageScope.host(owner.account, current.talker,
                                if (findTopics) "找话题" else "帮我回").recorder())
                    }
                    val client = ReplyHttpClient(recordUsage = usageRecorder)
                    val topics = if (findTopics) client.findTopics(config, styled, baselineDraft, notes, knowledge, relationship,
                        requireNotNull(time), previousTopics, customRelationship) else null
                    val suggestion = if (findTopics) null else client.generate(config, styled, baselineDraft, direction, knowledge,
                        previous, focusId, relationship, customRelationship, generalStyle)
                    val activeConfig = ModulePrefs.replySettings()
                    if (!session.accepts(ticket, MessageSniffer.currentReplyTalker()) || !ownsDrawer() || !ModulePrefs.canGenerateReply) return@launch
                    if (!verifyAccount()) { window.dismiss(); return@launch }
                    if (activeConfig.endpoint != config.endpoint || activeConfig.model != config.model || activeConfig.apiKey != config.apiKey || activeConfig.effort != config.effort) {
                        state.text = "配置已改变，请重试"; return@launch
                    }
                    val accepted = if (topics != null) composition.acceptTopics(current, topics, requireNotNull(requestedTopicKey), focusId)
                        else composition.accept(current, requireNotNull(suggestion), notes, focusId, relationship, customRelationship)
                    if (!accepted) return@launch
                    candidates = registerCandidates(composition.result)
                    snapshot = current
                    reason.visibility = View.GONE; renderParts()
                    state.text = ""
                    revealReply()
                    remember(); updateNotice()
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    if (session.accepts(ticket, MessageSniffer.currentReplyTalker()) && ownsDrawer()) {
                        failed = true
                        state.text = "${if (findTopics) "找话题" else "生成"}失败${if (composition.result == null) "" else " · 保留上次建议"}"
                        state.setTextColor(theme.error)
                        toast(e.message ?: "暂时无法生成，请重试")
                    }
                } finally {
                    if (session.accepts(ticket, talker) && ownsDrawer()) controls(false)
                }
            }
        }
        generateButton.setOnClickListener {
            generate(instruction.text.toString().ifBlank { if (composition.canUse) "换一种自然表达，不要重复上一组建议" else "" })
        }
        topicButton.setOnClickListener { generate(findTopics = true) }
        instruction.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                instructionDraft.text = s?.toString().orEmpty()
                controls(busy)
            }
        })
        shorter.setOnClickListener { generate(instruction.text.toString() + "\n保持原意，更简短一点") }
        stale.setOnClickListener { prepareHistory(composition.historyLimit) }
        renderParts(); controls(false)
        window.setContentView(body)
        window.setOnDismissListener {
            drawerScope.cancel()
            reportDialog?.dismiss()
            reportHistory.dismiss()
            reportPanel.dismiss()
            limitDialog?.dismiss()
            instructionClearDialog?.dismiss()
            tidyMenus.values.forEach { it.dismiss() }
            contactEditors.values.forEach { it.dismiss() }
            if (dialog !== window) return@setOnDismissListener
            remember(); job?.cancel(); historyJob?.cancel(); reference.cancel(); session.cancel()
            progress.showLoading(null)
            if (dialog === window) { dialog = null; newMessageNotice = null; snapshot = null; invalidateRequest = null }
        }
        window.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent); setGravity(Gravity.BOTTOM)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND); setDimAmount(0.32f)
        }
        window.show()
        reportPanel.watch(reportHeading) { reportHeading.showStatus(it.getString("phase"), it.getBoolean("unread"), it.getString("detail"), reportPanel.busy) }
        fitWindow()
        loadKnowledge()
        body.requestFocus(); updateNotice()
        if (reference.context == null && canGenerate()) prepareHistory(composition.historyLimit)
        bindThreshold(LearningTrack.STYLE, styleThreshold)
        bindThreshold(LearningTrack.PROFILE, profileThreshold)
        bindCapture(LearningTrack.STYLE, "口吻", styleCapture)
        bindCapture(LearningTrack.PROFILE, "档案", profileCapture)
        return true
    }
    private fun canGenerate() = ModulePrefs.canGenerateReply
    private fun configure() {
        AppDialog.builder(activity).setTitle("先连接回复模型")
            .setMessage("打开言外「回复」，进入模型配置，保存回复模型后即可手动生成。")
            .setPositiveButton("去配置") { _, _ -> openSettings() }.setNegativeButton("稍后", null).show()
    }
    private fun contextSummary(context: ReplyContext): String {
        val first = context.messages.firstOrNull()?.time ?: 0
        val last = context.messages.lastOrNull()?.time ?: 0
        fun time(value: Long) = if (value <= 0) "时间未知" else java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.CHINA).format(java.util.Date(value))
        val voices = context.messages.count { it.voiceState == VoiceState.READY }
        val missing = context.messages.count { it.voiceState == VoiceState.FAILED }
        return "${time(first)} — ${time(last)} · 含 $voices 条语音转写${if (missing > 0) " · $missing 条转写失败" else ""}${if (context.trimmed) " · 已截取" else ""}" +
            (context.targetImage?.let { "\n已附图 · ${it.speaker} · ${time(it.time)}" } ?: "") +
            (context.historyFailure?.let { "\n$it" } ?: "")
    }
    private fun showEvidence(context: ReplyContext) {
        val source = if (context.source == ReplyContextSource.LOCAL_HISTORY) "本机聊天历史 · 选择最近 ${context.requestedMessages} 条，实际 ${context.messages.size} 条文字或语音"
            else "仅页面已加载片段 · 跳过 ${context.omittedMedia} 条其他媒体"
        val info = "$source\n${contextSummary(context)}\n\n" +
            context.messages.joinToString("\n\n") { "${it.speaker} · ${ReplyProtocol.formatTime(it.time)}${if (it.voice != null) " · 语音转写" else ""}\n${it.text}" }
        AppDialog.builder(activity).setTitle("本次参考的聊天").setMessage(info).setPositiveButton("关闭", null).show()
    }
    private fun openSettings() = runCatching {
        activity.startActivity(Intent().setComponent(ComponentName("dev.jev.wechatmood", "dev.jev.wechatmood.MainActivity"))
            .putExtra("reply_tab", true))
    }.onFailure { toast("请从桌面打开言外，进入回复建议") }
    private fun clearDraftWatcher() {
        runCatching { removeDraftWatcher?.invoke() }
        removeDraftWatcher = null
    }
    fun hide() {
        clearDraftWatcher()
        plusEntry.clear()
        openingJob?.cancel(); ownerEpoch = null
        dialog?.dismiss(); job?.cancel(); historyJob?.cancel(); session.cancel()
        talker = null
    }
    fun dispose() { hide(); scope.cancel() }
    private fun views(root: View): List<View> = buildList {
        fun visit(v: View, depth: Int) {
            if (depth > 40 || size > 4000 || v.visibility != View.VISIBLE) return
            add(v); if (v is ViewGroup) for (i in 0 until v.childCount) visit(v.getChildAt(i), depth + 1)
        }
        visit(root, 0)
    }
    private fun toast(message: String) = Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
}
