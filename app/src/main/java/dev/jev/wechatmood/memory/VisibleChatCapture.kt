package dev.jev.wechatmood.memory

import android.content.Context
import android.os.Bundle
import android.os.SystemClock
import dev.jev.wechatmood.core.ModulePrefs
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.core.SettingsTransport
import dev.jev.wechatmood.hook.MessageMetadata
import dev.jev.wechatmood.hook.ReplyDatabaseHistory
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
 *   原生语音转写窥视（`NativeVoiceBridge.peekTranscript`/`VoiceTurns`）、
 *   本人气泡/AI 候选标记（`MyVoiceBridge.markFilled` + `ReplyMessage.ownPlainText`）。
 *   因此这里只上报 `type == 1` 的文字；图片、语音整条不进队列。
 *
 * 约束：
 * - 总开关 [ModulePrefs.conversationLearning] 关闭时，[observe] 只读一个已缓存的布尔值就返回，
 *   不读消息、不建线程任务、不注册任何监听。
 * - 只写本机：唯一出口是 [SettingsTransport] 到本模块的 SettingsProvider，没有任何网络调用。
 * - 调用点只有 `hook.MessageSniffer.scan` 的一处；采集失败只记日志，绝不改变分析/卡片行为。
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

    /** 已确认被接受的 id，按会话保留，避免同一屏反复提交。仅在 worker 线程读写。 */
    private val known = object : LinkedHashMap<String, MutableSet<Long>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, MutableSet<Long>>?) =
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
        val signature = buildString {
            append(talker).append('|')
            for (row in snapshot) {
                append(row.message.messageId).append(':').append(row.message.isSend).append(':')
                    .append(row.message.content.length).append(',')
            }
        }
        if (signature == lastSignature) {
            lastAttempt = now
            return
        }
        lastSignature = signature
        lastAttempt = now
        val app = context.applicationContext ?: return
        val captured = snapshot.toList()
        worker.execute {
            runCatching { collect(app, talker, captured) }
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

    private fun collect(ctx: Context, talker: String, rows: List<Row>) {
        val visible = rows.filter { recordable(it.message, talker) }
        if (visible.isEmpty()) return
        val anchor = visible.last().message
        val account = accountFor(talker, anchor) ?: return
        val name = ReplyDatabaseHistory.contactLabel(account, talker).orEmpty()
        val state = SettingsTransport.call(ctx, "conversation_state", account, Bundle().apply {
            putString("talker", talker)
            putString("name", name)
        }) ?: return
        val since = state.getLong("since")
        // since <= 0：总开关关闭，或这个聊天还没有单独开启积累。
        if (since <= 0) return
        val cursor = state.getLong("from")
        if (cursor < 0) return
        val observedAt = System.currentTimeMillis()
        if (observedAt < since) return
        val knownIds = synchronized(known) { known.getOrPut(talker) { linkedSetOf() } }
        val fresh = visible.filter { it.message.messageId > cursor && it.message.messageId !in knownIds }
        if (fresh.isEmpty()) return
        // 2.7.7 没有 MyVoiceBridge 的「已填气泡」标记，本人文字一律按 authored 上报，
        // 由 ContactLearning.styleOnlyRows 决定哪些能进入口吻学习。
        val authored = fresh.filter { it.message.isSend == 1 }.mapTo(mutableSetOf()) { it.message.messageId }
        val encoded = ConversationCapture.encode(talker, name,
            fresh.map { ConversationCapture.Row(it.position, it.message) }, since, authored, observedAt)
        val payload = mutableListOf<JSONObject>()
        for (index in 0 until encoded.length()) {
            val row = encoded.getJSONObject(index)
            if (row.getLong("id") !in knownIds) payload += row
        }
        if (payload.isEmpty()) return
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
            }) ?: return
            if (!result.getBoolean("success") || result.getLong("since") != since) return
            knownIds.addAll(result.getLongArray("acceptedIds")?.toList().orEmpty())
            while (knownIds.size > MAX_KNOWN_IDS) knownIds.remove(knownIds.first())
        }
    }
}
