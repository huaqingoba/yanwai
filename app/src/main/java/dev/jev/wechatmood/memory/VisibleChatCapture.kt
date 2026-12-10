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
import org.json.JSONObject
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
 * - 只写本机：唯一出口是 [SettingsTransport] 到本模块的 SettingsProvider，没有任何网络调用。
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
    private var lastSignature = ""
    private var lastAttempt = 0L
    private var lastTalker = ""
    @Volatile private var retrySignature = ""

    // A copied reply may acquire its server ID without changing the visible text. Main thread only.
    private val awaitingSend = mutableMapOf<String, Long>()
    fun recordDraft(context: Context, account: String, talker: String, candidate: String, filledAt: Long, finalText: String?) {
        val app = context.applicationContext ?: return
        if (finalText == null) {
            val now = SystemClock.elapsedRealtime()
            awaitingSend.entries.removeAll { it.value < now }
            awaitingSend[talker] = now + FilledReplyEvidence.WINDOW_MS
        }
        // Draft and capture events use the same FIFO worker. The editor never waits on preferences.
        worker.execute {
            if (!ModulePrefs.conversationLearning) return@execute
            runCatching {
                FilledReplyEvidence.withAccount(app, account) {
                    if (finalText == null) filled(talker, candidate, filledAt) else edited(talker, candidate, filledAt, finalText)
                }
            }.onFailure { MoodLog.w("REPLY_FILL_EVIDENCE_FAILED " + it.javaClass.simpleName) }
        }
    }

    private data class Scope(val talker: String, val account: String? = null, val since: Long = 0)
    /** 已确认被接受的 id，按会话保留，避免同一屏反复提交。仅在 worker 线程读写。 */
    private val known = object : LinkedHashMap<Scope, MutableSet<Long>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Scope, MutableSet<Long>>?) =
            size > MAX_KNOWN_TALKERS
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
        val snapshot = rows()
        if (snapshot.none { recordable(it.message, talker) }) {
            lastSignature = ""
            lastAttempt = now
            return
        }
        val expectingReply = now <= (awaitingSend[talker] ?: -1L)
        val signature = buildString {
            append(talker).append('|')
            for (row in snapshot) {
                append(row.message.messageId).append(':').append(row.message.isSend).append(':')
                    .append(row.message.content.length)
                if (expectingReply && row.message.isSend == 1) append(':').append(row.message.serverId)
                append(',')
            }
        }
        if (signature == lastSignature && !(expectingReply && retrySignature == signature)) {
            lastAttempt = now
            return
        }
        lastSignature = signature
        lastAttempt = now
        val app = context.applicationContext ?: return
        val captured = snapshot.toList()
        worker.execute {
            val collected = runCatching { collect(app, talker, captured) }
                .onFailure { MoodLog.w("VOICE_CAPTURE_FAILED " + it.javaClass.simpleName) }.getOrDefault(false)
            if (expectingReply) retrySignature = if (collected) "" else signature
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

    private fun collect(ctx: Context, talker: String, rows: List<Row>): Boolean {
        val visible = rows.filter { recordable(it.message, talker) }
        if (visible.isEmpty()) return true
        val anchor = visible.last().message
        val account = accountFor(talker, anchor) ?: return false
        val name = ReplyDatabaseHistory.contactLabel(account, talker).orEmpty()
        val state = SettingsTransport.call(ctx, "conversation_state", account, Bundle().apply {
            putString("talker", talker)
            putString("name", name)
        }) ?: return false
        val since = state.getLong("since")
        // since <= 0：总开关关闭，或这个聊天还没有单独开启积累。
        if (since <= 0) return true
        val cursor = state.getLong("from")
        if (cursor < 0) return false
        val observedAt = System.currentTimeMillis()
        if (observedAt < since) return false
        val matches = runCatching {
            FilledReplyEvidence.withAccount(ctx, account) { match(talker, since, visible.map { it.message }) }
        }.onFailure { MoodLog.w("REPLY_SENT_EVIDENCE_FAILED " + it.javaClass.simpleName) }.getOrDefault(emptyMap())
        // Preserve the original talker-only deduplication when no candidate is involved.
        // A confirmed match belongs to the verified account and the current consent epoch.
        val scope = if (matches.isEmpty()) Scope(talker) else Scope(talker, account, since)
        val knownIds = known.getOrPut(scope) { linkedSetOf() }
        val fresh = visible.filter { it.message.messageId !in knownIds && (it.message.messageId > cursor || it.message.messageId in matches) }
        if (fresh.isEmpty()) return true
        val authored = fresh.filter { it.message.isSend == 1 }.mapTo(mutableSetOf()) { it.message.messageId }
        val encoded = ConversationCapture.encode(talker, name,
            fresh.map { ConversationCapture.Row(it.position, it.message) }, since, authored, observedAt, matches)
        val payload = mutableListOf<JSONObject>()
        for (index in 0 until encoded.length()) {
            val row = encoded.getJSONObject(index)
            if (row.getLong("id") !in knownIds) payload += row
        }
        if (payload.isEmpty()) return true
        for (chunk in ConversationCapture.chunks(JSONArray(payload))) {
            var until = cursor
            for (index in 0 until chunk.length()) until = maxOf(until, chunk.getJSONObject(index).getLong("id"))
            val result = SettingsTransport.call(ctx, "conversation_collect", account, Bundle().apply {
                putString("talker", talker)
                putString("name", name)
                putLong("since", since)
                putLong("from", cursor)
                putLong("until", until)
                putString("rows", chunk.toString())
            }) ?: return false
            if (!result.getBoolean("success") || result.getLong("since") != since) return false
            knownIds.addAll(result.getLongArray("acceptedIds")?.toList().orEmpty())
            while (knownIds.size > MAX_KNOWN_IDS) knownIds.remove(knownIds.first())
        }
        return matches.keys.all { it in knownIds }
    }
}
