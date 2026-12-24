package dev.jev.wechatmood.memory

import dev.jev.wechatmood.hook.MessageMetadata
import dev.jev.wechatmood.reply.FilledReplyEvidence
import org.json.JSONArray
import org.json.JSONObject

/**
 * 2.33 把可见会话的采集与编码都放在 `hook/VisibleConversationLearning` 里：`observe` / `collect`
 * 属于宿主 UI 线程逻辑（本分支禁止改动 hook/，且依赖 2.33 独有的截图、原生语音窥视与
 * `MyVoiceBridge`），所以不移植；这里只把其中**纯函数**的编码契约搬过来——
 * 它决定了 `ContactSample.read` 能接受什么形状的行，是记忆子系统的输入边界。
 *
 * 与原实现的区别仅在命名空间：`Row` 不再嵌套在 hook 对象里。
 */
internal object ConversationCapture {
    data class Row(val position: Int?, val message: MessageMetadata, val image: String? = null,
        val speakerLabel: String = "", val voiceText: String? = null)

    private fun recordable(message: MessageMetadata, talker: String) =
        message.talker == talker && message.type in setOf(1, 3, 34) && message.messageId > 0 && message.createdAt > 0 &&
            (message.type != 1 || text(message).isNotBlank()) &&
            (message.type != 34 || message.voiceSource() != null) &&
            (message.isSend == 0 || (message.isSend == 1 && message.serverId != 0L))

    private fun text(message: MessageMetadata): String =
        if (message.isSend == 0 && message.talker.endsWith("@chatroom") &&
            message.speaker() != "对方（群成员未知）") message.content.substringAfter(":\n") else message.content

    internal fun encode(talker: String, name: String, rows: List<Row>, since: Long, authored: Set<Long>,
        observedAt: Long = System.currentTimeMillis(), filled: Map<Long, FilledReplyEvidence.Match> = emptyMap(),
        textLimit: Int = 2000): JSONArray {
        if (since <= 0 || observedAt < since) return JSONArray()
        val eligible = rows.filter { row ->
            recordable(row.message, talker) && when (row.message.type) {
                1 -> true
                3 -> validImage(row.image)
                34 -> !row.voiceText.isNullOrBlank()
                else -> false
            }
        }.distinctBy { it.message.messageId }.sortedBy { it.position }
        val positions = eligible.associate { it.position to it.message }
        return JSONArray(eligible.map { row ->
            val m = row.message
            val isImage = m.type == 3
            val isVoice = m.type == 34
            val body = when {
                isImage -> "[图片]"
                isVoice -> row.voiceText!!.trim()
                else -> text(m)
            }
            val kind = when {
                isImage -> "image"
                isVoice -> "voice"
                else -> "text"
            }
            val speaker = when {
                m.isSend == 1 -> "我"
                !talker.endsWith("@chatroom") -> "对方"
                // field_content contains the sender username. A remark is display metadata only.
                else -> GROUP_MEMBER_PREFIX + (m.speaker().takeUnless { it == "对方（群成员未知）" } ?: "未知")
            }
            val previous = row.position?.let { positions[it - 1] }?.takeIf { it.messageId < m.messageId && it.createdAt <= m.createdAt }
            val ownText = m.type == 1 && m.isSend == 1 && m.messageId in authored
            val match = filled[m.messageId]
            JSONObject().put("talker", talker).put("name", name.take(64)).put("id", m.messageId)
                .put("time", m.createdAt).put("observedAt", observedAt).put("speaker", speaker)
                .put("text", body.take(textLimit)).put("complete", body.length <= textLimit)
                .put("previousId", previous?.messageId ?: 0).put("kind", kind)
                .put("authored", ownText && (match == null || match.candidateBeforeEdit != null))
                .apply {
                    if (memberWxid(speaker) != null && row.speakerLabel.isNotBlank())
                        put("memberName", row.speakerLabel.trim().take(64))
                    if (isImage) put("image", row.image)
                    if (ownText && body.length <= 2000) match?.candidateBeforeEdit?.let { put("candidateBeforeEdit", it) }
                }
        })
    }

    private fun validImage(image: String?): Boolean = image != null && image.length <= 200_000 &&
        image.matches(Regex("data:image/jpeg;base64,[A-Za-z0-9+/]+={0,2}"))

    /** Binder carries UTF-16 strings: keep well below its shared transaction limit. */
    internal fun chunks(data: JSONArray): List<JSONArray> {
        val result = mutableListOf<JSONArray>()
        var chunk = JSONArray()
        var chars = 2
        for (index in 0 until data.length()) {
            val row = data.getJSONObject(index)
            val size = row.toString().length
            if (size + 2 > 250_000) continue
            if (chunk.length() > 0 && (chars + size + 1 > 250_000 || chunk.length() >= 100)) {
                result += chunk
                chunk = JSONArray()
                chars = 2
            }
            if (chunk.length() > 0) chars++
            chunk.put(row)
            chars += size
        }
        if (chunk.length() > 0) result += chunk
        return result
    }
}
