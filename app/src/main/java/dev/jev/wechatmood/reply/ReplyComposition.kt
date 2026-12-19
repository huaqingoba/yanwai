package dev.jev.wechatmood.reply

/** Local editor state. Opening, selecting and changing roles never initiate a request. */
class ReplyComposition(remembered: RememberedReply? = null, identity: ReplyIdentitySetting = ReplyIdentitySetting(),
    preferredLimit: Int = ReplyHistoryLimit.DEFAULT, var background: ContactBackground = ContactBackground(),
    preferredFocusRange: ReplyFocusRange = ReplyFocusRange.DEFAULT) {
    var relationship = identity.relationship
    var customRelationship = identity.customText
    val activeCustomRelationship: String get() = relationship.customValue(customRelationship)
    val hasValidRelationship: Boolean get() = relationship != ReplyRelationship.OTHER || activeCustomRelationship.isNotBlank()
    var historyLimit = preferredLimit.also { require(ReplyHistoryLimit.valid(it)) }
        set(value) { require(ReplyHistoryLimit.valid(value)); field = value }
    var focusRange = preferredFocusRange.also { require(it.valid()) }
        set(value) { require(value.valid()); field = value }
    var result: RememberedReply? = remembered?.copy(selectedPart = remembered.selectedPart.coerceIn(0, remembered.suggestion.parts.lastIndex))
        private set
    val selectedPart: Int get() = result?.selectedPart ?: 0
    val canUse: Boolean get() {
        val current = result ?: return false
        val context = current.context
        val expected = if (current.focusMessageId == null) historyLimit else focusRange.requestedMessages
        return hasValidRelationship && context.background == background && current.relationship == relationship &&
            current.customRelationship == activeCustomRelationship && context.requestedMessages == expected &&
            if (current.focusMessageId == null) context.focusWindow == null
            else context.focusWindow == null || context.focusWindow == ReplyFocusWindow(current.focusMessageId, focusRange)
    }
    val selectedText: String? get() = result?.takeIf { canUse }?.suggestion?.parts?.get(selectedPart)
    val previousText: String get() = result?.takeIf { canUse }?.suggestion?.text.orEmpty()

    fun clearResult() { result = null }

    fun select(index: Int) {
        val current = requireNotNull(result)
        require(index in current.suggestion.parts.indices)
        result = current.copy(selectedPart = index)
    }

    fun accept(context: ReplyContext, suggestion: ReplySuggestion, direction: String, focusMessageId: Long?,
        requestedRelationship: ReplyRelationship, requestedCustomRelationship: String = ""): Boolean {
        val expected = if (focusMessageId == null) historyLimit else focusRange.requestedMessages
        val focusMatches = if (focusMessageId == null) context.focusWindow == null
            else context.focusWindow == null || context.focusWindow == ReplyFocusWindow(focusMessageId, focusRange)
        if (!hasValidRelationship || context.background != background || requestedRelationship != relationship ||
            context.requestedMessages != expected || !focusMatches ||
            requestedRelationship.customValue(requestedCustomRelationship) != activeCustomRelationship) return false
        result = RememberedReply(context, suggestion, direction, focusMessageId, requestedRelationship, customRelationship = activeCustomRelationship)
        return true
    }

    fun acceptTopics(context: ReplyContext, topics: List<TopicSuggestion>, key: TopicKey, focusMessageId: Long?): Boolean {
        val expected = if (focusMessageId == null) historyLimit else focusRange.requestedMessages
        val focusMatches = if (focusMessageId == null) context.focusWindow == null
            else context.focusWindow == null || context.focusWindow == ReplyFocusWindow(focusMessageId, focusRange)
        if (!hasValidRelationship || context.background != background || key.fingerprint != context.fingerprint ||
            key.limit != expected || context.requestedMessages != expected || !focusMatches ||
            key.relationship != relationship || key.customRelationship != activeCustomRelationship) return false
        val batch = TopicBatch(key, topics.toList())
        result = RememberedReply(context, batch.current.asReply(), key.notes, focusMessageId, relationship, topics = batch,
            customRelationship = activeCustomRelationship)
        return true
    }

    fun nextTopic(key: TopicKey): Boolean {
        val current = result ?: return false
        val batch = current.topics?.takeIf { canUse && it.key == key }?.next() ?: return false
        result = current.copy(suggestion = batch.current.asReply(), selectedPart = 0, topics = batch)
        return true
    }
}
