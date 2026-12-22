package dev.jev.wechatmood.hook

import dev.jev.wechatmood.reply.ReplyContext
import dev.jev.wechatmood.core.MomentsCommentKind

/** Applies the reply drawer's selected Moments range without touching Android views. */
internal object MomentsReplyScope {
    fun apply(context: ReplyContext, scope: MomentsAnalysisScope, includeLocation: Boolean = true): ReplyContext {
        val selectedCommentEntries = scope.selectedCommentIndices(context.momentsCommentEntries.size)
            .mapNotNull(context.momentsCommentEntries::getOrNull)
        val selectedComments = if (context.momentsCommentEntries.isEmpty()) {
            if (scope.commentIndices == null && !scope.text) emptyList()
            else scope.selectedCommentIndices(context.momentsVisibleComments.size)
                .mapNotNull(context.momentsVisibleComments::getOrNull)
        } else selectedCommentEntries.filter { it.kind == MomentsCommentKind.TEXT }.map { it.text }
            .filter(String::isNotBlank)
        val selectedIndices = scope.selectedIndices(context.targetImages.size)
        val selectedCommentImageCount = scope.selectedCommentImageCount(context.targetImages.size, context.momentsCommentEntries)
        require(scope.text || selectedComments.isNotEmpty() || selectedIndices.isNotEmpty()) {
            "请至少选择正文、评论或一张图片"
        }
        val selected = selectedIndices.mapNotNull { index ->
            context.targetImages.getOrNull(index)
        }
        val legacyContext = context.momentsCommentEntries.isEmpty() && context.momentsAuthor.isBlank() &&
            context.momentsPostText.isBlank() && context.momentsLikes.isEmpty() && context.momentsVisibility.isNullOrBlank()
        val evidence = if (legacyContext) null else if (!scope.text && selectedComments.isEmpty() &&
            selectedCommentImageCount == 0) "" else momentsEvidenceText(context.momentsAuthor, context.momentsPostText,
            selectedComments, scope.text, selectedCommentImageCount, includeLocation = includeLocation,
            likes = context.momentsLikes, visibility = context.momentsVisibility, likeCount = context.momentsLikeCount)
        val messages = if (legacyContext) {
            if (scope.text) context.messages else context.messages.map { it.copy(text = "") }
        } else context.messages.map { it.copy(text = evidence.orEmpty()) }
        return context.copy(
            messages = messages,
            targetImage = selected.firstOrNull(),
            targetImages = selected,
            momentsImageCount = selected.size,
            momentsImageUnavailable = selected.any { it.dataUri.isBlank() },
            momentsPostImageCount = selectedIndices.count { it < context.momentsPostImageCount },
            momentsVisibleComments = selectedComments,
        )
    }
}
