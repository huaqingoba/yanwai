package dev.jev.wechatmood.hook

/** Pure decisions shared by the host hook and JVM tests. */
internal object ChatAntiRecallPolicy {
    enum class Decision { IGNORE, SKIP_SELF, RECORD }

    fun encodeKey(talker: String, serverId: Long): String = "$talker\u001F$serverId"

    fun parseKey(value: String): Pair<String, Long>? {
        val separator = value.indexOf('\u001F')
        if (separator <= 0 || separator == value.lastIndex) return null
        return value.substring(separator + 1).toLongOrNull()?.let { value.substring(0, separator) to it }
    }

    fun decide(rootTag: String?, xml: String?, typeValue: Any?, isSelf: Boolean,
        enabled: Boolean, outgoing: Boolean): Decision {
        if (!enabled || rootTag != "sysmsg" || !xml.orEmpty().contains("revokemsg") ||
            typeValue?.toString() != "revokemsg") return Decision.IGNORE
        if (isSelf && !outgoing) return Decision.SKIP_SELF
        return Decision.RECORD
    }

    /** Coordinates are relative to the message row; all outputs are safe for a zero-sized row. */
    fun badgePosition(rowW: Int, rowH: Int, anchorLeft: Int, anchorRight: Int, anchorBottom: Int,
        badgeW: Int, badgeH: Int, gap: Int, isSelf: Boolean): Pair<Float, Float> {
        val maxX = (rowW - badgeW).coerceAtLeast(0).toFloat()
        val maxY = (rowH - badgeH).coerceAtLeast(0).toFloat()
        val x = if (isSelf) anchorLeft - gap - badgeW else anchorRight + gap
        val y = anchorBottom - badgeH
        return x.toFloat().coerceIn(0f, maxX) to y.toFloat().coerceIn(0f, maxY)
    }
}

internal class ChatAntiRecallRecords(initial: Set<String> = emptySet()) {
    private val values = initial.toMutableSet()
    fun add(talker: String, serverId: Long): Boolean = values.add(ChatAntiRecallPolicy.encodeKey(talker, serverId))
    fun contains(talker: String, serverId: Long): Boolean =
        ChatAntiRecallPolicy.encodeKey(talker, serverId) in values
    fun snapshot(): Set<String> = values.toSet()
}
