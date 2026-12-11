package dev.jev.wechatmood.core

/** A per-message choice overrides the chat switch and keeps the original cache lookup snapshot. */
class ManualAnalysis {
    private data class Choice(val input: AnalysisInput, val visible: Boolean, val order: Long)
    private val choices = mutableMapOf<String, Choice>()
    private var order = 0L

    fun select(input: AnalysisInput) = setVisible(input, true)
    fun hide(input: AnalysisInput) = setVisible(input, false)

    @Synchronized private fun setVisible(input: AnalysisInput, visible: Boolean): Boolean {
        val identity = identity(input) ?: return false
        val snapshot = choices[identity]?.input ?: input.copy(context = input.context.toList())
        choices[identity] = Choice(snapshot, visible, ++order)
        return true
    }

    @Synchronized fun selectedInput(input: AnalysisInput): AnalysisInput? = choices[identity(input)]?.input

    /** A user can select a message while its background account lookup is still pending. */
    @Synchronized fun resolveAccount(input: AnalysisInput, pendingScope: String) {
        val key = identity(input.copy(accountScope = pendingScope)) ?: return
        val pending = choices.remove(key) ?: return
        val resolved = pending.input.copy(accountScope = input.accountScope)
        val resolvedKey = requireNotNull(identity(resolved))
        val previous = choices[resolvedKey]
        if (previous == null || pending.order > previous.order)
            choices[resolvedKey] = pending.copy(input = previous?.input ?: resolved)
    }

    @Synchronized fun clearConversation(account: String?, talker: String) {
        val key = ConversationSwitches.storageKey(account, talker) ?: return
        choices.entries.removeAll {
            ConversationSwitches.storageKey(it.value.input.accountScope, it.value.input.talker) == key
        }
    }

    @Synchronized fun allows(input: AnalysisInput, chatEnabled: Boolean): Boolean =
        choices[identity(input)]?.visible ?: (chatEnabled && input.imageKey == null &&
            ConversationSwitches.storageKey(input.accountScope, input.talker) != null)

    companion object {
        /** A menu may stay open while the account of the same visible row is being verified. */
        fun sameTarget(current: AnalysisInput, expected: AnalysisInput, pendingScope: String): Boolean {
            if (expected.accountScope != current.accountScope && expected.accountScope != pendingScope &&
                expected.accountScope != pendingScope.replace("pending:", "memory:")) return false
            val key = identity(current) ?: return false
            return key == identity(expected.copy(accountScope = current.accountScope))
        }

        fun identity(input: AnalysisInput): String? {
            if (input.messageId <= 0 || input.talker.isBlank() || MessagePolicy.textOrNull(input.text) == null) return null
            return MoodStore.keyOf(input.text, input.talker, messageId = input.messageId, speaker = input.speaker,
                zoneId = input.imageKey?.let { "image:$it" } ?: input.voice?.key ?: java.util.TimeZone.getDefault().id, quoted = input.quoted,
                accountScope = input.accountScope)
        }
    }
}
