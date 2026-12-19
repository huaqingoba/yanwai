package dev.jev.wechatmood.hook

import dev.jev.wechatmood.voice.VoiceState

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.widget.*
import dev.jev.wechatmood.core.ModulePrefs
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.core.ReplyContextScope
import dev.jev.wechatmood.memory.HostVoiceStyle
import dev.jev.wechatmood.core.ReplyIdentityBridge
import dev.jev.wechatmood.core.ReplyLimitBridge
import dev.jev.wechatmood.reply.*
import kotlinx.coroutines.*

/** Native widgets only: module resource IDs are not valid inside the host's resource table. */
class ReplyHostUi(private val activity: Activity, createAnalysisControl: () -> View) {
    init {
        ModulePrefs.bindAccounts(ReplyDrawerAccountBridge)
        ModulePrefs.bindAnalysisRefresh { MessageSniffer.refresh() }
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val plusEntry = ReplyPlusRow(activity, createAnalysisControl) { open() }
    private var openingJob: Job? = null
    private var ownerEpoch: String? = null
    private var talker: String? = null
    private var drawer: ReplyDrawerController? = null
    private var removeDraftWatcher: (() -> Unit)? = null
    val hasExternalReply get() = drawer?.let { it.isShowing && it.externalContext } == true

    fun update(currentTalker: String?) {
        val mounted = drawer
        if (mounted?.isShowing == true && !mounted.savingRole && mounted.rolesRevision != ModulePrefs.analysisSettings()?.rolesRevision) hide()
        if (talker != currentTalker || ownerEpoch?.let { it != ReplyDatabaseHistory.pendingAccountScope() } == true) {
            hide(); talker = currentTalker
        }
        if (currentTalker == null) return
        plusEntry.update(footer())
        drawer?.takeIf { it.isShowing }?.let {
            if (!ModulePrefs.canGenerateReply && it.generating) it.invalidate()
            it.updateNotice()
        }
    }
    private fun footer(): View? = views(activity.window.decorView).singleOrNull {
        it.javaClass.name == "com.tencent.mm.pluginsdk.ui.chat.ChatFooter" && it.isShown
    }
    private fun editor(): EditText? = footer()?.let { root ->
        views(root).filterIsInstance<EditText>().filter { it.isShown && it.isEnabled }.singleOrNull()
    }

    fun open(focusMessageId: Long? = null, captureImage: (suspend () -> ReplyImage)? = null,
        focusAnchor: ReplyHistoryAnchor? = null): Boolean {
        val selectedTalker = talker ?: return false
        if (MessageSniffer.currentReplyTalker() != selectedTalker) return false
        if (drawer?.isShowing == true || openingJob?.isActive == true) return true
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
                val live = page.copy(targetImage = image, focusAnchor = focusAnchor)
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
                val preferredFocusRange = if (focusMessageId == null) ReplyFocusRange.DEFAULT
                    else runCatching { ReplyLimitBridge.loadFocusRange(activity, account) }
                        .getOrDefault(ReplyFocusRange.DEFAULT)
                ensureActive()
                if (generation != ModulePrefs.analysisSettings()?.generation || rolesRevision != ModulePrefs.analysisSettings()?.rolesRevision) return@launch
                if (!owner.isCurrent(ReplyDatabaseHistory.pendingAccountScope(), MessageSniffer.currentReplyTalker())) return@launch
                val latestPage = MessageSniffer.replyContext(requireBottom = false)
                val latestAccount = withContext(Dispatchers.IO) { ReplyDatabaseHistory.replyAccount(latestPage) }
                if (generation != ModulePrefs.analysisSettings()?.generation || rolesRevision != ModulePrefs.analysisSettings()?.rolesRevision ||
                    !owner.isCurrent(ReplyDatabaseHistory.pendingAccountScope(), MessageSniffer.currentReplyTalker()) ||
                    !owner.acceptsAccount(latestAccount)) return@launch
                // All reads finish before the editor is created, so a late load cannot erase typed text.
                // The pre-focus call shape was openResolved(focusMessageId, live, owner, identity, preferredLimit, background).
                openResolved(focusMessageId, live, owner, identity, preferredLimit, preferredFocusRange, background)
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

    /** Open the same generator with one frozen Moments post and no chat-history lookup. */
    fun openMoments(live: ReplyContext, identity: ReplyIdentitySetting, preferredLimit: Int): Boolean {
        if (drawer?.isShowing == true || openingJob?.isActive == true) return true
        if (live.messages.isEmpty() || !ReplyHistoryLimit.valid(preferredLimit)) return false
        val epoch = ReplyDatabaseHistory.pendingAccountScope()
        ownerEpoch = epoch
        openingJob = scope.launch {
            try {
                if (!ModulePrefs.bridgeAvailable) withContext(Dispatchers.IO) { ModulePrefs.reload(force = true) }
                ensureActive()
                val generation = ModulePrefs.analysisSettings()?.generation
                check(generation != null) { "设置尚未连接" }
                val account = withContext(Dispatchers.IO) { ReplyDatabaseHistory.latestKnownAccount() }
                val owner = ReplyIdentityOwner(epoch, account, live.talker)
                val boundIdentity = if (owner.key != null) ReplyIdentityBridge.load(activity, owner.key!!) else identity
                val background = if (owner.key != null) ReplyIdentityBridge.loadBackground(activity, owner.key!!) else live.background
                val styleUsage = ModulePrefs.styleUsage
                val profileUsage = ModulePrefs.profileUsage
                val hasVoiceStyle = styleUsage.includes(ReplyContextScope.MOMENTS_REPLY) && owner.key != null && runCatching {
                    withContext(Dispatchers.IO) {
                        HostVoiceStyle.read(activity, account, owner.talker).ifBlank { HostVoiceStyle.readGeneral(activity) }.isNotBlank()
                    }
                }.getOrDefault(false)
                MoodLog.i("MOMENTS_REPLY_CONTEXT snsId=${live.momentsSnsId.orEmpty()} author=${live.talker} talker=${owner.talker} " +
                    "profileScopes=${profileUsage.wire} styleScopes=${styleUsage.wire} " +
                    "hasIdentityBackground=${owner.key != null && (boundIdentity.relationship != ReplyRelationship.UNSPECIFIED || background.text.isNotBlank())} " +
                    "hasVoiceStyle=$hasVoiceStyle")
                openResolved(null, live.copy(background = background, momentsMode = true), owner, boundIdentity,
                    preferredLimit, ReplyFocusRange.DEFAULT, background, externalContext = true, momentsOnly = true)
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                MoodLog.e("MOMENTS_REPLY_OPEN_FAILED", error)
                toast(error.message ?: "朋友圈回复面板暂不可用")
            }
        }
        return true
    }

    private fun openResolved(focusMessageId: Long?, live: ReplyContext, owner: ReplyIdentityOwner,
        identity: ReplyIdentitySetting, preferredLimit: Int, preferredFocusRange: ReplyFocusRange,
        contactBackground: ContactBackground,
        externalContext: Boolean = false, momentsOnly: Boolean = false): Boolean {
        val next = ReplyDrawerController(activity, scope, live, owner, identity, preferredLimit, contactBackground,
            focusMessageId, preferredFocusRange, externalContext, momentsOnly, { drawer }, ::editor, ::openSettings, ::configure, ::showEvidence,
            { reportScope, owns, visible, navigate -> ReplyDrawerReportNavigation(activity, owner, reportScope, owns, visible, navigate) },
            ::clearDraftWatcher, { removeDraftWatcher = it }, ::hide) { closed -> if (drawer === closed) drawer = null }
        drawer = next
        return next.open().also { if (!next.isShowing) next.dismiss() }
    }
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
        val source = if (context.source == ReplyContextSource.LOCAL_HISTORY) {
            val focus = context.focusWindow
            if (focus == null) "本机聊天历史 · 选择最近 ${context.requestedMessages} 条，实际 ${context.messages.size} 条文字或语音"
            else "本机聊天历史 · 选中消息前 ${focus.beforeCount} 条、后 ${focus.afterCount} 条，实际 ${context.messages.size} 条文字或语音"
        }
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
        drawer?.dismiss()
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
