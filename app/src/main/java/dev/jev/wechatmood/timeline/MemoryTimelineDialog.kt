package dev.jev.wechatmood.timeline

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import dev.jev.wechatmood.core.ModulePrefs
import dev.jev.wechatmood.core.SettingsTransport
import dev.jev.wechatmood.hook.AppDialog
import dev.jev.wechatmood.hook.MessageSniffer
import dev.jev.wechatmood.hook.ReplyDatabaseHistory
import dev.jev.wechatmood.reply.ChatHistoryUnavailable
import dev.jev.wechatmood.reply.ReplyHttpClient
import dev.jev.wechatmood.reply.ReplyProtocol
import dev.jev.wechatmood.reply.ReplyIdentityOwner
import dev.jev.wechatmood.usage.UsageScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** A conversation-scoped, read-only scan with explicit model disclosure and per-card privacy controls. */
internal class MemoryTimelineDialog(private val activity: Activity, private val owner: ReplyIdentityOwner,
    parent: CoroutineScope, private val ownsDrawer: () -> Boolean) {
    private val scope = CoroutineScope(parent.coroutineContext + Job(parent.coroutineContext[Job]))
    private val style = AppDialog(activity)
    private val status = TextView(activity).also { style.bodyText(it) }
    private val cards = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; style.spaceItems(this) }
    private val content = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        addView(status, LinearLayout.LayoutParams(-1, -2))
        addView(cards, LinearLayout.LayoutParams(-1, -2))
    }
    private lateinit var dialog: AlertDialog
    private var snapshot: TimelineSnapshot? = null
    private var choices: Map<String, String>? = null
    private var names: Map<String, String> = emptyMap()
    private var factsNotice = ""
    private var showHidden = false
    private var busy = false
    private var showHiddenButton: TextView? = null
    private var nameButton: TextView? = null

    fun show(): AlertDialog {
        val scroll = ScrollView(activity).apply { isFillViewport = false; addView(content) }
        dialog = style.builder().setTitle("共同回忆时间线")
            .setView(scroll).setNegativeButton("关闭", null).create()
        dialog.setOnDismissListener { scope.cancel() }
        dialog.show()
        status.text = "正在核对当前聊天的可读历史…"
        status.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        scope.launch { load() }
        return dialog
    }

    private fun current(): Boolean = dialog.isShowing && !activity.isFinishing && !activity.isDestroyed &&
        ownsDrawer() && owner.epoch == ReplyDatabaseHistory.pendingAccountScope() &&
        MessageSniffer.currentReplyTalker() == owner.talker

    private suspend fun verifyAccount(): Boolean {
        if (!current()) return false
        val anchor = MessageSniffer.reportAnchor(owner.talker)
        val account = withContext(Dispatchers.IO) { ReplyDatabaseHistory.replyAccount(anchor) }
        return current() && account == owner.account && account != null
    }

    private suspend fun load() {
        try {
            busy = true
            render()
            val account = requireNotNull(owner.account) { "当前聊天尚未核对微信账号，请稍后重试。" }
            val anchor = MessageSniffer.reportAnchor(owner.talker)
            val history = withContext(Dispatchers.IO) { ReplyDatabaseHistory.reportHistory(anchor) }
            check(history.account == account && current()) { "当前账号或聊天已变化，请重新打开时间线。" }
            val data = withContext(Dispatchers.IO) {
                var factsUnavailable = false
                val loadedFacts = try {
                    val reply = SettingsTransport.call(activity, TimelineStore.FACTS, account,
                        Bundle().apply { putString("talker", owner.talker) })
                    if (reply?.getBoolean("enabled") == true)
                        reply.getString("facts")?.let(::JSONArray)?.let(::facts).orEmpty() else emptyList()
                } catch (error: CancellationException) { throw error }
                catch (_: Exception) { factsUnavailable = true; emptyList() }
                val choiceReply = requireNotNull(SettingsTransport.call(activity, TimelineStore.CHOICES_GET, account,
                    Bundle().apply { putString("talker", owner.talker) })) { "无法读取回忆卡片的隐藏与删除设置，请重试。" }
                val saved = requireNotNull(choiceReply.getString("choices")) { "回忆显示设置为空，请重试。" }
                    .let(::JSONObject).let(::choices)
                Triple(loadedFacts, saved, factsUnavailable)
            }
            val active = currentCoroutineContext()
            val timeline = withContext(Dispatchers.IO) {
                MemoryTimeline.read(history, data.first) { active.ensureActive() }
            }
            check(current() && history.account == owner.account) { "当前账号或聊天已变化，请重新打开时间线。" }
            snapshot = timeline
            choices = data.second
            factsNotice = when {
                data.third -> "联系人档案线索当前不可读；卡片只按聊天原文整理。"
                data.first.isEmpty() -> ""
                else -> "读取联系人档案 ${data.first.size} 条，只有来源消息核对一致的线索才会入卡。"
            }
            status.text = "${timeline.total} 条数据库消息 · ${timeline.readable} 条可读文本或媒体 · " +
                (timeline.firstAt?.let { "${ReplyProtocol.formatTime(it)} 至 ${ReplyProtocol.formatTime(requireNotNull(timeline.lastAt))}" }
                    ?: "没有可读消息") + "。\n" + MemoryTimeline.SCOPE_NOTICE + "：本范围依最早消息日期、重复主题与媒体类型整理；不代表绝对第一次。\n" + factsNotice
            busy = false
            render()
        } catch (error: CancellationException) { throw error }
        catch (error: ChatHistoryUnavailable) { fail(error.message ?: "当前历史无法读取") }
        catch (error: Exception) { fail(error.message ?: "无法读取当前聊天的时间线，请稍后重试。") }
    }

    private fun facts(raw: JSONArray): List<dev.jev.wechatmood.memory.MemoryFact> = buildList {
        repeat(raw.length()) { index -> runCatching {
            dev.jev.wechatmood.memory.MemoryFact.read(raw.getJSONObject(index))
        }.getOrNull()?.let(::add) }
    }

    private fun choices(raw: JSONObject): Map<String, String> = buildMap {
        raw.keys().forEach { key ->
            val value = raw.optString(key)
            if (key.matches(Regex("[0-9a-f]{64}"))) put(key, value)
        }
    }

    private fun fail(message: String) {
        busy = false
        snapshot = null
        choices = null
        status.text = message
        render()
    }

    private fun render() {
        cards.removeAllViews()
        val timeline = snapshot
        val stored = choices
        if (timeline == null || stored == null) {
            showHiddenButton?.visibility = View.GONE
            nameButton?.visibility = View.GONE
            return
        }
        val visible = timeline.events.filter {
            TimelineChoices.visibility(timeline.scope, it, stored) == TimelineVisibility.VISIBLE
        }
        val hidden = timeline.events.filter {
            TimelineChoices.visibility(timeline.scope, it, stored) == TimelineVisibility.HIDDEN
        }
        val deleted = timeline.events.count {
            TimelineChoices.visibility(timeline.scope, it, stored) == TimelineVisibility.DELETED
        }
        val controls = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        nameButton = style.theme.action("用模型润色事件名称", quiet = true) { confirmNaming(visible) }.apply {
            isEnabled = !busy && visible.isNotEmpty() && ModulePrefs.replySettings().isConfigured
            contentDescription = "将可见事件名称和证据摘录发送给已配置的模型润色"
        }.also { controls.addView(it, LinearLayout.LayoutParams(-1, -2)) }
        showHiddenButton = style.theme.action(if (showHidden) "收起已隐藏卡片（${hidden.size}）" else "显示已隐藏卡片（${hidden.size}）",
            quiet = true) { showHidden = !showHidden; render() }.apply {
            isEnabled = !busy && hidden.isNotEmpty()
        }.also { controls.addView(it, LinearLayout.LayoutParams(-1, -2)) }
        if (deleted > 0) controls.addView(style.theme.label("已删除 $deleted 张卡片（重新整理后仍会隐藏）", 12f, style.theme.muted))
        cards.addView(controls)
        if (showHidden) hidden.forEach { cards.addView(card(it, TimelineVisibility.HIDDEN)) }
        visible.forEach { cards.addView(card(it, TimelineVisibility.VISIBLE)) }
        if (visible.isEmpty() && (!showHidden || hidden.isEmpty())) {
            cards.addView(style.theme.label(if (timeline.events.isEmpty()) "当前可读历史里暂未发现可整理的回忆节点。" else
                "所有敏感或隐藏卡片均已收起。", 13f, style.theme.muted))
        }
    }

    private fun card(event: TimelineEvent, visibility: TimelineVisibility): View = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(style.theme.dp(12), style.theme.dp(10), style.theme.dp(12), style.theme.dp(10))
        background = style.theme.shape(style.theme.card, 12, style.theme.border)
        val title = names[event.id] ?: event.title
        addView(style.theme.label(title, 15f, bold = true).apply { isAccessibilityHeading = true })
        addView(style.theme.label("匹配到 ${event.count} 条消息，展示 ${event.evidence.size} 条证据 · 当前可读历史中最早发现于 ${ReplyProtocol.formatTime(event.at)}",
            12f, style.theme.muted))
        event.evidence.forEach { evidence ->
            val body = "#${evidence.id} · ${ReplyProtocol.formatTime(evidence.time)} · ${evidence.speaker}\n${evidence.excerpt}"
            addView(style.theme.label(body, 13f).apply { setTextIsSelectable(true); setPadding(0, style.theme.dp(6), 0, 0) })
        }
        addView(style.theme.label(event.note, 12f, style.theme.muted).apply { setPadding(0, style.theme.dp(4), 0, 0) })
        val actions = LinearLayout(activity)
        if (visibility == TimelineVisibility.VISIBLE) actions.addView(style.theme.action("隐藏") {
            setChoice(event, TimelineVisibility.HIDDEN)
        }, LinearLayout.LayoutParams(0, -2, 1f)) else actions.addView(style.theme.action("显示") {
            setChoice(event, TimelineVisibility.VISIBLE)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        actions.addView(style.theme.action("删除", quiet = true) { confirmDelete(event) },
            LinearLayout.LayoutParams(0, -2, 1f))
        addView(actions)
    }

    private fun setChoice(event: TimelineEvent, value: TimelineVisibility) {
        if (busy || !current()) return
        scope.launch {
            try {
                busy = true; render()
                check(verifyAccount()) { "当前账号或聊天已变化，请重新打开时间线。" }
                val result = withContext(Dispatchers.IO) {
                    SettingsTransport.call(activity, TimelineStore.CHOICE_SET, requireNotNull(owner.account),
                        Bundle().apply {
                            putString("talker", owner.talker); putString("eventId", event.id)
                            putString("kind", event.kind); putString("visibility", value.name)
                        })
                }
                check(result?.getBoolean("saved") == true) { "回忆显示设置没有保存" }
                val updated = choices.orEmpty().toMutableMap().apply { put(event.id, value.name) }
                choices = updated
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) { status.text = error.message ?: "回忆显示设置保存失败。" }
            finally { busy = false; render() }
        }
    }

    private fun confirmDelete(event: TimelineEvent) {
        AppDialog.builder(activity, destructive = true).setTitle("删除这张回忆卡片？")
            .setMessage("删除选择会保留在本地，之后重新整理时也不会再次显示。原聊天记录不会改动。\n\n${event.title}\n消息：" +
                event.evidence.joinToString("、") { "#${it.id}" })
            .setNegativeButton("取消", null)
            .setPositiveButton("删除卡片") { _, _ -> setChoice(event, TimelineVisibility.DELETED) }
            .show()
    }

    private fun confirmNaming(events: List<TimelineEvent>) {
        if (busy || !current() || events.isEmpty()) return
        val settings = ModulePrefs.replySettings()
        if (!settings.isConfigured) { status.text = "请先配置回复模型，再使用事件命名。"; return }
        val payload = runCatching { TimelineNaming.payload(settings, events) }.getOrElse {
            status.text = it.message ?: "无法准备事件名称请求"; return
        }
        val preview = payload.getJSONArray("messages").getJSONObject(1).getString("content")
        AppDialog.builder(activity).setTitle("确认发送事件证据")
            .setMessage("只发送当前显示的事件名称候选、消息编号、时间、发言人及摘录给模型；模型只能返回名称，不会新增卡片。请核对：\n\n$preview")
            .setNegativeButton("取消", null)
            .setPositiveButton("发送并润色名称") { _, _ -> nameEvents(settings, events, payload) }
            .show()
    }

    private fun nameEvents(settings: dev.jev.wechatmood.reply.ReplySettings, events: List<TimelineEvent>, payload: JSONObject) {
        if (busy || !current()) return
        busy = true
        render()
        scope.launch {
            try {
                check(verifyAccount()) { "当前账号或聊天已变化，请重新核对事件后再发送。" }
                val latest = ModulePrefs.replySettings()
                check(latest.endpoint == settings.endpoint && latest.apiKey == settings.apiKey && latest.model == settings.model) {
                    "模型配置已改变，请重新核对后发送"
                }
                val usage = UsageScope.host(owner.account, owner.talker, "共同回忆时间线事件命名").recorder()
                val result = ReplyHttpClient(recordUsage = usage).request(settings, payload, singleAttempt = true) {
                    TimelineNaming.parse(it, events)
                }
                check(verifyAccount()) { "账号或聊天已变化，已丢弃模型返回名称。" }
                names = result
                status.text = "事件名称已润色；事件和证据仍由本地记录决定。\n" + status.text
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) { status.text = error.message ?: "事件命名失败，请稍后重试。" }
            finally { busy = false; render() }
        }
    }
}
