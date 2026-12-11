package dev.jev.wechatmood.ui

import dev.jev.wechatmood.memory.TidyProgress

/** A preparation may outlive an earlier poll. Such a poll must not restore the idle button. */
internal class ManualTidyState {
    var revision = 0
        private set
    var preparing = false
        private set
    var progress: TidyProgress? = null
        private set
    val busy get() = preparing || progress?.busy == true
    val canStart get() = !busy
    val canCancel get() = !preparing && progress?.busy == true
    val buttonText get() = if (preparing) "整理中…" else progress?.buttonText ?: "整理 ▾"

    fun prepare() { revision++; preparing = true }
    fun prepared(progress: TidyProgress?) { revision++; preparing = false; this.progress = progress }
    fun accept(progress: TidyProgress?, observedRevision: Int): Boolean {
        if (preparing || observedRevision != revision) return false
        this.progress = progress
        return true
    }
}

/** Reopening the drawer can deliver a result missed while closed, but never repeats a delivered toast. */
internal object TidyFeedback {
    private val delivered = linkedSetOf<String>()
    @Synchronized fun take(progress: TidyProgress): Boolean {
        if (progress.busy || !delivered.add(progress.feedbackId)) return false
        if (delivered.size > 128) delivered.remove(delivered.first())
        return true
    }
}
