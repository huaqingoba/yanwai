package dev.jev.wechatmood.hook

import dev.jev.wechatmood.reply.ReplyContext

/** Applies the reply drawer's selected Moments range without touching Android views. */
internal object MomentsReplyScope {
    fun apply(context: ReplyContext, scope: MomentsAnalysisScope): ReplyContext {
        require(scope.text || scope.selectedIndices(context.targetImages.size).isNotEmpty()) {
            "请至少选择正文或一张图片"
        }
        val selected = scope.selectedIndices(context.targetImages.size).mapNotNull { index ->
            context.targetImages.getOrNull(index)
        }
        val messages = if (scope.text) context.messages else context.messages.map { it.copy(text = "") }
        return context.copy(
            messages = messages,
            targetImage = selected.firstOrNull(),
            targetImages = selected,
            momentsImageCount = selected.size,
            momentsImageUnavailable = selected.any { it.dataUri.isBlank() },
        )
    }
}
