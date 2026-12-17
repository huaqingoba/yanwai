package dev.jev.wechatmood.hook

import dev.jev.wechatmood.core.AnalysisCacheKey
import dev.jev.wechatmood.core.AnalysisInput
import dev.jev.wechatmood.core.ContextCoverage
import dev.jev.wechatmood.reply.ReplyContext
import dev.jev.wechatmood.reply.ReplyContextSource
import dev.jev.wechatmood.reply.ReplyImage
import dev.jev.wechatmood.reply.ReplyMessage

private const val MAX_MOMENTS_EVIDENCE_CODEPOINTS = 1000

internal enum class MomentsAction { ANALYZE, REPLY }

internal data class MomentsActionOption(val action: MomentsAction, val label: String)

internal val MOMENTS_ACTION_OPTIONS = listOf(
    MomentsActionOption(MomentsAction.ANALYZE, "分析意图"),
    MomentsActionOption(MomentsAction.REPLY, "帮我回"),
)

/** What part of one Moments post is sent to the analysis model. */
internal data class MomentsAnalysisScope(val text: Boolean = true, val imageIndex: Int? = null,
    val allImages: Boolean = true) {
    fun label(imageCount: Int): String = when {
        imageCount <= 0 -> "仅文字"
        text && allImages -> if (imageCount == 1) "文字 + 图片" else "文字 + 全部图片"
        text && imageIndex != null -> if (imageCount == 1) "文字 + 图片" else "文字 + 图${imageIndex + 1}"
        !text && allImages -> "仅图片"
        !text && imageIndex != null -> if (imageCount == 1) "仅图片" else "仅图${imageIndex + 1}"
        else -> "仅文字"
    }
    companion object { val DEFAULT = MomentsAnalysisScope() }
}

/** Content captured from one visible WeChat Moments item; it never consults or writes chat history. */
internal data class MomentsContext(
    val snsId: String,
    val author: String,
    val text: String,
    val comments: List<String>,
    val createdAt: Long,
    val hasPhoto: Boolean,
    val authorUsername: String = "",
    val imageCount: Int = if (hasPhoto) 1 else 0,
) {
    /** A real contact id makes profile/style lookup identical to the chat drawer. */
    val talker: String = authorUsername.ifBlank { "moments:${AnalysisCacheKey.digest(snsId).take(32)}" }
    val messageId: Long = AnalysisCacheKey.digest("moments-id", snsId).take(15).toLong(16).coerceAtLeast(1)
    val imageKey: String? = if (hasPhoto) "moments:${AnalysisCacheKey.digest("moments-image", snsId)}" else null

    private fun evidenceText(): String = buildString {
        append("朋友圈 · 作者：").append(author.ifBlank { "未知" })
        if (text.isNotBlank()) append("\n正文：").append(text.trim())
        if (comments.isNotEmpty()) append("\n可见评论：").append(comments.joinToString("；"))
    }.codePoints().limit(MAX_MOMENTS_EVIDENCE_CODEPOINTS.toLong()).toArray().let { String(it, 0, it.size) }

    fun analysisInput(imageDataUri: String? = null, imageUnavailable: Boolean = false,
        imageDataUris: List<String?> = imageDataUri?.let(::listOf).orEmpty(), scope: MomentsAnalysisScope = MomentsAnalysisScope.DEFAULT): AnalysisInput {
        val selectedImages = when {
            scope.text && !scope.allImages && scope.imageIndex == null -> emptyList()
            scope.imageIndex != null -> imageDataUris.getOrNull(scope.imageIndex)?.let(::listOfNotNull).orEmpty()
            else -> imageDataUris.filterNotNull()
        }
        val selectedText = if (scope.text) evidenceText() else "朋友圈附图（共 ${selectedImages.size.coerceAtLeast(imageCount)} 张），请只分析图片。"
        val imageScope = !scope.text || scope.allImages || scope.imageIndex != null
        val expectedImages = if (!imageScope || !hasPhoto) 0 else if (scope.imageIndex != null) 1 else imageCount
        return AnalysisInput(text = selectedText, talker = talker, messageId = messageId,
            speaker = author.ifBlank { "朋友圈作者" }, createdAt = createdAt,
            coverage = ContextCoverage(source = "moments", scanned = comments.size),
            zoneId = java.util.TimeZone.getDefault().id, imageKey = imageKey?.takeIf { imageScope && hasPhoto },
            imageDataUri = selectedImages.firstOrNull(), imageDataUris = selectedImages, imageExpectedCount = expectedImages,
            imageAccompaniesText = scope.text && hasPhoto,
            imageUnavailable = imageScope && hasPhoto && (selectedImages.size < expectedImages || imageUnavailable),
            analysisScope = scope.label(imageCount))
    }

    fun replyContext(limit: Int, imageDataUri: String? = null, imageDataUris: List<String> = imageDataUri?.let(::listOf).orEmpty()): ReplyContext {
        require(limit in 1..ReplyContext.MAX_MESSAGES)
        val images = imageDataUris.map { ReplyImage(messageId, author.ifBlank { "朋友圈作者" }, createdAt, it) }
        return ReplyContext(talker, listOf(ReplyMessage(messageId, "对方", createdAt,
            evidenceText())), latestLoadedId = messageId, source = ReplyContextSource.LOADED_PAGE,
            requestedMessages = limit, targetImage = images.firstOrNull(), targetImages = images,
            momentsMode = true, momentsSnsId = snsId, momentsImageCount = imageCount,
            momentsImageUnavailable = hasPhoto && imageDataUris.size < imageCount)
    }

    companion object {
    }
}
