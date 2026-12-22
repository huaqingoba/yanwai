package dev.jev.wechatmood.reply

import dev.jev.wechatmood.hook.MessageMetadata
import dev.jev.wechatmood.core.MomentsCommentEntry
import java.security.MessageDigest
import dev.jev.wechatmood.voice.VoiceSource
import dev.jev.wechatmood.voice.VoiceState

data class ReplyMessage(val id: Long, val speaker: String, val time: Long, val text: String,
    val voice: VoiceSource? = null, val voiceState: VoiceState = if (voice == null) VoiceState.NONE else VoiceState.WAITING)
data class ReplyImage(val messageId: Long, val speaker: String, val time: Long, val dataUri: String)

/** A focus window counts messages strictly before and after the selected message. */
data class ReplyFocusRange(val beforeCount: Int = ReplyContext.MAX_MESSAGES - 1, val afterCount: Int = 0) {
    val requestedMessages: Int get() = (beforeCount.toLong() + 1L + afterCount).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    fun valid(): Boolean = beforeCount >= 0 && afterCount >= 0 &&
        beforeCount.toLong() + 1L + afterCount <= ReplyContext.MAX_MESSAGES

    companion object {
        val DEFAULT = ReplyFocusRange()
        val OPTIONS = listOf(0, 10, 30, 50, ReplyContext.MAX_MESSAGES - 1)
    }
}

/** Frozen focus identity plus the chosen range, retained with the evidence and request cache key. */
data class ReplyFocusWindow(val focusMessageId: Long, val range: ReplyFocusRange) {
    val beforeCount get() = range.beforeCount
    val afterCount get() = range.afterCount
    val requestedMessages get() = range.requestedMessages
    fun valid(): Boolean = focusMessageId > 0 && range.valid()
}

/** Identity check only. Reading history never captures media. */
data class ReplyHistoryAnchor(val id: Long, val type: Int, val sent: Int, val time: Long, val digest: String) {
    fun matches(record: MessageMetadata): Boolean = this == from(record)
    companion object {
        fun from(record: MessageMetadata) = ReplyHistoryAnchor(record.messageId, record.type, record.isSend, record.createdAt,
            MessageDigest.getInstance("SHA-256").digest(record.content.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) })
    }
}
enum class ReplyContextSource { LOADED_PAGE, LOCAL_HISTORY }
data class ReplyContext(val talker: String, val messages: List<ReplyMessage>, val omittedMedia: Int = 0,
    val trimmed: Boolean = false, val latestLoadedId: Long = messages.lastOrNull()?.id ?: 0,
    val source: ReplyContextSource = ReplyContextSource.LOADED_PAGE, val historyFailure: String? = null,
    val requestedMessages: Int = MAX_MESSAGES, val historyAnchor: ReplyHistoryAnchor? = null,
    val background: ContactBackground = ContactBackground(), val ambient: ReplyAmbient = ReplyAmbient(),
    /**
     * 这个联系人已整理出的口吻说明（[dev.jev.wechatmood.memory.MemoryStorage] 的 ownStyle）。
     * 空串表示没有数据：此时系统提示词与加入口吻功能之前逐字节相同。
     */
    val personalStyle: String = "", val targetImage: ReplyImage? = null,
    val targetImages: List<ReplyImage> = targetImage?.let(::listOf).orEmpty(),
    val momentsMode: Boolean = false, val momentsSnsId: String? = null,
    val momentsImageCount: Int = targetImages.size, val momentsImageUnavailable: Boolean = false,
    val momentsVisibleComments: List<String> = emptyList(), val momentsTargetComment: String? = null,
    val momentsCommentEntries: List<MomentsCommentEntry> = emptyList(),
    val momentsPostImageCount: Int = momentsImageCount, val momentsAuthor: String = "", val momentsPostText: String = "",
    val focusWindow: ReplyFocusWindow? = null, val focusAnchor: ReplyHistoryAnchor? = null) {
    val fingerprint: String get() {
        val text = messages.joinToString("\u0000") { "${it.id}:${it.speaker.length}:${it.speaker}:${it.time}:${it.text.length}:${it.text}:${it.voice?.key.orEmpty()}:${it.voiceState}" }
        val focus = focusWindow?.let { "|focus:${it.focusMessageId}:${it.beforeCount}:${it.afterCount}" }.orEmpty()
        val target = (targetImage ?: targetImages.firstOrNull())?.let { "|image:${it.messageId}:${it.time}" }.orEmpty() +
            if (targetImages.isNotEmpty()) {
                "|images:" + targetImages.joinToString(",") { image ->
                    MessageDigest.getInstance("SHA-256").digest(image.dataUri.toByteArray())
                        .joinToString("") { byte -> "%02x".format(byte) }.take(16)
                }
            } else ""
        val momentsTarget = momentsTargetComment?.trim()?.takeIf(String::isNotEmpty)?.let { "|moments-target:${it.length}:$it" }.orEmpty()
        return MessageDigest.getInstance("SHA-256").digest("$talker:$latestLoadedId:${background.revision}:$text$focus$target$momentsTarget".toByteArray())
            .joinToString("") { "%02x".format(it) }
    }

    fun withoutLocationEvidence(): ReplyContext {
        val safeMessages = messages.mapNotNull { message ->
            val text = withoutLocation(message.text)
            if (text.isBlank() && message.voice == null) null else message.copy(text = text)
        }
        return copy(messages = safeMessages, momentsPostText = withoutLocation(momentsPostText))
    }

    private fun withoutLocation(text: String): String = text.lineSequence().mapNotNull { line ->
        val trimmed = line.trimStart()
        if (trimmed.startsWith("[位置]")) return@mapNotNull null
        val bodyPrefix = "正文："
        if (!trimmed.startsWith(bodyPrefix)) return@mapNotNull line
        val prefixIndex = line.indexOf(bodyPrefix)
        val body = line.substring(prefixIndex + bodyPrefix.length)
        val locationIndex = body.indexOf(" [位置]")
        val visibleBody = (if (locationIndex < 0) body else body.substring(0, locationIndex)).trimEnd()
        if (visibleBody.isBlank() || visibleBody.trimStart().startsWith("[位置]")) null
        else line.substring(0, prefixIndex) + bodyPrefix + visibleBody
    }.joinToString("\n").trim()

    /** Reapply the focus-centered character cap after voice transcription expands placeholders. */
    fun enforceFocusCharacterBudget(): ReplyContext {
        val window = focusWindow ?: return this
        if (messages.sumOf { it.text.length.toLong() } <= MAX_CHARACTERS) return this
        val retained = messages.toMutableList()
        var centerPosition = retained.indexOfFirst { it.id == window.focusMessageId }
        if (centerPosition < 0) {
            val anchorTime = focusAnchor?.time ?: targetImage?.time ?: 0L
            centerPosition = retained.indexOfFirst {
                it.time > anchorTime || (it.time == anchorTime && it.id > window.focusMessageId)
            }.let { if (it < 0) retained.size else it }
        }
        var characters = retained.sumOf { it.text.length.toLong() }
        while (characters > MAX_CHARACTERS && retained.size > 1) {
            val focused = retained.indexOfFirst { it.id == window.focusMessageId }
            val center = if (focused >= 0) focused else centerPosition
            val farthest = retained.indices.filter { retained[it].id != window.focusMessageId }.maxWithOrNull(
                compareBy<Int> {
                    if (it < center) center - it else it - center + if (focused >= 0) 0 else 1
                }.thenBy { -it }) ?: break
            characters -= retained.removeAt(farthest).text.length
            if (focused < 0 && farthest < centerPosition) centerPosition--
        }
        val focusIndex = retained.indexOfFirst { it.id == window.focusMessageId }
        val clipIndex = if (focusIndex >= 0) focusIndex else retained.indices.minByOrNull {
            if (it < centerPosition) centerPosition - it else it - centerPosition + 1
        }
        if (characters > MAX_CHARACTERS && clipIndex != null) {
            val message = retained[clipIndex]
            val end = MAX_CHARACTERS
            val safeEnd = if (message.text.length > end && message.text[end - 1].isHighSurrogate() &&
                message.text[end].isLowSurrogate()) end - 1 else end
            retained[clipIndex] = message.copy(text = message.text.take(safeEnd))
        }
        return copy(messages = retained, trimmed = true)
    }

    companion object {
        const val MAX_MESSAGES = 100
        const val MAX_CHARACTERS = 48000
        fun collect(talker: String, records: List<MessageMetadata>, maxMessages: Int = MAX_MESSAGES,
            targetImage: ReplyImage? = null, includeLocation: Boolean = true): ReplyContext {
            require(maxMessages in 1..MAX_MESSAGES)
            val same = records.filter { it.talker == talker }.distinctBy { if (it.messageId > 0) "id:${it.messageId}" else "${it.createdAt}:${it.isSend}:${it.content}" }
            val eligible = same.mapNotNull { ReplyHistory.message(it, includeLocation) }
            val text = eligible.takeLast(maxMessages)
            var budget = MAX_CHARACTERS
            var trimmed = eligible.size > maxMessages
            val selected = text.asReversed().mapNotNull { message ->
                if (budget <= 0) { trimmed = true; return@mapNotNull null }
                val body = message.text
                val end = minOf(body.length, budget).let {
                    if (it < body.length && it > 0 && body[it - 1].isHighSurrogate() && body[it].isLowSurrogate()) it - 1 else it
                }
                val cut = body.take(end)
                if (cut.length != body.length) trimmed = true
                budget -= cut.length
                if (cut.length == body.length) message else message.copy(text = cut)
            }.asReversed()
            val acceptedTypes = if (includeLocation) setOf(1, 34, 48) else setOf(1, 34)
            val omitted = same.count { it.type !in acceptedTypes && it.messageId != targetImage?.messageId }
            return ReplyContext(talker, selected, omitted, trimmed, same.lastOrNull()?.messageId ?: 0,
                requestedMessages = maxMessages, targetImage = targetImage,
                targetImages = targetImage?.let(::listOf).orEmpty(),
                historyAnchor = same.lastOrNull { it.messageId > 0 && it.createdAt > 0 && it.isSend in 0..1 }
                    ?.let(ReplyHistoryAnchor::from))
        }

        /**
         * Collect one already verified center row and its two ordered sides. The selected message is
         * retained first when the character budget is exhausted; the most distant surrounding rows
         * are removed before closer context, and a single oversized focus row is clipped last.
         */
        internal fun collectFocused(talker: String, before: List<MessageMetadata>, focus: MessageMetadata,
            after: List<MessageMetadata>, window: ReplyFocusWindow, live: ReplyContext,
            includeLocation: Boolean = true): ReplyContext {
            require(window.valid() && window.focusMessageId == focus.messageId && focus.talker == talker)
            val rows = (before.takeLast(window.beforeCount) + focus + after.take(window.afterCount))
                .distinctBy { it.messageId }
            val eligible = rows.mapNotNull { ReplyHistory.message(it, includeLocation) }
            val hasTextFocus = eligible.any { it.id == window.focusMessageId }
            val hasImageFocus = live.targetImage?.messageId == window.focusMessageId
            if (!hasTextFocus && !hasImageFocus) return live.copy(messages = emptyList(), trimmed = false,
                requestedMessages = window.requestedMessages, source = ReplyContextSource.LOADED_PAGE,
                focusWindow = window, historyFailure = "选中的消息没有可发送的正文，请重新长按该消息")

            val retained = eligible.toMutableList()
            var centerPosition = if (hasTextFocus) eligible.indexOfFirst { it.id == window.focusMessageId }
                else rows.takeWhile { it.messageId != window.focusMessageId }.count { ReplyHistory.message(it, includeLocation) != null }
            var trimmed = before.size > window.beforeCount || after.size > window.afterCount
            var characters = retained.sumOf { it.text.length.toLong() }
            while (characters > MAX_CHARACTERS && retained.size > 1) {
                val center = retained.indexOfFirst { it.id == window.focusMessageId }.takeIf { it >= 0 } ?: centerPosition
                val farthest = retained.indices.filter { retained[it].id != window.focusMessageId }.maxWithOrNull(
                    compareBy<Int> { if (it < center) center - it else it - center + if (hasTextFocus) 0 else 1 }
                        .thenBy { -it }) ?: break
                characters -= retained.removeAt(farthest).text.length
                if (!hasTextFocus && farthest < centerPosition) centerPosition--
                trimmed = true
            }
            val center = retained.indexOfFirst { it.id == window.focusMessageId }
            if (hasTextFocus && center < 0) return live.copy(messages = emptyList(), trimmed = true,
                requestedMessages = window.requestedMessages, focusWindow = window,
                historyFailure = "选中的消息超出可用上下文，请重新选择范围")
            if (characters > MAX_CHARACTERS && retained.isNotEmpty()) {
                val budgetIndex = if (center >= 0) center else retained.indices.minByOrNull {
                    if (it < centerPosition) centerPosition - it else it - centerPosition + 1
                } ?: 0
                val message = retained[budgetIndex]
                val end = MAX_CHARACTERS
                val safeEnd = if (message.text.length > end && message.text[end - 1].isHighSurrogate() &&
                    message.text[end].isLowSurrogate()) end - 1 else end
                retained[budgetIndex] = message.copy(text = message.text.take(safeEnd))
                trimmed = true
            }
            val sorted = retained.sortedWith(compareBy({ it.time }, { it.id }))
            val acceptedTypes = if (includeLocation) setOf(1, 34, 48) else setOf(1, 34)
            val media = (before + focus + after).count { it.type !in acceptedTypes }
            return live.copy(messages = sorted, omittedMedia = media, trimmed = trimmed,
                latestLoadedId = live.latestLoadedId, source = ReplyContextSource.LOCAL_HISTORY,
                historyFailure = null, requestedMessages = window.requestedMessages,
                focusWindow = window)
        }
    }
}
