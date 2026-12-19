package dev.jev.wechatmood.core

import java.util.Collections

/** A single destination where learned voice or profile context may be used. */
enum class ReplyContextScope(val wire: String, val label: String) {
    CHAT_ANALYSIS("chat_analysis", "聊天分析"),
    CHAT_REPLY("chat_reply", "聊天回复"),
    MOMENTS_ANALYSIS("moments_analysis", "朋友圈分析"),
    MOMENTS_REPLY("moments_reply", "朋友圈回复");

    companion object {
        fun forReply(momentsOnly: Boolean): ReplyContextScope =
            if (momentsOnly) MOMENTS_REPLY else CHAT_REPLY
    }
}

/** Immutable, canonically ordered switches for one learned-context track. */
class ReplyContextSwitches private constructor(scopes: Collection<ReplyContextScope>) {
    val enabled: Set<ReplyContextScope> = Collections.unmodifiableSet(
        ReplyContextScope.entries.filterTo(linkedSetOf()) { it in scopes })

    fun includes(scope: ReplyContextScope): Boolean = scope in enabled

    fun toggle(scope: ReplyContextScope): ReplyContextSwitches = of(
        if (includes(scope)) enabled - scope else enabled + scope)

    /** Stable wire representation, independent of input set iteration order. */
    val wire: String get() = ReplyContextScope.entries.filter { it in enabled }.joinToString(",") { it.wire }

    val label: String get() = when {
        enabled.isEmpty() -> "全部关闭"
        enabled.size == ReplyContextScope.entries.size -> "全部开启"
        else -> ReplyContextScope.entries.filter { it in enabled }.joinToString("、") { it.label }
    }

    /** Exact legacy value when representable by the old two-state-axis model. */
    fun legacyWireOrNull(): String? = when (enabled) {
        emptySet<ReplyContextScope>() -> "none"
        allScopes -> "both"
        replyScopes -> "reply"
        analysisScopes -> "analysis"
        else -> null
    }

    override fun equals(other: Any?): Boolean = other is ReplyContextSwitches && enabled == other.enabled
    override fun hashCode(): Int = enabled.hashCode()
    override fun toString(): String = "ReplyContextSwitches($wire)"

    companion object {
        const val STYLE_KEY = "reply_style_scopes"
        const val PROFILE_KEY = "reply_profile_scopes"
        const val LEGACY_STYLE_KEY = "reply_style_usage"
        const val LEGACY_PROFILE_KEY = "reply_profile_usage"

        private val allScopes = ReplyContextScope.entries.toSet()
        private val replyScopes = setOf(ReplyContextScope.CHAT_REPLY, ReplyContextScope.MOMENTS_REPLY)
        private val analysisScopes = setOf(ReplyContextScope.CHAT_ANALYSIS, ReplyContextScope.MOMENTS_ANALYSIS)

        val DEFAULT_STYLE = of(replyScopes)
        val DEFAULT_PROFILE = of(allScopes)
        val ALL = of(allScopes)
        val NONE = of(emptySet())

        data class ReplySelection(val personalStyle: String, val generalStyle: String,
            val profile: dev.jev.wechatmood.memory.MemoryTurn?)

        fun of(scopes: Collection<ReplyContextScope>): ReplyContextSwitches = ReplyContextSwitches(scopes)

        fun parse(raw: String?, default: ReplyContextSwitches): ReplyContextSwitches {
            if (raw == null) return default
            val parsed = raw.split(',').mapNotNull { token ->
                ReplyContextScope.entries.firstOrNull {
                    it.wire.equals(token.trim(), ignoreCase = true) ||
                        it.name.equals(token.trim(), ignoreCase = true)
                }
            }
            return if (raw.isNotBlank() && parsed.isEmpty()) fromLegacy(raw, default) else of(parsed)
        }

        /** Maps the former reply/analysis choices to the corresponding pair of destinations. */
        fun fromLegacy(raw: String?, default: ReplyContextSwitches): ReplyContextSwitches {
            val mapped = when (raw?.trim()?.lowercase()) {
                "both" -> allScopes
                "reply" -> replyScopes
                "analysis" -> analysisScopes
                "none" -> emptySet()
                else -> return default
            }
            return of(mapped)
        }

        /** Reconstructs a legacy wire only where the old setting could express the new state. */
        fun legacyWire(scopes: ReplyContextSwitches): String? = scopes.legacyWireOrNull()

        fun routeReply(style: ReplyContextSwitches, profile: ReplyContextSwitches,
            scope: ReplyContextScope, personalStyle: String, generalStyle: String,
            memory: dev.jev.wechatmood.memory.MemoryTurn?): ReplySelection = ReplySelection(
            personalStyle = personalStyle.takeIf { style.includes(scope) }.orEmpty(),
            generalStyle = generalStyle.takeIf { style.includes(scope) }.orEmpty(),
            profile = memory.takeIf { profile.includes(scope) })
    }
}
