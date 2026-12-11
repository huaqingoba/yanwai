package dev.jev.wechatmood.ui

/** Main-thread refresh ownership and drafts are independent of coroutine cancellation. */
internal class UsageRefreshState {
    enum class Field { MODEL, INPUT, OUTPUT, DAILY, MONTHLY }
    private var generation = 0L
    private val edited = mutableSetOf<Field>()
    private val originals = mutableMapOf<Field, Double?>()
    fun begin(): Long = ++generation
    fun isCurrent(ticket: Long): Boolean = ticket == generation
    fun edit(field: Field) { edited.add(field) }
    fun mayFill(field: Field): Boolean = field !in edited
    fun filled(field: Field, amount: Double?) { if (mayFill(field)) originals[field] = amount }
    fun original(field: Field): Double? = originals[field]
    fun saved(vararg fields: Field) { edited.removeAll(fields.toSet()) }
}
