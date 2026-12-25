package dev.jev.wechatmood.hook

import dev.jev.wechatmood.core.AnalysisCacheKey
import dev.jev.wechatmood.core.AnalysisInput
import dev.jev.wechatmood.core.ContextCoverage
import dev.jev.wechatmood.core.MomentsCommentEntry
import dev.jev.wechatmood.core.MomentsCommentKind
import dev.jev.wechatmood.reply.ReplyContext
import dev.jev.wechatmood.reply.ReplyContextSource
import dev.jev.wechatmood.reply.ReplyImage
import dev.jev.wechatmood.reply.ReplyMessage

private const val MAX_MOMENTS_EVIDENCE_CODEPOINTS = 1000
internal const val MAX_MOMENTS_IMAGES = 9
internal const val MAX_MOMENTS_TOTAL_IMAGES = MAX_MOMENTS_IMAGES * 2

internal enum class MomentsAction { ANALYZE, REPLY }

internal data class MomentsActionOption(val action: MomentsAction, val label: String)

internal val MOMENTS_ACTION_OPTIONS = listOf(
    MomentsActionOption(MomentsAction.ANALYZE, "分析意图"),
    MomentsActionOption(MomentsAction.REPLY, "帮我评论"),
)

/** null means every item; a set (including empty) is an explicit arbitrary subset. */
internal data class MomentsAnalysisScope(
    val text: Boolean = true,
    val imageIndices: Set<Int>? = null,
    val commentIndices: Set<Int>? = null,
) {
    fun selectedIndices(imageCount: Int): List<Int> {
        val valid = 0 until imageCount.coerceAtMost(MAX_MOMENTS_TOTAL_IMAGES)
        return if (imageIndices == null) valid.toList() else imageIndices.filter { it in valid }.sorted()
    }

    fun selectedCommentIndices(commentCount: Int): List<Int> {
        val valid = 0 until commentCount
        return if (commentIndices == null) valid.toList() else commentIndices.filter { it in valid }.sorted()
    }

    fun selectedCommentImageCount(imageCount: Int, commentEntries: List<MomentsCommentEntry>): Int {
        val selectedImages = selectedIndices(imageCount).toSet()
        return selectedCommentIndices(commentEntries.size).count { index ->
            commentEntries[index].kind == MomentsCommentKind.IMAGE &&
                commentEntries[index].imageIndex?.let { it in selectedImages } == true
        }
    }

    fun label(imageCount: Int, commentEntries: List<MomentsCommentEntry> = emptyList()): String {
        val selected = selectedIndices(imageCount)
        if (commentEntries.isNotEmpty()) {
            val selectedComments = selectedCommentIndices(commentEntries.size).mapNotNull(commentEntries::getOrNull)
            val textCount = selectedComments.count { it.kind == MomentsCommentKind.TEXT }
            val commentImageCount = selectedCommentImageCount(imageCount, commentEntries)
            return buildList {
                if (text) add("正文")
                if (textCount > 0) add("评论$textCount")
                if (selected.isNotEmpty()) add("图${selected.size}")
                if (isEmpty()) add("未选择内容")
                if (commentImageCount > 0) add("评论图$commentImageCount")
            }.joinToString("+")
        }
        if (selected.isEmpty()) return "仅文字"
        val all = selected.size == imageCount
        val images = if (all) "全部图片" else selected.joinToString("、") { "图${it + 1}" }
        return if (text) "文字 + $images" else if (all) "仅图片（全部 ${selected.size} 张）" else "仅$images"
    }

    companion object { val DEFAULT = MomentsAnalysisScope() }
}

internal fun momentsEvidenceText(author: String, postText: String, comments: List<String>, includePostText: Boolean,
    commentImageCount: Int = 0, includeLocation: Boolean = true, likes: List<String> = emptyList(),
    visibility: String? = null, likeCount: Int? = null): String {
    val singleLine: (String) -> String = { it.trim().replace('\r', ' ').replace('\n', ' ') }
    val visiblePostText = if (includeLocation) postText else postText.lineSequence()
        .filterNot { it.trimStart().startsWith("[位置]") }.joinToString("\n").trim()
    val lines = mutableListOf("朋友圈 · 作者：${author.ifBlank { "未知" }}")
    if (includePostText && visiblePostText.isNotBlank()) lines += "正文：${singleLine(visiblePostText)}"
    val selectedComments = comments.map(singleLine).filter(String::isNotBlank)
    val annotation = "（含评论图片 $commentImageCount 张）".takeIf { commentImageCount > 0 }
    val annotationPoints = annotation?.let { 1 + it.codePointCount(0, it.length) } ?: 0
    val prefixPoints = lines.sumOf { it.codePointCount(0, it.length) } + lines.size - 1
    val firstCommentPoints = selectedComments.firstOrNull()?.let {
        "\n评论：\n1. $it".let { line -> line.codePointCount(0, line.length) }
    } ?: 0
    // Keep the existing whole-line body/comment policy. Supplementary lines are capped, and cannot
    // evict the first comment when that comment would have fitted without the new metadata.
    val available = MAX_MOMENTS_EVIDENCE_CODEPOINTS - prefixPoints - annotationPoints
    val reservedComment = firstCommentPoints.takeIf { it <= available } ?: 0
    var interactionBudget = (available - reservedComment).coerceIn(0, 180)
    visibility?.let(singleLine)?.takeIf(String::isNotBlank)?.let { label ->
        val line = "可见范围：$label"
        val points = 1 + line.codePointCount(0, line.length)
        if (points <= interactionBudget) {
            lines += line
            interactionBudget -= points
        }
    }
    momentsLikeLine(likes.map(singleLine).filter(String::isNotBlank), likeCount,
        minOf(160, interactionBudget - 1))?.let(lines::add)
    if (selectedComments.isNotEmpty()) {
        lines += "评论："
        selectedComments.forEachIndexed { index, comment -> lines += "${index + 1}. $comment" }
    }
    val result = mutableListOf<String>()
    var codePoints = 0
    var commentHeaderCodePoints = 0
    for (line in lines) {
        val separator = if (result.isEmpty()) 0 else 1
        val reserved = annotation?.let { 1 + it.codePointCount(0, it.length) } ?: 0
        val linePoints = line.codePointCount(0, line.length)
        if (codePoints + separator + linePoints + reserved > MAX_MOMENTS_EVIDENCE_CODEPOINTS) {
            if (line.startsWith("1. ") && result.lastOrNull() == "评论：") {
                result.removeAt(result.lastIndex)
                codePoints -= commentHeaderCodePoints
            }
            break
        }
        result += line
        codePoints += separator + linePoints
        if (line == "评论：") commentHeaderCodePoints = separator + linePoints
    }
    if (annotation != null && codePoints + 1 + annotation.codePointCount(0, annotation.length) <=
        MAX_MOMENTS_EVIDENCE_CODEPOINTS) result += annotation
    return result.joinToString("\n")
}

private fun momentsLikeLine(likes: List<String>, likeCount: Int?, budget: Int): String? {
    val prefix = "点赞："
    val total = maxOf(likes.size, likeCount ?: 0)
    if (total <= 0 || budget <= 0) return null
    if (likes.isEmpty()) return "${prefix}共 $total 人".takeIf {
        it.codePointCount(0, it.length) <= budget
    }
    if (likes.size <= 12 && total == likes.size) {
        val full = prefix + likes.joinToString("、")
        if (full.codePointCount(0, full.length) <= budget) return full
    }
    val suffix = "…等 $total 人"
    var remaining = budget - prefix.length - suffix.codePointCount(0, suffix.length)
    if (remaining <= 0) return null
    val shown = ArrayList<String>()
    for (name in likes.take(12)) {
        val points = name.codePointCount(0, name.length)
        val separator = if (shown.isEmpty()) 0 else 1
        if (points + separator > remaining) {
            if (shown.isEmpty()) shown += name.substring(0, name.offsetByCodePoints(0, remaining))
            break
        }
        shown += name
        remaining -= points + separator
    }
    return prefix + shown.joinToString("、") + suffix
}

/** Pure candidate rules keep avatars, emoji and action icons out of the post's photo count. */
internal object MomentsImageCandidatePolicy {
    private const val PHOTO_DESCRIPTION = "\u56fe\u7247"
    private val excluded = listOf("avatar", "headimg", "headimage", "head_img", "portrait", "emoji", "sticker",
        "snsavatarimageview", "icon", "like", "comment", "location", "头像", "表情", "贴纸", "图标")
    private val explicitMedia = listOf("sns_image", "sns_media", "photo", "picture", "media_image", "图片")

    fun accepts(className: String, resourceName: String, description: String, widthDp: Float, heightDp: Float,
        visible: Boolean = true, insideVideo: Boolean = false, gone: Boolean = false, alpha: Float = 1f): Boolean {
        if (rejectionReason(className, resourceName, description, widthDp, heightDp, visible, insideVideo, gone,
                alpha) != null) return false
        val label = "$className $resourceName $description".lowercase()
        if (isVideoCover(className, description, insideVideo, gone)) return true
        val knownWeChatImage = listOf(
            "qimageview", "qfadeimageview", "qpictureview", "tagimageview", "maskimageview", "weimageview",
        )
            .any(label::contains)
        return knownWeChatImage || explicitMedia.any(label::contains) ||
            (className.endsWith("ImageView") && minOf(widthDp, heightDp) >= 96f)
    }

    fun rejectionReason(className: String, resourceName: String, description: String,
        widthDp: Float, heightDp: Float, visible: Boolean = true, insideVideo: Boolean = false,
        gone: Boolean = false, alpha: Float = 1f): String? {
        val label = "$className $resourceName $description".lowercase()
        val videoCover = isVideoCover(className, description, insideVideo, gone)
        if (gone || !visible && !videoCover) return "not_visible"
        if (alpha <= 0f) return "transparent"
        if (isExcluded(label)) return "excluded_label"
        if (widthDp <= 0f || heightDp <= 0f) return "no_bounds"
        if (widthDp < 72f || heightDp < 72f) return "below_72dp"
        if (videoCover) return null
        val knownWeChatImage = listOf("qimageview", "qfadeimageview", "qpictureview", "tagimageview",
            "maskimageview", "weimageview").any(label::contains)
        return if (knownWeChatImage || explicitMedia.any(label::contains) ||
            className.endsWith("ImageView") && minOf(widthDp, heightDp) >= 96f) null else "unmatched_image_type"
    }

    fun isVideoCover(className: String, description: String, insideVideo: Boolean, gone: Boolean = false): Boolean =
        insideVideo && !gone && className.contains("MaskImageView", ignoreCase = true) &&
            PHOTO_DESCRIPTION in description

    fun acceptsLivePhotoWrapper(className: String, resourceName: String, description: String,
        widthDp: Float, heightDp: Float, visible: Boolean = true): Boolean {
        val label = "$className $resourceName $description".lowercase()
        return visible && "maskimagewithlivephototagview" in label && !isExcluded(label) && widthDp >= 72f && heightDp >= 72f
    }

    fun dedupPriority(className: String, resourceName: String, description: String): Int {
        val label = "$className $resourceName $description".lowercase()
        return when {
            "图片" in description -> 3
            "maskimageview" in label || "maskimagewithlivephototagview" in label -> 2
            "photo" in label || "picture" in label -> 1
            else -> 0
        }
    }

    fun isExcluded(label: String) = excluded.any(label.lowercase()::contains)
}

internal data class MomentsCommentSpanPosition(val commentIndex: Int?, val start: Int, val end: Int)

internal object MomentsCommentSpanPolicy {
    fun isEmojiSpanClass(className: String): Boolean = listOf("emoji", "emotion", "smiley")
        .any(className.lowercase()::contains)

    fun hasValidDrawable(width: Int, height: Int): Boolean = width > 0 && height > 0

    fun commentIndex(text: String, start: Int, end: Int): Int? {
        if (start < 0 || end <= start || start > text.length) return null
        var lineStart = 0
        var commentIndex = 0
        while (lineStart <= text.length) {
            val lineEnd = text.indexOf('\n', lineStart).takeIf { it >= 0 } ?: text.length
            val line = text.substring(lineStart, lineEnd)
            val visibleLine = line.replace("\uFFFC", "").isNotBlank()
            val overlaps = start <= lineEnd && end > lineStart
            if (overlaps) return if (visibleLine) commentIndex else null
            if (visibleLine) commentIndex++
            if (lineEnd == text.length) break
            lineStart = lineEnd + 1
        }
        return null
    }

    fun ordered(positions: List<MomentsCommentSpanPosition>): List<MomentsCommentSpanPosition> =
        positions.sortedWith(compareBy<MomentsCommentSpanPosition> { it.commentIndex ?: Int.MAX_VALUE }
            .thenBy { it.start }.thenBy { it.end })

    fun <T> orderedByPosition(items: List<T>, position: (T) -> MomentsCommentSpanPosition): List<T> =
        items.sortedWith(compareBy<T> { position(it).commentIndex ?: Int.MAX_VALUE }
            .thenBy { position(it).start }.thenBy { position(it).end })
}

internal object MomentsCommentImagePolicy {
    private val excludedLabels = listOf("avatar", "headimg", "head_img", "portrait", "snsavatarimageview",
        "icon", "like", "comment_icon", "comment_button", "commentbtn", "location", "menu", "more", "reply",
        "arrow", "chevron", "red_dot", "reddot", "badge", "头像", "图标", "点赞", "回复", "定位", "菜单",
        "更多", "箭头", "红点", "表情", "贴纸")

    fun rejectionReason(className: String, resourceName: String, description: String, widthDp: Float, heightDp: Float,
        visible: Boolean = true, alpha: Float = 1f, isPostMedia: Boolean = false): String? {
        val label = "$className $resourceName $description".lowercase()
        if (isPostMedia) return "post_media"
        if (!visible) return "not_visible"
        if (alpha <= 0f) return "transparent"
        if (excludedLabels.any(label::contains)) return "excluded_label"
        val controlImage = className.contains("ImageButton", ignoreCase = true) ||
            className.contains("WeImageView", ignoreCase = true)
        val explicitMedia = listOf("photo", "picture", "media", "image", "图片", "照片")
            .any("$resourceName $description".lowercase()::contains)
        if (controlImage && !explicitMedia && listOf("comment", "评论").any(label::contains))
            return "excluded_control_label"
        if (widthDp < 16f || heightDp < 16f) return "below_16dp"
        val imageLike = listOf("image", "photo", "picture")
            .any(className.lowercase()::contains)
        return if (imageLike) null else "unmatched_image_type"
    }

    fun accepts(className: String, resourceName: String, description: String, widthDp: Float, heightDp: Float,
        visible: Boolean = true, alpha: Float = 1f, isPostMedia: Boolean = false): Boolean =
        rejectionReason(className, resourceName, description, widthDp, heightDp, visible, alpha, isPostMedia) == null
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
    val commentImageCount: Int = 0,
    val commentEntries: List<MomentsCommentEntry> = comments.mapIndexed { index, comment ->
        MomentsCommentEntry("comment-$index-text", MomentsCommentKind.TEXT, comment, commentIndex = index)
    },
    val interactions: MomentsInteractions = MomentsInteractions(),
    val hasVideo: Boolean = false,
) {
    /** A real contact id makes profile/style lookup identical to the chat drawer. */
    val talker: String = authorUsername.ifBlank { "moments:${AnalysisCacheKey.digest(snsId).take(32)}" }
    val messageId: Long = AnalysisCacheKey.digest("moments-id", snsId).take(15).toLong(16).coerceAtLeast(1)
    val totalImageCount: Int get() = imageCount + commentImageCount
    val imageKey: String? = if (totalImageCount > 0) "moments:${AnalysisCacheKey.digest("moments-image", snsId)}" else null

    private fun evidenceText(scope: MomentsAnalysisScope = MomentsAnalysisScope.DEFAULT,
        includeLocation: Boolean = true): String {
        val selectedCommentEntries = scope.selectedCommentIndices(commentEntries.size).mapNotNull(commentEntries::getOrNull)
        val selectedComments = selectedCommentEntries
            .filter { it.kind == MomentsCommentKind.TEXT }
            .map { it.text.trim() }.filter(String::isNotBlank)
        val commentImageCount = scope.selectedCommentImageCount(totalImageCount, commentEntries)
        if (!scope.text && selectedComments.isEmpty() && commentImageCount == 0) return ""
        return momentsEvidenceText(author, text, selectedComments, scope.text, commentImageCount,
            includeLocation = includeLocation, likes = interactions.likeLabels,
            visibility = interactions.visibility?.label, likeCount = interactions.likeCount)
    }

    fun analysisInput(imageDataUri: String? = null, imageUnavailable: Boolean = false,
        imageDataUris: List<String?> = imageDataUri?.let(::listOf).orEmpty(),
        scope: MomentsAnalysisScope = MomentsAnalysisScope.DEFAULT,
        supplement: String = "", includeLocation: Boolean = true): AnalysisInput {
        val selectedCommentEntries = scope.selectedCommentIndices(commentEntries.size).mapNotNull(commentEntries::getOrNull)
        val selectedTextComments = selectedCommentEntries.filter { it.kind == MomentsCommentKind.TEXT }
        val selectedIndices = scope.selectedIndices(totalImageCount)
        require(scope.text || selectedTextComments.isNotEmpty() || selectedIndices.isNotEmpty()) { "请至少选择文字、评论或一张图片" }
        val selectedImages = selectedIndices.mapNotNull { imageDataUris.getOrNull(it) }
        val expectedImages = selectedIndices.size
        val imageScope = expectedImages > 0
        val hasTextEvidence = scope.text || selectedTextComments.isNotEmpty()
        return AnalysisInput(text = evidenceText(scope, includeLocation), talker = talker, messageId = messageId,
            speaker = author.ifBlank { "朋友圈作者" }, createdAt = createdAt,
            coverage = ContextCoverage(source = "moments", scanned = selectedTextComments.size),
            zoneId = java.util.TimeZone.getDefault().id, imageKey = imageKey?.takeIf { imageScope },
            imageDataUri = selectedImages.firstOrNull(), imageDataUris = selectedImages, imageExpectedCount = expectedImages,
            imageAccompaniesText = hasTextEvidence && imageScope,
            imageUnavailable = imageScope && (selectedImages.size < expectedImages || imageUnavailable),
            analysisScope = scope.label(totalImageCount, commentEntries), supplement = supplement)
    }

    fun replyContext(limit: Int, imageDataUri: String? = null,
        imageDataUris: List<String?> = imageDataUri?.let(::listOf).orEmpty(), includeLocation: Boolean = true): ReplyContext {
        require(limit in 1..ReplyContext.MAX_MESSAGES)
        // Keep one ReplyImage slot per host image. An empty URI marks a failed capture without
        // shifting every later image to the wrong visual index.
        val images = imageDataUris.map { ReplyImage(messageId, author.ifBlank { "朋友圈作者" }, createdAt, it.orEmpty()) }
        return ReplyContext(talker, listOf(ReplyMessage(messageId, "对方", createdAt,
            evidenceText(includeLocation = includeLocation))), latestLoadedId = messageId, source = ReplyContextSource.LOADED_PAGE,
            requestedMessages = limit, targetImage = images.firstOrNull { it.dataUri.isNotBlank() }, targetImages = images,
            momentsMode = true, momentsSnsId = snsId, momentsImageCount = totalImageCount,
            momentsImageUnavailable = totalImageCount > 0 && (imageDataUris.size < totalImageCount ||
                imageDataUris.take(totalImageCount).any { it.isNullOrBlank() }),
            momentsVisibleComments = comments.toList(), momentsCommentEntries = commentEntries,
            momentsPostImageCount = imageCount, momentsAuthor = author, momentsPostText = text,
            momentsLikes = interactions.likeLabels, momentsVisibility = interactions.visibility?.label,
            momentsLikeCount = interactions.likeCount)
    }
}
