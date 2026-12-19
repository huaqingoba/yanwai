package dev.jev.wechatmood.core

/** Controls whether a learned context is attached to reply requests, analysis requests, or both. */
enum class ReplyContextUsage(val wire: String, val label: String) {
    BOTH("both", "都用"),
    REPLY("reply", "仅回复"),
    ANALYSIS("analysis", "仅分析"),
    NONE("none", "都不使用");

    fun includesReply(): Boolean = this == BOTH || this == REPLY
    fun includesAnalysis(): Boolean = this == BOTH || this == ANALYSIS

    companion object {
        const val STYLE_KEY = "reply_style_usage"
        const val PROFILE_KEY = "reply_profile_usage"
        val DEFAULT_STYLE = REPLY
        val DEFAULT_PROFILE = BOTH

        data class ReplySelection(val personalStyle: String, val generalStyle: String,
            val profile: dev.jev.wechatmood.memory.MemoryTurn?)

        fun routeReply(styleUsage: ReplyContextUsage, profileUsage: ReplyContextUsage,
            personalStyle: String, generalStyle: String,
            profile: dev.jev.wechatmood.memory.MemoryTurn?): ReplySelection = ReplySelection(
            personalStyle = personalStyle.takeIf { styleUsage.includesReply() }.orEmpty(),
            generalStyle = generalStyle.takeIf { styleUsage.includesReply() }.orEmpty(),
            profile = profile.takeIf { profileUsage.includesReply() })

        fun parse(raw: String?, default: ReplyContextUsage): ReplyContextUsage =
            entries.firstOrNull { it.wire.equals(raw, ignoreCase = true) || it.name.equals(raw, ignoreCase = true) }
                ?: default
    }
}
