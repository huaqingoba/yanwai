package dev.jev.wechatmood.hook

import dev.jev.wechatmood.core.AnalysisCacheKey

/** A stable visible-ID set plus explicit invalidations, independent of tree traversal. */
internal class VisibleScanGate {
    data class Stamp(val messages: String, val layout: Long, val bindings: Long, val settings: String,
        val account: String, val talker: String?, val adapterState: String, val analysisState: Int)
    private var previous: Stamp? = null

    fun invalidate() { previous = null }

    fun scan(stamp: Stamp, action: () -> Unit): Boolean {
        if (stamp == previous) return false
        action()
        // An exception leaves the old stamp, so a later tick can retry.
        previous = stamp
        return true
    }

    companion object {
        fun fingerprint(messages: Collection<MessageMetadata>): String = AnalysisCacheKey.digest(
            *messages.map { message ->
                listOf(message.talker, message.messageId.toString(), message.createdAt.toString(),
                    message.serverId.toString(), message.type.toString(), message.isSend.toString(),
                    message.content, message.imagePath).joinToString("") { "${it.length}:$it" }
            }.distinct().sorted().toTypedArray())
    }
}
