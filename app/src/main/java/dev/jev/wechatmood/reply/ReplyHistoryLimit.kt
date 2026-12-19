package dev.jev.wechatmood.reply

object ReplyHistoryLimit {
    const val DEFAULT = ReplyContext.MAX_MESSAGES
    fun valid(value: Int) = value in 1..ReplyContext.MAX_MESSAGES
    /** Null is cancellation. Invalid input never becomes a new selection. */
    fun parse(input: String?): Int? = input?.let { parseMessageCount(it, ReplyContext.MAX_MESSAGES) }
}

internal fun parseMessageCount(input: String, maximum: Int, minimum: Int = 1): Int {
    val text = input.trim()
    val value = text.toIntOrNull()
    require(value != null && text.all { it in '0'..'9' } && value in minimum..maximum) { "请输入 ${minimum}–${maximum} 之间的整数" }
    return value
}

/** Backed by the module's existing preferences, isolated by caller UID and verified account. */
class ReplyLimitPreferences(private val caller: Int, private val read: (String) -> Int?,
    private val write: (String, Int) -> Unit) {
    private fun key(account: String): String {
        require(account.matches(Regex("[0-9a-f]{64}")))
        return "reply_history_limit_${caller}_$account"
    }
    fun load(account: String): Int = read(key(account))?.takeIf(ReplyHistoryLimit::valid) ?: ReplyHistoryLimit.DEFAULT
    fun save(account: String, value: Int) {
        require(ReplyHistoryLimit.valid(value))
        write(key(account), value)
    }
    fun loadFocusRange(account: String): ReplyFocusRange {
        val before = read(focusKey(account, "before")) ?: ReplyFocusRange.DEFAULT.beforeCount
        val after = read(focusKey(account, "after")) ?: ReplyFocusRange.DEFAULT.afterCount
        return ReplyFocusRange(before, after).takeIf(ReplyFocusRange::valid) ?: ReplyFocusRange.DEFAULT
    }
    fun saveFocusRange(account: String, range: ReplyFocusRange) {
        require(range.valid())
        write(focusKey(account, "before"), range.beforeCount)
        write(focusKey(account, "after"), range.afterCount)
    }
    internal fun focusKeys(account: String): Pair<String, String> =
        focusKey(account, "before") to focusKey(account, "after")

    private fun focusKey(account: String, side: String) = "${key(account)}_focus_$side"
}

/** FIFO writes outlive the drawer. A later reopen waits behind all earlier selections. */
class ReplyLimitQueue(private val dispatch: (() -> Unit) -> Unit, private val read: (String) -> Int,
    private val write: (String, Int) -> Unit) {
    fun load(account: String?, complete: (Result<Int>) -> Unit) = dispatch {
        complete(runCatching { if (account == null) ReplyHistoryLimit.DEFAULT else read(account) })
    }
    fun save(owner: ReplyIdentityOwner, value: Int, verify: () -> String?, complete: (Boolean) -> Unit) {
        require(ReplyHistoryLimit.valid(value))
        val account = owner.account ?: run { complete(false); return }
        dispatch {
            complete(runCatching {
                check(owner.acceptsAccount(verify()))
                write(account, value)
            }.isSuccess)
        }
    }
}
