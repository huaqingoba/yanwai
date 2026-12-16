package dev.jev.wechatmood.hook

import dev.jev.wechatmood.core.AnalysisCacheKey
import dev.jev.wechatmood.core.AnalysisInput
import dev.jev.wechatmood.core.ContextCoverage
import dev.jev.wechatmood.reply.ReplyContext
import dev.jev.wechatmood.reply.ReplyContextSource
import dev.jev.wechatmood.reply.ReplyImage
import dev.jev.wechatmood.reply.ReplyMessage

private const val MAX_MOMENTS_EVIDENCE_CODEPOINTS = 1000

internal enum class MomentsAction { ANALYZE, REPLY, PARAMETERS, CLOSE }

internal data class MomentsActionOption(val action: MomentsAction, val label: String)

internal val MOMENTS_ACTION_OPTIONS = listOf(
    MomentsActionOption(MomentsAction.ANALYZE, "分析意图"),
    MomentsActionOption(MomentsAction.REPLY, "帮我回"),
    MomentsActionOption(MomentsAction.PARAMETERS, "参数设置"),
    MomentsActionOption(MomentsAction.CLOSE, "关闭卡片"),
)

/** Content captured from one visible WeChat Moments item; it never consults or writes chat history. */
internal data class MomentsContext(
    val snsId: String,
    val author: String,
    val text: String,
    val comments: List<String>,
    val createdAt: Long,
    val hasPhoto: Boolean,
) {
    val talker: String = "moments:${AnalysisCacheKey.digest(snsId).take(32)}"
    val messageId: Long = AnalysisCacheKey.digest("moments-id", snsId).take(15).toLong(16).coerceAtLeast(1)
    val imageKey: String? = if (hasPhoto) "moments:${AnalysisCacheKey.digest("moments-image", snsId)}" else null

    private fun evidenceText(): String = buildString {
        append("朋友圈 · 作者：").append(author.ifBlank { "未知" })
        if (text.isNotBlank()) append("\n正文：").append(text.trim())
        if (comments.isNotEmpty()) append("\n可见评论：").append(comments.joinToString("；"))
    }.codePoints().limit(MAX_MOMENTS_EVIDENCE_CODEPOINTS.toLong()).toArray().let { String(it, 0, it.size) }

    fun analysisInput(imageDataUri: String? = null, imageUnavailable: Boolean = false): AnalysisInput =
        AnalysisInput(text = evidenceText(), talker = talker, messageId = messageId,
            speaker = author.ifBlank { "朋友圈作者" }, createdAt = createdAt,
            coverage = ContextCoverage(source = "moments", scanned = comments.size),
            zoneId = java.util.TimeZone.getDefault().id, imageKey = imageKey,
            imageDataUri = imageDataUri, imageAccompaniesText = hasPhoto,
            imageUnavailable = hasPhoto && imageUnavailable)

    fun replyContext(limit: Int, imageDataUri: String? = null): ReplyContext {
        require(limit in 1..ReplyContext.MAX_MESSAGES)
        val image = if (imageKey != null && imageDataUri != null)
            ReplyImage(messageId, author.ifBlank { "朋友圈作者" }, createdAt, imageDataUri) else null
        return ReplyContext(talker, listOf(ReplyMessage(messageId, author.ifBlank { "朋友圈作者" }, createdAt,
            evidenceText())), latestLoadedId = messageId, source = ReplyContextSource.LOADED_PAGE,
            requestedMessages = limit, targetImage = image)
    }

    companion object {
    }
}
