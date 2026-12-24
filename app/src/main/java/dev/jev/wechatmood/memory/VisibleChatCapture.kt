package dev.jev.wechatmood.memory

import android.content.Context
import android.os.Bundle
import android.os.SystemClock
import dev.jev.wechatmood.core.ModulePrefs
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.core.SettingsTransport
import dev.jev.wechatmood.hook.MessageMetadata
import dev.jev.wechatmood.hook.ReplyDatabaseHistory
import dev.jev.wechatmood.reply.FilledReplyEvidence
import dev.jev.wechatmood.reply.ReplyContext
import dev.jev.wechatmood.reply.ReplyHistoryAnchor
import org.json.JSONArray
import java.util.concurrent.Executors

/**
 * 2.33 的 `hook.VisibleConversationLearning` 只搬「纯文本」这一条采集路径到本分支。
 *
 * 与原实现的对应关系：
 * - 保留：可见页快照 → `conversation_state` 取 since/from → `ConversationCapture.encode`
 *   → `conversation_collect` 分块提交 → 记下 acceptedIds 去重。
 * - 跳过（2.7.7 缺 API 或禁止改 hook 视觉）：截图压缩（`MediaImage.encodeVisible`）、
 *   原生语音转写窥视（`NativeVoiceBridge.peekTranscript`/`VoiceTurns`）。
 *   因此这里只上报 `type == 1` 的文字；图片、语音整条不进队列。
 *
 * 约束：
 * - 总开关 [ModulePrefs.conversationLearning] 关闭时，[observe] 只读一个已缓存的布尔值就返回，
 *   不读消息、不建线程任务、不注册任何监听。
 * - 采集本身只写本机：出口是 [SettingsTransport] 到本模块的 SettingsProvider；后续整理会调用当前回复模型。
 * - 可见气泡来自 `hook.MessageSniffer.scan`，候选回填来自回复抽屉。
 */
internal object VisibleChatCapture {
    data class Row(val position: Int, val message: MessageMetadata)

    /** 同一屏内容不变时最多 15 秒重试一次，避免每 700ms 的界面刷新都触发一次数据库核对。 */
    private const val MIN_INTERVAL_MS = 15_000L
    private const val MAX_KNOWN_TALKERS = 8
    private const val MAX_KNOWN_IDS = 4096

    private val worker = Executors.newSingleThreadExecutor { Thread(it, "yanwai-visible-capture") }

    // 只在宿主主线程（MessageSniffer.scan）读写。
    private var lastAttempt = 0L
    private var lastTalker = ""

    fun recordDraft(context: Context, account: String, talker: String, candidate: String, filledAt: Long, finalText: String?) {
        val app = context.applicationContext ?: return
        // Draft and capture events use the same FIFO worker. The editor never waits on preferences.
        worker.execute {
            if (!ModulePrefs.conversationLearning) return@execute
            runCatching {
                val state = SettingsTransport.call(app, "capture_get", account, Bundle().apply {
                    putString("talker", talker)
                    putString("track", LearningTrack.STYLE.name)
                })
                val since = state?.getLong("since") ?: 0
                if (since <= 0 || filledAt < since) return@execute
                FilledReplyEvidence.withAccount(app, account) {
                    if (finalText == null) filled(talker, candidate, filledAt) else edited(talker, candidate, filledAt, finalText)
                }
            }.onFailure { MoodLog.w("REPLY_FILL_EVIDENCE_FAILED " + it.javaClass.simpleName) }
        }
    }

    private data class Scope(val account: String, val talker: String, val track: LearningTrack, val since: Long)
    /** 每个账号、会话和轨道只记当前开启期间的回执。仅在 worker 线程读写。 */
    private val known = object : LinkedHashMap<Scope, MutableSet<Long>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Scope, MutableSet<Long>>?) =
            size > MAX_KNOWN_TALKERS * LearningTrack.entries.size
    }

    /**
     * [rows] 是惰性取值的：总开关关闭或节流命中时不会被调用，因此关闭状态下本函数没有额外分配。
     */
    fun observe(context: Context, talker: String, rows: () -> List<Row>) {
        if (!ModulePrefs.conversationLearning) return
        val now = SystemClock.elapsedRealtime()
        // 换聊天时不节流；同一聊天最多 15 秒一次。
        if (lastTalker == talker && lastAttempt != 0L && now - lastAttempt < MIN_INTERVAL_MS) return
        lastTalker = talker
        lastAttempt = now
        // A switch can change in the module app while the same bubbles remain on screen.
        val observedAt = System.currentTimeMillis()
        val visible = rows().filter { recordable(it.message, talker) }
        if (visible.isEmpty()) return
        val app = context.applicationContext ?: return
        worker.execute {
            runCatching { collect(app, talker, visible, observedAt) }
                .onFailure { MoodLog.w("VOICE_CAPTURE_FAILED " + it.javaClass.simpleName) }
        }
    }

    internal fun recordable(message: MessageMetadata, talker: String) =
        message.type == 1 && message.talker == talker && message.messageId > 0 && message.createdAt > 0 &&
            message.content.isNotBlank() &&
            (message.isSend == 0 || (message.isSend == 1 && message.serverId != 0L))

    /** 与 2.33 相同：用一条真实消息去核对账号，只有唯一命中才继续。 */
    private fun accountFor(talker: String, anchor: MessageMetadata): String? = runCatching {
        ReplyDatabaseHistory.replyAccount(ReplyContext(talker, emptyList(),
            historyAnchor = ReplyHistoryAnchor.from(anchor)))
    }.onFailure { MoodLog.w("VOICE_CAPTURE_ACCOUNT_FAILED " + it.javaClass.simpleName) }.getOrNull()

    private fun collect(ctx: Context, talker: String, visible: List<Row>, observedAt: Long) {
        if (!ModulePrefs.conversationLearning) return
        val anchor = visible.last().message
        val account = accountFor(talker, anchor) ?: return
        val name = ReplyDatabaseHistory.contactLabel(account, talker).orEmpty()
        val memberLabels = if (talker.endsWith("@chatroom")) ReplyDatabaseHistory.groupMemberLabels(account, talker,
            visible.mapNotNull { memberWxid(it.message.speaker()) }.toSet()) else emptyMap()
        val state = SettingsTransport.call(ctx, "conversation_state", account, Bundle().apply {
            putString("talker", talker)
            putString("name", name)
        }) ?: return
        for (track in LearningTrack.entries) {
            if (!ModulePrefs.conversationLearning) return
            val trackState = state.getBundle(track.name) ?: continue
            collectTrack(ctx, account, talker, name, track, trackState, visible, observedAt, memberLabels)
        }
    }

    private fun collectTrack(ctx: Context, account: String, talker: String, name: String, track: LearningTrack,
        state: Bundle, visible: List<Row>, observedAt: Long, memberLabels: Map<String, String>) {
        val since = state.getLong("since")
        val cursor = state.getLong("from")
        if (since <= 0 || observedAt < since || cursor < 0) return
        val scope = Scope(account, talker, track, since)
        val knownIds = known.getOrPut(scope) { linkedSetOf() }
        val candidates = visible.filter {
            it.message.messageId !in knownIds && (track == LearningTrack.PROFILE || it.message.isSend == 1)
        }
        if (candidates.isEmpty()) return
        val messages = candidates.map { it.message }
        val matches = runCatching {
            if (track == LearningTrack.STYLE) FilledReplyEvidence.withAccount(ctx, account) { match(talker, since, messages) }
            else FilledReplyEvidence.snapshot(ctx, account).match(talker, since, messages)
        }.onFailure { MoodLog.w("REPLY_SENT_EVIDENCE_FAILED " + it.javaClass.simpleName) }.getOrDefault(emptyMap())
        val encoded = encodeTrack(talker, name, track, candidates, since, observedAt, matches, memberLabels)
        for (chunk in ConversationCapture.chunks(encoded)) {
            if (!ModulePrefs.conversationLearning) return
            var until = cursor
            for (index in 0 until chunk.length()) until = maxOf(until, chunk.getJSONObject(index).getLong("id"))
            val result = SettingsTransport.call(ctx, "conversation_collect", account, Bundle().apply {
                putString("talker", talker)
                putString("name", name)
                putString("track", track.name)
                putLong("since", since)
                putLong("until", until)
                putString("rows", chunk.toString())
            }) ?: return
            if (!result.getBoolean("success") || result.getLong("since") != since) return
            knownIds.addAll(result.getLongArray("acceptedIds")?.toList().orEmpty())
            while (knownIds.size > MAX_KNOWN_IDS) knownIds.remove(knownIds.first())
        }
    }

    internal fun encodeTrack(talker: String, name: String, track: LearningTrack, candidates: List<Row>, since: Long,
        observedAt: Long, matches: Map<Long, FilledReplyEvidence.Match>, memberLabels: Map<String, String> = emptyMap()): JSONArray {
        val verbatim = matches.filterValues { it.candidateBeforeEdit == null }.keys
        // The cursor bounds the transfer. Only an acknowledgement can rule out a late lower ID.
        val fresh = if (track == LearningTrack.PROFILE) candidates else candidates.filterNot { it.message.messageId in verbatim }
        val authored = fresh.filter { it.message.isSend == 1 && it.message.messageId !in verbatim }
            .mapTo(mutableSetOf()) { it.message.messageId }
        return ConversationCapture.encode(talker, name,
            fresh.map { row -> ConversationCapture.Row(row.position, row.message,
                speakerLabel = memberLabels[memberWxid(row.message.speaker()).orEmpty()].orEmpty()) }, since, authored, observedAt,
            if (track == LearningTrack.STYLE) matches else emptyMap())
    }
}
