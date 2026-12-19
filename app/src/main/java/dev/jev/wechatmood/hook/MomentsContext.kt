package dev.jev.wechatmood.hook

import dev.jev.wechatmood.core.AnalysisCacheKey
import dev.jev.wechatmood.core.AnalysisInput
import dev.jev.wechatmood.core.ContextCoverage
import dev.jev.wechatmood.reply.ReplyContext
import dev.jev.wechatmood.reply.ReplyContextSource
import dev.jev.wechatmood.reply.ReplyImage
import dev.jev.wechatmood.reply.ReplyMessage

private const val MAX_MOMENTS_EVIDENCE_CODEPOINTS = 1000
internal const val MAX_MOMENTS_IMAGES = 9

internal enum class MomentsAction { ANALYZE, REPLY }

internal data class MomentsActionOption(val action: MomentsAction, val label: String)

internal val MOMENTS_ACTION_OPTIONS = listOf(
    MomentsActionOption(MomentsAction.ANALYZE, "分析意图"),
    MomentsActionOption(MomentsAction.REPLY, "帮我评论"),
)

/** null means every real image; a set (including empty) is an explicit arbitrary subset. */
internal data class MomentsAnalysisScope(val text: Boolean = true, val imageIndices: Set<Int>? = null) {
    fun selectedIndices(imageCount: Int): List<Int> {
        val valid = 0 until imageCount.coerceAtMost(MAX_MOMENTS_IMAGES)
        return if (imageIndices == null) valid.toList() else imageIndices.filter { it in valid }.sorted()
    }

    fun label(imageCount: Int): String {
        val selected = selectedIndices(imageCount)
        if (selected.isEmpty()) return "仅文字"
        val all = selected.size == imageCount
        val images = if (all) "全部图片" else selected.joinToString("、") { "图${it + 1}" }
        return if (text) "文字 + $images" else if (all) "仅图片（全部 ${selected.size} 张）" else "仅$images"
    }

    companion object { val DEFAULT = MomentsAnalysisScope() }
}

/** Pure candidate rules keep avatars, emoji and action icons out of the post's photo count. */
internal object MomentsImageCandidatePolicy {
    private val excluded = listOf("avatar", "headimg", "headimage", "head_img", "portrait", "emoji", "sticker",
        "icon", "like", "comment", "location", "头像", "表情", "贴纸", "图标")
    private val explicitMedia = listOf("sns_image", "sns_media", "photo", "picture", "media_image", "图片")

    fun accepts(className: String, resourceName: String, description: String, widthDp: Float, heightDp: Float): Boolean {
        val label = "$className $resourceName $description".lowercase()
        if (isExcluded(label) || widthDp < 72f || heightDp < 72f) return false
        val knownWeChatImage = listOf(
            "qimageview", "qfadeimageview", "qpictureview", "tagimageview", "maskimageview", "weimageview",
        )
            .any(label::contains)
        return knownWeChatImage || explicitMedia.any(label::contains) ||
            (className.endsWith("ImageView") && minOf(widthDp, heightDp) >= 96f)
    }

    fun isExcluded(label: String) = excluded.any(label.lowercase()::contains)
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
        imageDataUris: List<String?> = imageDataUri?.let(::listOf).orEmpty(),
        scope: MomentsAnalysisScope = MomentsAnalysisScope.DEFAULT,
        supplement: String = ""): AnalysisInput {
        val selectedIndices = scope.selectedIndices(imageCount)
        require(scope.text || selectedIndices.isNotEmpty()) { "请至少选择文字或一张图片" }
        val selectedImages = selectedIndices.mapNotNull { imageDataUris.getOrNull(it) }
        val expectedImages = selectedIndices.size
        val imageScope = expectedImages > 0
        return AnalysisInput(text = if (scope.text) evidenceText() else "", talker = talker, messageId = messageId,
            speaker = author.ifBlank { "朋友圈作者" }, createdAt = createdAt,
            coverage = ContextCoverage(source = "moments", scanned = comments.size),
            zoneId = java.util.TimeZone.getDefault().id, imageKey = imageKey?.takeIf { imageScope },
            imageDataUri = selectedImages.firstOrNull(), imageDataUris = selectedImages, imageExpectedCount = expectedImages,
            imageAccompaniesText = scope.text && imageScope,
            imageUnavailable = imageScope && (selectedImages.size < expectedImages || imageUnavailable),
            analysisScope = scope.label(imageCount), supplement = supplement)
    }

    fun replyContext(limit: Int, imageDataUri: String? = null, imageDataUris: List<String?> = imageDataUri?.let(::listOf).orEmpty()): ReplyContext {
        require(limit in 1..ReplyContext.MAX_MESSAGES)
        // Keep one ReplyImage slot per host image. An empty URI marks a failed capture without
        // shifting every later image to the wrong visual index.
        val images = imageDataUris.map { ReplyImage(messageId, author.ifBlank { "朋友圈作者" }, createdAt, it.orEmpty()) }
        return ReplyContext(talker, listOf(ReplyMessage(messageId, "对方", createdAt,
            evidenceText())), latestLoadedId = messageId, source = ReplyContextSource.LOADED_PAGE,
            requestedMessages = limit, targetImage = images.firstOrNull { it.dataUri.isNotBlank() }, targetImages = images,
            momentsMode = true, momentsSnsId = snsId, momentsImageCount = imageCount,
            momentsImageUnavailable = hasPhoto && (imageDataUris.size < imageCount || imageDataUris.any { it.isNullOrBlank() }),
            momentsVisibleComments = comments.toList())
    }
}
