package dev.jev.wechatmood.hook


import android.app.Activity
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.*
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.core.ModulePrefs
import dev.jev.wechatmood.core.ReplyContextScope
import dev.jev.wechatmood.core.ReplyContextSwitches
import dev.jev.wechatmood.core.SettingsTransport
import dev.jev.wechatmood.memory.ConversationQueue
import dev.jev.wechatmood.memory.LearningTrack
import dev.jev.wechatmood.memory.ManualTidy
import dev.jev.wechatmood.memory.TidySize
import dev.jev.wechatmood.memory.TidyHistoryReader
import dev.jev.wechatmood.memory.TidyHistoryTransfer
import dev.jev.wechatmood.reply.*
import kotlinx.coroutines.*

import dev.jev.wechatmood.ui.ContactEditorUi
import dev.jev.wechatmood.ui.ManualTidyMenu

/** Per-track capture, tidy progress and contact editing for one drawer owner. */
internal class ReplyDrawerLearningController(private val activity: Activity, private val owner: ReplyIdentityOwner,
    private val scope: CoroutineScope, private val drawerScope: CoroutineScope, private val drawer: ReplyDrawerView,
    private val visible: () -> Boolean, private val ownsDrawer: () -> Boolean, private val verifyAccount: suspend () -> Boolean) {
    private val captureEnabled = mutableMapOf<LearningTrack, Boolean>()
    private val captureReady = mutableSetOf<LearningTrack>()
    private val learningBusy = mutableSetOf<LearningTrack>()
    private val thresholdReady = mutableSetOf<LearningTrack>()
    private val usageReady = mutableSetOf<LearningTrack>()
    private val usageRetry = mutableSetOf<LearningTrack>()
    private val usageLoading = mutableSetOf<LearningTrack>()
    private val usage = mutableMapOf<LearningTrack, ReplyContextSwitches>()
    // 跨进程读写都走 SettingsProvider：面板在微信进程里，碰不到模块自己的 prefs 与文件。
    private val tidyMenus = mutableMapOf<LearningTrack, ManualTidyMenu>()
    private val contactEditors = mutableMapOf<LearningTrack, ContactEditorUi>()
    private val learningOpened = mutableSetOf<LearningTrack>()
    private fun ReplyDrawerView.memoryCall(method: String, extras: Bundle?): Bundle? =
        SettingsTransport.call(activity, method, owner.account, extras)
    private fun ReplyDrawerView.memoryArgs(track: LearningTrack) = Bundle().apply {
        putString("talker", owner.talker); putString("track", track.name)
    }
    private fun ReplyDrawerView.tidyController(track: LearningTrack): ManualTidyMenu? {
        if (!ownsDrawer()) return null
        val account = owner.account ?: return null
        return tidyMenus.getOrPut(track) {
            suspend fun history(limit: Int, reserved: Set<Long>, through: Long, sizesOnly: Boolean = false): TidyHistoryReader.Result {
                val page = MessageSniffer.replyPage(requireBottom = false)
                check(ownsDrawer() && page.context.talker == owner.talker) { "当前聊天已变化" }
                return ReplyDatabaseHistory.loadForTidy(activity, page, account, track, limit, reserved, through, sizesOnly)
            }
            var wasBusy = false
            ManualTidyMenu(activity, drawerScope, ownsDrawer, track, dispatch = { args, rows ->
                args.putAll(memoryArgs(track))
                TidyHistoryTransfer.send(rows, args) { memoryCall("memory_flush", it) }
            }, read = { limit, reserved, through -> history(limit, reserved, through) },
                historySizes = { reserved, through -> history(TidySize.PAGE, reserved, through, sizesOnly = true).sizes(track) },
                verify = verifyAccount, onStatus = { status ->
                    if (ownsDrawer()) {
                        val running = status.getBoolean("busy")
                        if (running) learningBusy.add(track) else learningBusy.remove(track)
                        val capture = if (track == LearningTrack.STYLE) styleCapture else profileCapture
                        val clear = if (track == LearningTrack.STYLE) styleClear else profileClear
                        val threshold = if (track == LearningTrack.STYLE) styleThreshold else profileThreshold
                        val usageSwitches = if (track == LearningTrack.STYLE) styleUsageSwitches else profileUsageSwitches
                        capture.isEnabled = !running && track in captureReady
                        clear.isEnabled = !running
                        threshold.isEnabled = !running && track in thresholdReady
                        usageSwitches.values.forEach { toggle ->
                            toggle.isEnabled = !running && track !in usageLoading &&
                                (track in usageReady || track in usageRetry)
                        }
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
    private fun ReplyDrawerView.chooseTidy(track: LearningTrack, label: String, button: TextView) {
        val controller = tidyController(track) ?: run { toast("账号尚未确认，请重新打开面板"); return }
        controller.show(button, label)
    }
    private fun ReplyDrawerView.wipe(track: LearningTrack, label: String) {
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
    private fun ReplyDrawerView.bindThreshold(track: LearningTrack, button: TextView) {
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
    private fun ReplyDrawerView.bindUsage(track: LearningTrack, container: ViewGroup,
        toggles: Map<ReplyContextScope, ReplySwitch>) {
        val field = if (track == LearningTrack.STYLE) "style" else "profile"
        val default = if (track == LearningTrack.STYLE) ReplyContextSwitches.DEFAULT_STYLE
            else ReplyContextSwitches.DEFAULT_PROFILE
        val groups = listOf(container to toggles) + if (track == LearningTrack.STYLE)
            listOf(moreStyleUsage to moreStyleUsageSwitches) else listOf(moreProfileUsage to moreProfileUsageSwitches)
        val allToggles = groups.flatMap { it.second.entries }
        fun render(value: ReplyContextSwitches?, retry: Boolean = false) {
            allToggles.forEach { (scope, toggle) -> toggle.isChecked = value?.includes(scope) == true }
            groups.forEach { (group, _) ->
                group.contentDescription = when {
                    value != null -> "${if (track == LearningTrack.STYLE) "口吻" else "档案"}已开启：${value.label}"
                    retry -> "读取失败，点击任意开关重试"
                    else -> "正在读取${if (track == LearningTrack.STYLE) "口吻" else "档案"}用途"
                }
            }
        }
        fun setEnabled(enabled: Boolean) { allToggles.forEach { it.value.isEnabled = enabled } }
        fun request(picked: ReplyContextSwitches?) {
            usageLoading.add(track)
            setEnabled(false)
            val requestScope = if (picked == null) drawerScope else scope
            requestScope.launch {
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        val args = Bundle().apply {
                            putString("field", field)
                            picked?.let {
                                putString("value", it.wire)
                                ModulePrefs.analysisSettings()?.generation?.let { generation ->
                                    putString(dev.jev.wechatmood.core.SettingsProvider.KEY_GENERATION, generation)
                                }
                            }
                        }
                        val response = memoryCall(if (picked == null) "reply_context_usage_get" else "reply_context_usage_put", args)
                        if (picked != null && response?.getBoolean("saved") == true) {
                            runCatching { ModulePrefs.reload(force = true) }
                            MoodLog.i("REPLY_CONTEXT_USAGE_CHANGED track=${track.name} scopes=${picked.wire}")
                        }
                        response
                    }.getOrNull()
                }
                if (!ownsDrawer()) return@launch
                val raw = result?.getString(if (picked == null) field else "value")
                val accepted = result != null && (picked == null || result.getBoolean("saved")) && raw != null
                usageLoading.remove(track)
                if (!accepted) {
                    if (picked != null) toast("保存失败，请重试")
                    if (picked == null && usage[track] == null) usageRetry.add(track)
                    render(usage[track], retry = track in usageRetry)
                } else {
                    val next = ReplyContextSwitches.parse(raw, default)
                    usage[track] = next
                    usageReady.add(track)
                    usageRetry.remove(track)
                    render(next)
                }
                setEnabled(track !in learningBusy && (track in usageReady || track in usageRetry))
            }
        }
        allToggles.forEach { (scope, toggle) ->
            toggle.setOnClickListener {
                if (!ownsDrawer() || track in learningBusy || track in usageLoading) return@setOnClickListener
                val current = usage[track]
                if (current == null) {
                    toggle.isChecked = false
                    request(null)
                } else request(current.toggle(scope))
            }
        }
        request(null)
    }

    fun renderUsageSnapshot() = with(drawer) {
        listOf(
            LearningTrack.STYLE to ModulePrefs.styleUsage,
            LearningTrack.PROFILE to ModulePrefs.profileUsage,
        ).forEach { (track, value) ->
            if (track in usageLoading) return@forEach
            usage[track] = value
            usageReady.add(track)
            usageRetry.remove(track)
            val groups = if (track == LearningTrack.STYLE)
                listOf(styleUsageSwitches, moreStyleUsageSwitches) else listOf(profileUsageSwitches, moreProfileUsageSwitches)
            groups.forEach { toggles -> toggles.forEach { (scope, toggle) -> toggle.isChecked = value.includes(scope) } }
        }
    }
    private fun ReplyDrawerView.editContact(track: LearningTrack, title: String) {
        if (!ownsDrawer()) return
        if (owner.account.isNullOrBlank()) { toast("账号尚未确认，请重新打开面板"); return }
        val content = learningBodies.getValue(track)
        if (content.childCount == 0) content.addView(theme.label("正在读取…", 13f, theme.muted))
        val editor = contactEditors.getOrPut(track) {
            ContactEditorUi(activity, drawerScope, { visible() && ownsDrawer() && track !in learningBusy }, store = { method, args ->
                check(verifyAccount()) { "聊天账号已变化，请重新打开面板" }
                args.putAll(memoryArgs(track))
                withContext(Dispatchers.IO) { memoryCall(method, args) }
            }, readSources = { ids ->
                val account = owner.account
                if (account.isNullOrBlank() || ids.isEmpty()) emptyList() else withContext(Dispatchers.IO) {
                    val page = MessageSniffer.replyPage(requireBottom = false)
                    if (page.context.talker != owner.talker) emptyList()
                    else ReplyDatabaseHistory.loadForTidy(activity, page, account, LearningTrack.PROFILE,
                        ManualTidy.MAX_MESSAGES, emptySet(), Long.MAX_VALUE).rows.asSequence()
                        .map { it.sent }.filter { it.id in ids }.toList()
                }
            })
        }
        editor.show(track, title, embedded = content)
    }
    private fun ReplyDrawerView.refreshLearning(track: LearningTrack) {
        editContact(track, if (track == LearningTrack.STYLE) "我的口吻" else "用户档案")
    }
    fun isCapturing(track: LearningTrack) = captureEnabled[track] == true
    fun open(track: LearningTrack) = with(drawer) {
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
    private fun ReplyDrawerView.bindCapture(track: LearningTrack, label: String, button: TextView) {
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
    fun bind() = with(drawer) {
        styleTidy.setOnClickListener { chooseTidy(LearningTrack.STYLE, "口吻", styleTidy) }
        styleClear.setOnClickListener { wipe(LearningTrack.STYLE, "口吻") }
        profileTidy.setOnClickListener { chooseTidy(LearningTrack.PROFILE, "档案", profileTidy) }
        profileClear.setOnClickListener { wipe(LearningTrack.PROFILE, "档案") }

        bindThreshold(LearningTrack.STYLE, styleThreshold)
        bindThreshold(LearningTrack.PROFILE, profileThreshold)
        bindCapture(LearningTrack.STYLE, "口吻", styleCapture)
        bindCapture(LearningTrack.PROFILE, "档案", profileCapture)
        bindUsage(LearningTrack.STYLE, styleUsage, styleUsageSwitches)
        bindUsage(LearningTrack.PROFILE, profileUsage, profileUsageSwitches)
    }
    fun close() { tidyMenus.values.forEach { it.dismiss() }; contactEditors.values.forEach { it.dismiss() } }
    private fun toast(message: String) = Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
}
