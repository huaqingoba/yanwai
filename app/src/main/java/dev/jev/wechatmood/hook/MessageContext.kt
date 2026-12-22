package dev.jev.wechatmood.hook

import dev.jev.wechatmood.core.AnalysisInput
import dev.jev.wechatmood.core.AnalysisSettings
import dev.jev.wechatmood.core.ContextMessage
import dev.jev.wechatmood.core.ContextCoverage
import dev.jev.wechatmood.core.MessagePolicy

/** Bounded local adapter reads only; keep whole messages and disclose holes in the evidence. */
object MessageContext {
    fun collect(message: MessageMetadata, position: Int, itemAt: (Int) -> MessageMetadata?): AnalysisInput? =
        collect(message, position, contextEnabled = true, before = AnalysisSettings.DEFAULT_CONTEXT_BEFORE,
            after = 0, itemCount = null, includeLocation = true, itemAt = itemAt)

    fun collect(message: MessageMetadata, position: Int,
        contextEnabled: Boolean = true, before: Int = AnalysisSettings.DEFAULT_CONTEXT_BEFORE, after: Int = 0,
        itemCount: Int? = null, includeLocation: Boolean = true, itemAt: (Int) -> MessageMetadata?): AnalysisInput? {
        if (message.isSend != 0) return null
        val imageKey = message.imageKey
        val text = message.analysisText(includeLocation) ?: if (imageKey != null) "[图片]" else return null
        val recent = mutableListOf<ContextMessage>()
        var scanned = 0
        var media = 0
        var missing = 0
        var omittedText = 0
        var invalidTime = 0
        var truncated = false
        var characters = message.quotedMessage()?.text?.length ?: 0
        var cursor = position - 1
        var newerTime = message.createdAt
        val normalizedBefore = before.coerceIn(0, MessagePolicy.MAX_CONTEXT_MESSAGES)
        val normalizedAfter = after.coerceIn(0, MessagePolicy.MAX_CONTEXT_MESSAGES)
        while (contextEnabled && cursor >= 0 && (itemCount == null || cursor < itemCount) &&
            scanned < MessagePolicy.MAX_CONTEXT_SCAN && recent.size < normalizedBefore) {
            val previous = runCatching { itemAt(cursor) }.getOrNull()
            cursor--; scanned++
            if (previous == null) { missing++; continue }
            if (previous.talker != message.talker) { missing++; continue }
            if (previous.createdAt > 0 && newerTime > 0 && previous.createdAt > newerTime) {
                invalidTime++; continue
            }
            if (previous.createdAt > 0) newerTime = previous.createdAt
            if (!previous.isAnalysisContent(includeLocation)) {
                if (previous.isOmittedMedia(includeLocation)) media++
                continue
            }
            val previousText = previous.analysisText(includeLocation)
            if (previousText == null) { omittedText++; continue }
            val quoted = previous.quotedMessage()
            val size = previousText.length + (quoted?.text?.length ?: 0)
            if (characters + size > MessagePolicy.MAX_CONTEXT_CHARACTERS) {
                omittedText++; truncated = true; break // Do not cherry-pick older short messages around a missing long turn.
            }
            characters += size
            recent += ContextMessage(previous.speaker(), previousText, previous.createdAt, previous.messageId,
                previous.voiceSource(), quoted = quoted)
        }
        val beforeContext = recent.asReversed().toList()
        val context = mutableListOf<ContextMessage>().apply { addAll(beforeContext) }
        var afterCursor = position + 1
        var olderTime = message.createdAt
        var afterSelected = 0
        while (contextEnabled && afterCursor >= 0 && (itemCount == null || afterCursor < itemCount) && afterSelected < normalizedAfter &&
            scanned < MessagePolicy.MAX_CONTEXT_SCAN && context.size < MessagePolicy.MAX_CONTEXT_MESSAGES) {
            val next = runCatching { itemAt(afterCursor) }.getOrNull()
            afterCursor++; scanned++
            if (next == null) { missing++; continue }
            if (next.talker != message.talker) { missing++; continue }
            if (next.createdAt > 0 && olderTime > 0 && next.createdAt < olderTime) {
                invalidTime++; continue
            }
            if (next.createdAt > 0) olderTime = next.createdAt
            if (!next.isAnalysisContent(includeLocation)) {
                if (next.isOmittedMedia(includeLocation)) media++
                continue
            }
            val nextText = next.analysisText(includeLocation)
            if (nextText == null) { omittedText++; continue }
            val quoted = next.quotedMessage()
            val size = nextText.length + (quoted?.text?.length ?: 0)
            if (characters + size > MessagePolicy.MAX_CONTEXT_CHARACTERS) {
                omittedText++; truncated = true; break
            }
            characters += size
            context += ContextMessage(next.speaker(), nextText, next.createdAt, next.messageId,
                next.voiceSource(), quoted = quoted, isAfterTarget = true)
            afterSelected++
        }
        truncated = truncated || (contextEnabled && scanned >= MessagePolicy.MAX_CONTEXT_SCAN) ||
            (contextEnabled && ((normalizedBefore > 0 && cursor >= 0) || context.size >= MessagePolicy.MAX_CONTEXT_MESSAGES ||
                (normalizedAfter > afterSelected && scanned >= MessagePolicy.MAX_CONTEXT_SCAN)))
        return AnalysisInput(text, message.talker, context, message.messageId, message.speaker(),
            message.createdAt, ContextCoverage("loaded_page", scanned, media, missing, omittedText, invalidTime,
                truncated), voice = message.voiceSource(), quoted = message.quotedMessage(), imageKey = imageKey,
            imageHasText = imageKey != null && message.type == 1, imageIsEmoji = message.imageIsEmoji,
            contextBeforeLimit = normalizedBefore, contextAfterLimit = normalizedAfter)
    }
}
