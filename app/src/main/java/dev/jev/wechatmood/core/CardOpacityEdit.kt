package dev.jev.wechatmood.core

/** A gesture owns a local preview; only its final value reaches the settings writer. */
internal class CardOpacityEdit(initial: Int, private val save: (Int) -> Boolean,
    private val preview: (Int) -> Unit, private val result: (Boolean) -> Unit) {
    var saved = CardOpacity.normalize(initial)
        private set
    var value = saved
        private set
    private var dragging = false

    fun start() { dragging = true }
    fun change(progress: Int) {
        value = CardOpacity.normalize(progress)
        preview(value)
        // Keyboard and accessibility steps have no tracking-touch callbacks.
        if (!dragging) commit()
    }
    fun finish() { dragging = false; commit() }
    private fun commit() {
        if (value == saved) return
        val accepted = runCatching { save(value) }.getOrDefault(false)
        if (accepted) saved = value else { value = saved; preview(value) }
        result(accepted)
    }
}
